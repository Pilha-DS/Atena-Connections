//! Multi-source block transfer benchmark.
//!
//! Compares one, two and three loopback sources serving blocks of the same
//! manifest, dynamic distribution with concurrency limits, failover when a
//! source stops answering, resumable transfers that skip already verified
//! blocks, and an encrypted Hub relay that stores/serves ciphertext blocks
//! without ever receiving the content key.

use atena_security as security;
use atena_transfer as transfer;
use atena_transfer::{manifest_from_json, manifest_to_json, BlockManifest};
use bytes::Bytes;
use http_body_util::{BodyExt, Full};
use hyper::service::service_fn;
use hyper::{Request, Response};
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::{TokioExecutor, TokioIo};
use std::collections::VecDeque;
use std::fs::File;
use std::io::Write as IoWrite;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Instant;
use tokio::sync::Mutex;

struct Args {
    platform: String,
    workload: String,
    size: u64,
    block_size: u64,
    concurrency: usize,
    runs: usize,
    warmup: usize,
    workdir: PathBuf,
    source: PathBuf,
    out: String,
}

fn parse_args() -> Args {
    let mut args = std::env::args().skip(1);
    let mut parsed = Args {
        platform: "linux".into(),
        workload: "single".into(),
        size: 10 * 1024 * 1024,
        block_size: 1024 * 1024,
        concurrency: 4,
        runs: 10,
        warmup: 2,
        workdir: std::env::temp_dir().join("atena-multisource-bench"),
        source: PathBuf::new(),
        out: "atena-multisource.csv".into(),
    };
    while let Some(key) = args.next() {
        let mut value = || args.next().expect("missing argument value");
        match key.as_str() {
            "--platform" => parsed.platform = value(),
            "--workload" => parsed.workload = value(),
            "--size" => parsed.size = parse_size(&value()),
            "--block-size" => parsed.block_size = parse_size(&value()),
            "--concurrency" => parsed.concurrency = value().parse().expect("concurrency"),
            "--runs" => parsed.runs = value().parse().expect("runs"),
            "--warmup" => parsed.warmup = value().parse().expect("warmup"),
            "--workdir" => parsed.workdir = PathBuf::from(value()),
            "--source" => parsed.source = PathBuf::from(value()),
            "--out" => parsed.out = value(),
            other => panic!("unknown argument: {other}"),
        }
    }
    if parsed.source.as_os_str().is_empty() {
        parsed.source = parsed.workdir.join(format!("source-{}.bin", parsed.size));
    }
    parsed
}

fn parse_size(value: &str) -> u64 {
    let lower = value.to_lowercase();
    if lower.ends_with("kib") {
        lower[..lower.len() - 3].parse::<u64>().unwrap() * 1024
    } else if lower.ends_with("mib") {
        lower[..lower.len() - 3].parse::<u64>().unwrap() * 1024 * 1024
    } else if lower.ends_with("gib") {
        lower[..lower.len() - 3].parse::<u64>().unwrap() * 1024 * 1024 * 1024
    } else {
        lower.parse().expect("size")
    }
}

fn generate_fixture(path: &Path, size: u64) {
    if let Ok(meta) = std::fs::metadata(path) {
        if meta.len() == size {
            return;
        }
    }
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let tmp = path.with_extension("tmp");
    let mut file = std::io::BufWriter::new(File::create(&tmp).expect("fixture create"));
    let mut state: u64 = 0xabcdef123456789;
    let mut buffer = vec![0_u8; 256 * 1024];
    let mut written = 0_u64;
    while written < size {
        let chunk = buffer.len().min((size - written) as usize);
        for byte in &mut buffer[..chunk] {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            *byte = (state & 0xff) as u8;
        }
        file.write_all(&buffer[..chunk]).expect("fixture write");
        written += chunk as u64;
    }
    file.flush().expect("fixture flush");
    let _ = std::fs::rename(tmp, path);
}

fn cpu_now_ns() -> u64 {
    let Ok(stat) = std::fs::read_to_string("/proc/self/stat") else {
        return 0;
    };
    let Some(close) = stat.rfind(')') else {
        return 0;
    };
    let fields: Vec<&str> = stat[close + 2..].split_whitespace().collect();
    if fields.len() < 13 {
        return 0;
    }
    let utime: u64 = fields[11].parse().unwrap_or(0);
    let stime: u64 = fields[12].parse().unwrap_or(0);
    (utime + stime) * 10_000_000
}

fn status_kb(key: &str) -> u64 {
    let Ok(status) = std::fs::read_to_string("/proc/self/status") else {
        return 0;
    };
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix(&format!("{key}:")) {
            if let Some(value) = rest.split_whitespace().next() {
                return value.parse().unwrap_or(0);
            }
        }
    }
    0
}

fn reset_peak_rss() {
    let _ = std::fs::write("/proc/self/clear_refs", "5\n");
}

struct Source {
    port: u16,
    state: Arc<SourceState>,
}

struct SourceState {
    source: PathBuf,
    manifest: BlockManifest,
    manifest_json: String,
    served: AtomicUsize,
    fail_after: Option<usize>,
    requests: AtomicU64,
}

struct RelayState {
    manifest_json: String,
    ciphertexts: Vec<Vec<u8>>,
}

async fn start_source(state: Arc<SourceState>) -> Result<Source, String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let shared = state.clone();
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                break;
            };
            let shared = shared.clone();
            tokio::spawn(async move {
                let service = service_fn(move |req| source_service(req, shared.clone()));
                let _ = hyper::server::conn::http1::Builder::new()
                    .serve_connection(TokioIo::new(stream), service)
                    .await;
            });
        }
    });
    Ok(Source { port, state })
}

async fn source_service(
    req: Request<hyper::body::Incoming>,
    state: Arc<SourceState>,
) -> Result<Response<Full<Bytes>>, std::convert::Infallible> {
    state.requests.fetch_add(1, Ordering::SeqCst);
    let path = req.uri().path();
    if path == "/manifest" {
        return Ok(Response::new(Full::new(Bytes::from(state.manifest_json.clone()))));
    }
    if let Some(rest) = path.strip_prefix("/block/") {
        let Ok(index) = rest.parse::<u32>() else {
            return Ok(Response::builder()
                .status(400)
                .body(Full::new(Bytes::from_static(b"bad index")))
                .unwrap());
        };
        if let Some(limit) = state.fail_after {
            let count = state.served.fetch_add(1, Ordering::SeqCst);
            if count >= limit {
                return Ok(Response::builder()
                    .status(503)
                    .body(Full::new(Bytes::from_static(b"source unavailable")))
                    .unwrap());
            }
        } else {
            state.served.fetch_add(1, Ordering::SeqCst);
        }
        let source = state.source.clone();
        let manifest = state.manifest.clone();
        let result = tokio::task::spawn_blocking(move || {
            transfer::read_block(&source, &manifest, index)
        })
        .await;
        return match result {
            Ok(Ok(bytes)) => Ok(Response::new(Full::new(Bytes::from(bytes)))),
            _ => Ok(Response::builder()
                .status(500)
                .body(Full::new(Bytes::from_static(b"block error")))
                .unwrap()),
        };
    }
    Ok(Response::builder()
        .status(404)
        .body(Full::new(Bytes::from_static(b"not found")))
        .unwrap())
}

async fn start_relay(state: Arc<RelayState>) -> Result<u16, String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                break;
            };
            let state = state.clone();
            tokio::spawn(async move {
                let service = service_fn(move |req| relay_service(req, state.clone()));
                let _ = hyper::server::conn::http1::Builder::new()
                    .serve_connection(TokioIo::new(stream), service)
                    .await;
            });
        }
    });
    Ok(port)
}

async fn relay_service(
    req: Request<hyper::body::Incoming>,
    state: Arc<RelayState>,
) -> Result<Response<Full<Bytes>>, std::convert::Infallible> {
    let path = req.uri().path();
    if path == "/manifest" {
        return Ok(Response::new(Full::new(Bytes::from(state.manifest_json.clone()))));
    }
    if let Some(rest) = path.strip_prefix("/block/") {
        let Ok(index) = rest.parse::<usize>() else {
            return Ok(Response::builder()
                .status(400)
                .body(Full::new(Bytes::from_static(b"bad index")))
                .unwrap());
        };
        if let Some(bytes) = state.ciphertexts.get(index) {
            return Ok(Response::new(Full::new(Bytes::from(bytes.clone()))));
        }
    }
    Ok(Response::builder()
        .status(404)
        .body(Full::new(Bytes::from_static(b"not found")))
        .unwrap())
}

fn nonce_for(index: u32) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[0..4].copy_from_slice(b"ATN1");
    nonce[4..12].copy_from_slice(&(index as u64).to_be_bytes());
    nonce
}

async fn fetch_manifest(
    client: &Client<HttpConnector, Full<Bytes>>,
    port: u16,
) -> Result<String, String> {
    let request = Request::builder()
        .uri(format!("http://127.0.0.1:{port}/manifest"))
        .body(Full::new(Bytes::new()))
        .map_err(|e| e.to_string())?;
    let response = client.request(request).await.map_err(|e| e.to_string())?;
    let bytes = response
        .into_body()
        .collect()
        .await
        .map_err(|e| e.to_string())?
        .to_bytes();
    String::from_utf8(bytes.to_vec()).map_err(|e| e.to_string())
}

async fn fetch_block(
    client: &Client<HttpConnector, Full<Bytes>>,
    port: u16,
    index: u32,
) -> Result<Bytes, String> {
    let request = Request::builder()
        .uri(format!("http://127.0.0.1:{port}/block/{index}"))
        .body(Full::new(Bytes::new()))
        .map_err(|e| e.to_string())?;
    let response = client.request(request).await.map_err(|e| e.to_string())?;
    if !response.status().is_success() {
        return Err(format!("status {}", response.status()));
    }
    let collected = response
        .into_body()
        .collect()
        .await
        .map_err(|e| e.to_string())?;
    Ok(collected.to_bytes())
}

struct RunStats {
    downloaded: u64,
    skipped: u64,
    retries: u64,
}

#[allow(clippy::too_many_arguments)]
fn record(
    out: &str,
    platform: &str,
    workload: &str,
    sources: usize,
    block_size: u64,
    size: u64,
    run: usize,
    elapsed_ns: u128,
    cpu_ns: u64,
    peak_kb: u64,
    rss_before_kb: u64,
    mib_per_s: f64,
    stats: &RunStats,
    verified: bool,
) {
    let Ok(mut file) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(out)
    else {
        return;
    };
    let line = format!(
        "{platform},{workload},{sources},{block_size},{size},{run},{elapsed_ns},{cpu_ns},{peak_kb},{rss_before_kb},{mib_per_s:.3},{},{},{},{}\n",
        stats.downloaded,
        stats.skipped,
        stats.retries,
        if verified { 1 } else { 0 }
    );
    let _ = file.write_all(line.as_bytes());
}

async fn run_receiver(
    client: &Client<HttpConnector, Full<Bytes>>,
    payload: &Path,
    manifest: &BlockManifest,
    ports: &[u16],
    concurrency: usize,
    encryption: Option<(&[u8; 32], &[u8])>,
    skip_existing: bool,
) -> Result<RunStats, String> {
    let mut missing = VecDeque::new();
    let mut skipped = 0u64;
    for index in 0..manifest.block_count {
        if skip_existing && transfer::is_block_present(payload, manifest, index).unwrap_or(false) {
            skipped += 1;
        } else {
            missing.push_back(index);
        }
    }
    let queue = Arc::new(Mutex::new(missing));
    let downloaded = Arc::new(AtomicU64::new(0));
    let retries = Arc::new(AtomicU64::new(0));
    let mut workers = Vec::new();
    for _ in 0..concurrency.max(1) {
        let queue = queue.clone();
        let downloaded = downloaded.clone();
        let retries = retries.clone();
        let client = client.clone();
        let payload = payload.to_path_buf();
        let manifest = manifest.clone();
        let ports = ports.to_vec();
        let encryption = encryption.map(|(key, aad)| (*key, aad.to_vec()));
        workers.push(tokio::spawn(async move {
            loop {
                let next = { queue.lock().await.pop_front() };
                let Some(index) = next else {
                    break;
                };
                let mut attempt = 0usize;
                let mut completed = false;
                while attempt < ports.len() {
                    let source_index = (index as usize + attempt) % ports.len();
                    let port = ports[source_index];
                    match fetch_block(&client, port, index).await {
                        Ok(bytes) => {
                            let write_result = match &encryption {
                                Some((key, aad)) => {
                                    let nonce = nonce_for(index);
                                    match security::aes_gcm_open(key, &nonce, &bytes, aad) {
                                        Ok(plain) => transfer::write_block(
                                            &payload, &manifest, index, &plain, false,
                                        ),
                                        Err(_) => Err(transfer::TransferError::IntegrityMismatch),
                                    }
                                }
                                None => transfer::write_block(
                                    &payload, &manifest, index, &bytes, false,
                                ),
                            };
                            match write_result {
                                Ok(()) => {
                                    downloaded.fetch_add(1, Ordering::SeqCst);
                                    completed = true;
                                    break;
                                }
                                Err(_) => {
                                    retries.fetch_add(1, Ordering::SeqCst);
                                    attempt += 1;
                                }
                            }
                        }
                        Err(_) => {
                            retries.fetch_add(1, Ordering::SeqCst);
                            attempt += 1;
                        }
                    }
                }
                if !completed {
                    return Err(format!("block {index} failed on all sources"));
                }
            }
            Ok::<(), String>(())
        }));
    }
    for worker in workers {
        worker.await.map_err(|e| e.to_string())??;
    }
    let downloaded_count = downloaded.load(Ordering::SeqCst);
    if downloaded_count + skipped != manifest.block_count as u64 {
        return Err(format!(
            "downloaded {downloaded_count} + skipped {skipped} != {}",
            manifest.block_count
        ));
    }
    Ok(RunStats {
        downloaded: downloaded_count,
        skipped,
        retries: retries.load(Ordering::SeqCst),
    })
}

fn prepare_resume_payload(
    source: &Path,
    payload: &Path,
    manifest: &BlockManifest,
    fraction: f64,
) -> Result<(), String> {
    let _ = std::fs::remove_file(payload);
    File::create(payload).map_err(|e| e.to_string())?;
    let upto = ((manifest.block_count as f64) * fraction) as u32;
    for index in 0..upto.min(manifest.block_count) {
        let bytes = transfer::read_block(source, manifest, index).map_err(|e| e.to_string())?;
        transfer::write_block(payload, manifest, index, &bytes, false).map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args = parse_args();
    std::fs::create_dir_all(&args.workdir)?;
    generate_fixture(&args.source, args.size);
    let source = args.source.clone();
    let manifest = transfer::build_block_manifest(&source, args.block_size)?;
    let manifest_json = manifest_to_json(&manifest)?;
    if manifest.size != args.size {
        return Err(format!("source size {} != requested {}", manifest.size, args.size).into());
    }
    let expected_sha = manifest.sha256.clone();

    // Build network sources according to workload.
    let mut ports: Vec<u16> = Vec::new();
    let mut states: Vec<Arc<SourceState>> = Vec::new();
    let mut relay_port: Option<u16> = None;
    let mut content_key: Option<[u8; 32]> = None;
    let workload = args.workload.clone();

    let source_count = match workload.as_str() {
        "single" => 1,
        "two" => 2,
        "three" => 3,
        "failover" => 2,
        "resume" => 1,
        "relay_encrypted" => 0,
        other => return Err(format!("unknown workload: {other}").into()),
    };
    if workload == "relay_encrypted" {
        // The Hub relay only receives ciphertexts; the content key stays out.
        let mut key = [0u8; 32];
        for (i, byte) in key.iter_mut().enumerate() {
            *byte = (i as u8).wrapping_mul(37).wrapping_add(11);
        }
        let aad = manifest.sha256.as_bytes();
        let mut ciphertexts = Vec::with_capacity(manifest.block_count as usize);
        for index in 0..manifest.block_count {
            let plain = transfer::read_block(&source, &manifest, index)?;
            let nonce = nonce_for(index);
            let sealed = security::aes_gcm_seal(&key, &nonce, &plain, aad)?;
            ciphertexts.push(sealed);
        }
        let relay_state = Arc::new(RelayState {
            manifest_json: manifest_json.clone(),
            ciphertexts,
        });
        relay_port = Some(start_relay(relay_state).await?);
        ports.push(relay_port.unwrap());
        content_key = Some(key);
    } else {
        for position in 0..source_count {
            let state = Arc::new(SourceState {
                source: source.clone(),
                manifest: manifest.clone(),
                manifest_json: manifest_json.clone(),
                served: AtomicUsize::new(0),
                fail_after: if workload == "failover" && position == 0 {
                    Some((manifest.block_count / 3).max(1) as usize)
                } else {
                    None
                },
                requests: AtomicU64::new(0),
            });
            let started = start_source(state.clone()).await?;
            ports.push(started.port);
            states.push(state);
            let _ = started.state;
        }
    }
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;

    let client: Client<HttpConnector, Full<Bytes>> =
        Client::builder(TokioExecutor::new()).build_http();

    // Fetch and compare manifests from every source: all must be identical.
    let mut reference: Option<String> = None;
    for port in &ports {
        let remote = fetch_manifest(&client, *port).await?;
        manifest_from_json(&remote)?;
        if let Some(expected) = &reference {
            if expected != &remote {
                return Err("inconsistent manifests between sources".into());
            }
        } else {
            reference = Some(remote);
        }
    }

    let payload = args
        .workdir
        .join(format!("payload-{}-{}.bin", workload, args.size));

    let make_client = || client.clone();
    let reset_sources = || {
        for state in &states {
            state.served.store(0, Ordering::SeqCst);
            state.requests.store(0, Ordering::SeqCst);
        }
    };

    // Warmup, then measured alternating operation (only one implementation per
    // workload, so 10 individual runs are recorded).
    for _ in 0..args.warmup {
        let _ = std::fs::remove_file(&payload);
        if workload == "resume" {
            prepare_resume_payload(&source, &payload, &manifest, 0.5)?;
        }
        reset_sources();
        let stats = run_receiver(
            &make_client(),
            &payload,
            &manifest,
            &ports,
            args.concurrency,
            content_key
                .as_ref()
                .map(|key| (key, manifest.sha256.as_bytes())),
            workload == "resume",
        )
        .await?;
        let _ = stats;
        if !transfer::verify_reconstructed_file(&payload, &manifest)? {
            return Err("warmup reconstructed file mismatch".into());
        }
    }

    for run in 1..=args.runs {
        let _ = std::fs::remove_file(&payload);
        if workload == "resume" {
            prepare_resume_payload(&source, &payload, &manifest, 0.5)?;
        }
        reset_sources();
        let rss_before = status_kb("VmRSS");
        reset_peak_rss();
        let cpu0 = cpu_now_ns();
        let started = Instant::now();
        let stats = run_receiver(
            &make_client(),
            &payload,
            &manifest,
            &ports,
            args.concurrency,
            content_key
                .as_ref()
                .map(|key| (key, manifest.sha256.as_bytes())),
            workload == "resume",
        )
        .await?;
        let elapsed = started.elapsed();
        let cpu1 = cpu_now_ns();
        let mut peak = status_kb("VmHWM");
        if peak < rss_before {
            peak = rss_before;
        }
        let verified = transfer::verify_reconstructed_file(&payload, &manifest)?
            && transfer::sha256_file(&payload)? == expected_sha;
        let transferred_bytes = if workload == "resume" {
            manifest.size - (manifest.size / 2)
        } else {
            manifest.size
        };
        let mib = transferred_bytes as f64 / (1024.0 * 1024.0);
        let mib_per_s = mib / (elapsed.as_nanos() as f64 / 1_000_000_000.0);
        let source_count_report = if workload == "relay_encrypted" {
            1
        } else {
            source_count
        };
        record(
            &args.out,
            &args.platform,
            &workload,
            source_count_report,
            args.block_size,
            args.size,
            run,
            elapsed.as_nanos(),
            cpu1.saturating_sub(cpu0),
            peak,
            rss_before,
            mib_per_s,
            &stats,
            verified,
        );
        let _ = &manifest_json;
        let _ = &expected_sha;
    }
    Ok(())
}
