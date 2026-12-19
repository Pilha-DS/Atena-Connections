//! Network transport benchmark for Atena Connections.
//!
//! Each protocol runs a real loopback server and client in-process, measures
//! warmup + N individual runs and appends CSV rows. Throughput runs include
//! reading the source file, network transfer, incremental disk write and
//! SHA-256 validation on the receiver. Latency runs measure small-message
//! round trips on a persistent connection.

use bytes::Bytes;
use futures_util::{SinkExt, StreamExt};
use http_body_util::{BodyExt, Full, StreamBody};
use hyper::body::{Frame, Incoming};
use hyper::service::service_fn;
use hyper::{Request, Response};
use hyper_util::rt::{TokioExecutor, TokioIo};
use sha2::{Digest, Sha256};
use std::convert::Infallible;
use std::fs::File;
use std::io::Write as IoWrite;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Instant;
use tokio::io::AsyncReadExt;
use tokio_util::io::ReaderStream;

mod grpc_proto {
    tonic::include_proto!("atena.bench");
}

const LATENCY_MESSAGES: usize = 200;

struct Args {
    platform: String,
    protocol: String,
    workload: String,
    size: u64,
    runs: usize,
    warmup: usize,
    workdir: PathBuf,
    out: String,
    source: Option<PathBuf>,
}

fn parse_args() -> Args {
    let mut args = std::env::args().skip(1);
    let mut parsed = Args {
        platform: "linux".into(),
        protocol: "http1".into(),
        workload: "throughput".into(),
        size: 1024 * 1024,
        runs: 10,
        warmup: 2,
        workdir: std::env::temp_dir().join("atena-net-bench"),
        out: "atena-net.csv".into(),
        source: None,
    };
    while let Some(key) = args.next() {
        let mut value = || args.next().expect("missing argument value");
        match key.as_str() {
            "--platform" => parsed.platform = value(),
            "--protocol" => parsed.protocol = value(),
            "--workload" => parsed.workload = value(),
            "--size" => parsed.size = parse_size(&value()),
            "--runs" => parsed.runs = value().parse().expect("runs"),
            "--warmup" => parsed.warmup = value().parse().expect("warmup"),
            "--workdir" => parsed.workdir = PathBuf::from(value()),
            "--out" => parsed.out = value(),
            "--source" => parsed.source = Some(PathBuf::from(value())),
            other => panic!("unknown argument: {other}"),
        }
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

fn sha256_file(path: &Path) -> String {
    atena_transfer::sha256_file(path).expect("hash source file")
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
    let mut state: u64 = 0x123456789abcdef;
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

#[allow(clippy::too_many_arguments)]
fn record(
    out: &str,
    platform: &str,
    protocol: &str,
    workload: &str,
    size: u64,
    run: usize,
    elapsed_ns: u128,
    cpu_ns: u64,
    peak_kb: u64,
    rss_before_kb: u64,
    latency_us: f64,
    mib_per_s: f64,
    verified: bool,
) {
    use std::io::Write as _;
    let Ok(mut file) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(out)
    else {
        return;
    };
    let line = format!(
        "{platform},{protocol},{workload},{size},{run},{elapsed_ns},{cpu_ns},{peak_kb},{rss_before_kb},{latency_us:.3},{mib_per_s:.3},{}\n",
        if verified { 1 } else { 0 }
    );
    let _ = file.write_all(line.as_bytes());
}

struct Pending {
    rss_before_kb: u64,
    cpu0: u64,
    started: Instant,
}

fn start_measure() -> Pending {
    Pending {
        rss_before_kb: status_kb("VmRSS"),
        cpu0: cpu_now_ns(),
        started: Instant::now(),
    }
}

#[allow(clippy::too_many_arguments)]
fn end_measure(
    pending: Pending,
    verified: bool,
    args: &Args,
    size: u64,
    latency: bool,
    run: usize,
) {
    let elapsed = pending.started.elapsed();
    let cpu1 = cpu_now_ns();
    let mut peak = status_kb("VmHWM");
    if peak < pending.rss_before_kb {
        peak = pending.rss_before_kb;
    }
    let latency_us = if latency {
        elapsed.as_nanos() as f64 / LATENCY_MESSAGES as f64 / 1000.0
    } else {
        0.0
    };
    let mib_per_s = if latency {
        0.0
    } else {
        let mib = size as f64 / (1024.0 * 1024.0);
        mib / (elapsed.as_nanos() as f64 / 1_000_000_000.0)
    };
    record(
        &args.out,
        &args.platform,
        &args.protocol,
        &args.workload,
        size,
        run,
        elapsed.as_nanos(),
        cpu1.saturating_sub(pending.cpu0),
        peak,
        pending.rss_before_kb,
        latency_us,
        mib_per_s,
        verified,
    );
}

async fn receive_http_upload(mut body: Incoming, workdir: &Path) -> Result<String, String> {
    let path = workdir.join("http-upload.tmp");
    let mut file = std::io::BufWriter::new(File::create(&path).map_err(|e| e.to_string())?);
    let mut hasher = Sha256::new();
    while let Some(frame) = body.frame().await {
        let frame = frame.map_err(|e| e.to_string())?;
        if let Some(data) = frame.data_ref() {
            hasher.update(data);
            file.write_all(data).map_err(|e| e.to_string())?;
        }
    }
    file.flush().map_err(|e| e.to_string())?;
    Ok(encode_hex(&hasher.finalize()))
}

fn encode_hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

async fn http_service(
    req: Request<Incoming>,
    workdir: Arc<PathBuf>,
) -> Result<Response<Full<Bytes>>, Infallible> {
    let path = req.uri().path().to_string();
    if path == "/upload" && req.method() == hyper::Method::POST {
        match receive_http_upload(req.into_body(), workdir.as_path()).await {
            Ok(hash) => Ok(Response::new(Full::new(Bytes::from(hash)))),
            Err(error) => Ok(Response::builder()
                .status(500)
                .body(Full::new(Bytes::from(error)))
                .unwrap()),
        }
    } else if path == "/ping" {
        if req.method() == hyper::Method::POST {
            match req.into_body().collect().await {
                Ok(collected) => Ok(Response::new(Full::new(collected.to_bytes()))),
                Err(error) => Ok(Response::builder()
                    .status(500)
                    .body(Full::new(Bytes::from(error.to_string())))
                    .unwrap()),
            }
        } else {
            Ok(Response::new(Full::new(Bytes::from_static(b"ok"))))
        }
    } else {
        Ok(Response::builder()
            .status(404)
            .body(Full::new(Bytes::from_static(b"not found")))
            .unwrap())
    }
}

async fn start_http1_server(workdir: PathBuf) -> Result<u16, String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let workdir = Arc::new(workdir);
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                break;
            };
            let workdir = workdir.clone();
            tokio::spawn(async move {
                let service = service_fn(move |req| http_service(req, workdir.clone()));
                let _ = hyper::server::conn::http1::Builder::new()
                    .keep_alive(true)
                    .serve_connection(TokioIo::new(stream), service)
                    .await;
            });
        }
    });
    Ok(port)
}

async fn start_http2_server(workdir: PathBuf) -> Result<u16, String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let workdir = Arc::new(workdir);
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                break;
            };
            let workdir = workdir.clone();
            tokio::spawn(async move {
                let service = service_fn(move |req| http_service(req, workdir.clone()));
                let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new())
                    .serve_connection(TokioIo::new(stream), service)
                    .await;
            });
        }
    });
    Ok(port)
}

type BoxIoBody = http_body_util::combinators::BoxBody<Bytes, std::io::Error>;

fn full_body(data: Bytes) -> BoxIoBody {
    Full::new(data)
        .map_err(|never| match never {})
        .boxed()
}

async fn file_body(path: PathBuf) -> BoxIoBody {
    let stream = ReaderStream::with_capacity(
        tokio::fs::File::open(path).await.expect("open source for upload"),
        1024 * 1024,
    )
    .map(|item| {
        item.map(|bytes| Frame::data(Bytes::from(bytes)))
            .map_err(|error| std::io::Error::new(std::io::ErrorKind::Other, error))
    });
    BodyExt::boxed(StreamBody::new(stream))
}

async fn response_text(response: Response<Incoming>) -> Result<String, String> {
    let collected = response.into_body().collect().await.map_err(|e| e.to_string())?;
    String::from_utf8(collected.to_bytes().to_vec()).map_err(|e| e.to_string())
}

async fn run_http(args: &Args, http2: bool) -> Result<(), String> {
    let port = if http2 {
        start_http2_server(args.workdir.clone()).await?
    } else {
        start_http1_server(args.workdir.clone()).await?
    };
    let stream = tokio::net::TcpStream::connect(("127.0.0.1", port))
        .await
        .map_err(|e| e.to_string())?;
    let io = TokioIo::new(stream);

    if http2 {
        let (mut sender, connection) =
            hyper::client::conn::http2::handshake::<_, _, BoxIoBody>(TokioExecutor::new(), io)
                .await
                .map_err(|e| e.to_string())?;
        tokio::spawn(async move {
            let _ = connection.await;
        });
        if args.workload == "latency" {
            let payload = Bytes::from(vec![b'p'; args.size as usize]);
            let uri = "http://localhost/ping";
            macro_rules! op { () => { async {
                let mut verified = true;
                for _ in 0..LATENCY_MESSAGES {
                    let request = Request::builder()
                        .method("POST")
                        .uri(uri)
                        .body(full_body(payload.clone()))
                        .map_err(|e| e.to_string())?;
                    let response = sender
                        .send_request(request)
                        .await
                        .map_err(|e| e.to_string())?;
                    let body = response
                        .into_body()
                        .collect()
                        .await
                        .map_err(|e| e.to_string())?;
                    let bytes = body.to_bytes();
                    if bytes.len() != payload.len() || bytes[0] != payload[0] {
                        verified = false;
                    }
                }
                Ok::<bool, String>(verified)
            } }; }
            for _ in 0..args.warmup {
                op!().await?;
            }
            for run in 1..=args.runs {
                let pending = start_measure();
                let verified = op!().await?;
                end_measure(pending, verified, args, args.size, true, run);
            }
        } else {
            let source = args.source.clone().expect("source path required");
            let expected = sha256_file(&source);
            macro_rules! op { () => { async {
                let body = file_body(source.clone()).await;
                let request = Request::builder()
                    .method("POST")
                    .uri("http://localhost/upload")
                    .body(body)
                    .map_err(|e| e.to_string())?;
                let response = sender
                    .send_request(request)
                    .await
                    .map_err(|e| e.to_string())?;
                let hash = response_text(response).await?;
                Ok::<bool, String>(hash == expected)
            } }; }
            for _ in 0..args.warmup {
                op!().await?;
            }
            for run in 1..=args.runs {
                let pending = start_measure();
                let verified = op!().await?;
                end_measure(pending, verified, args, args.size, false, run);
            }
        }
    } else {
        let (mut sender, connection) = hyper::client::conn::http1::handshake::<_, BoxIoBody>(io)
            .await
            .map_err(|e| e.to_string())?;
        tokio::spawn(async move {
            let _ = connection.await;
        });
        if args.workload == "latency" {
            let payload = Bytes::from(vec![b'p'; args.size as usize]);
            macro_rules! op { () => { async {
                let mut verified = true;
                for _ in 0..LATENCY_MESSAGES {
                    let request = Request::builder()
                        .method("POST")
                        .uri("/ping")
                        .header("host", "localhost")
                        .body(full_body(payload.clone()))
                        .map_err(|e| e.to_string())?;
                    let response = sender
                        .send_request(request)
                        .await
                        .map_err(|e| e.to_string())?;
                    let body = response
                        .into_body()
                        .collect()
                        .await
                        .map_err(|e| e.to_string())?;
                    let bytes = body.to_bytes();
                    if bytes.len() != payload.len() || bytes[0] != payload[0] {
                        verified = false;
                    }
                }
                Ok::<bool, String>(verified)
            } }; }
            for _ in 0..args.warmup {
                op!().await?;
            }
            for run in 1..=args.runs {
                let pending = start_measure();
                let verified = op!().await?;
                end_measure(pending, verified, args, args.size, true, run);
            }
        } else {
            let source = args.source.clone().expect("source path required");
            let expected = sha256_file(&source);
            macro_rules! op { () => { async {
                let body = file_body(source.clone()).await;
                let request = Request::builder()
                    .method("POST")
                    .uri("/upload")
                    .header("host", "localhost")
                    .body(body)
                    .map_err(|e| e.to_string())?;
                let response = sender
                    .send_request(request)
                    .await
                    .map_err(|e| e.to_string())?;
                let hash = response_text(response).await?;
                Ok::<bool, String>(hash == expected)
            } }; }
            for _ in 0..args.warmup {
                op!().await?;
            }
            for run in 1..=args.runs {
                let pending = start_measure();
                let verified = op!().await?;
                end_measure(pending, verified, args, args.size, false, run);
            }
        }
    }
    Ok(())
}

async fn run_websocket(args: &Args) -> Result<(), String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let latency_mode = args.workload == "latency";
    let workdir = args.workdir.clone();
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                break;
            };
            let workdir = workdir.clone();
            tokio::spawn(async move {
                let Ok(ws) = tokio_tungstenite::accept_async(stream).await else {
                    return;
                };
                let (mut writer, mut reader) = ws.split();
                if latency_mode {
                    while let Some(Ok(message)) = reader.next().await {
                        if message.is_binary() || message.is_text() {
                            if writer.send(message).await.is_err() {
                                break;
                            }
                        }
                    }
                } else {
                    let path = workdir.join("ws-upload.tmp");
                    let mut file =
                        std::io::BufWriter::new(File::create(&path).expect("ws temp"));
                    let mut hasher = Sha256::new();
                    while let Some(Ok(message)) = reader.next().await {
                        match message {
                            tokio_tungstenite::tungstenite::Message::Binary(data) => {
                                hasher.update(&data);
                                let _ = file.write_all(&data);
                            }
                            tokio_tungstenite::tungstenite::Message::Text(text)
                                if text == "END" =>
                            {
                                let _ = file.flush();
                                let summary =
                                    format!("{}:{}", encode_hex(&hasher.finalize()), 0);
                                if writer
                                    .send(tokio_tungstenite::tungstenite::Message::Text(summary))
                                    .await
                                    .is_err()
                                {
                                    break;
                                }
                                file = std::io::BufWriter::new(
                                    File::create(&path).expect("ws temp"),
                                );
                                hasher = Sha256::new();
                            }
                            tokio_tungstenite::tungstenite::Message::Close(_) => break,
                            _ => {}
                        }
                    }
                }
            });
        }
    });

    let url = format!("ws://127.0.0.1:{port}");
    let (ws, _) = tokio_tungstenite::connect_async(&url)
        .await
        .map_err(|e| e.to_string())?;
    let (mut writer, mut reader) = ws.split();

    if args.workload == "latency" {
        let payload = vec![b'w'; args.size as usize];
        macro_rules! op { () => { async {
            let mut verified = true;
            for _ in 0..LATENCY_MESSAGES {
                writer
                    .send(tokio_tungstenite::tungstenite::Message::Binary(
                        payload.clone(),
                    ))
                    .await
                    .map_err(|e| e.to_string())?;
                let reply = reader
                    .next()
                    .await
                    .ok_or("ws closed")?
                    .map_err(|e| e.to_string())?;
                match reply {
                    tokio_tungstenite::tungstenite::Message::Binary(data) => {
                        if data.len() != payload.len() || data[0] != payload[0] {
                            verified = false;
                        }
                    }
                    _ => verified = false,
                }
            }
            Ok::<bool, String>(verified)
        } }; }
        for _ in 0..args.warmup {
            op!().await?;
        }
        for run in 1..=args.runs {
            let pending = start_measure();
            let verified = op!().await?;
            end_measure(pending, verified, args, args.size, true, run);
        }
    } else {
        let source = args.source.clone().expect("source path required");
        let expected = sha256_file(&source);
        macro_rules! op { () => { async {
            let mut file = tokio::fs::File::open(&source)
                .await
                .map_err(|e| e.to_string())?;
            let mut buffer = vec![0_u8; 1024 * 1024];
            loop {
                let read = file.read(&mut buffer).await.map_err(|e| e.to_string())?;
                if read == 0 {
                    break;
                }
                writer
                    .send(tokio_tungstenite::tungstenite::Message::Binary(
                        buffer[..read].to_vec(),
                    ))
                    .await
                    .map_err(|e| e.to_string())?;
            }
            writer
                .send(tokio_tungstenite::tungstenite::Message::Text("END".into()))
                .await
                .map_err(|e| e.to_string())?;
            let reply = reader
                .next()
                .await
                .ok_or("ws closed")?
                .map_err(|e| e.to_string())?;
            let text = match reply {
                tokio_tungstenite::tungstenite::Message::Text(text) => text,
                _ => return Err("unexpected ws reply".into()),
            };
            let hash = text.split(':').next().unwrap_or("");
            Ok::<bool, String>(hash == expected)
        } }; }
        for _ in 0..args.warmup {
            op!().await?;
        }
        for run in 1..=args.runs {
            let pending = start_measure();
            let verified = op!().await?;
            end_measure(pending, verified, args, args.size, false, run);
        }
    }
    Ok(())
}

fn quic_configs() -> Result<(quinn::ServerConfig, quinn::ClientConfig, quinn::EndpointConfig), String> {
    let cert = rustls::pki_types::CertificateDer::from(
        include_bytes!("../../../bench/certs/cert.der").to_vec(),
    );
    let key = rustls::pki_types::PrivateKeyDer::Pkcs8(
        rustls::pki_types::PrivatePkcs8KeyDer::from(
            include_bytes!("../../../bench/certs/key.der").to_vec(),
        ),
    );
    let server_crypto = rustls::ServerConfig::builder()
        .with_no_client_auth()
        .with_single_cert(vec![cert.clone()], key)
        .map_err(|e| e.to_string())?;
    let server_config = quinn::ServerConfig::with_crypto(Arc::new(
        quinn::crypto::rustls::QuicServerConfig::try_from(server_crypto).map_err(|e| e.to_string())?,
    ));
    let mut roots = rustls::RootCertStore::empty();
    roots.add(cert).map_err(|e| e.to_string())?;
    let client_crypto = rustls::ClientConfig::builder()
        .with_root_certificates(roots)
        .with_no_client_auth();
    let client_config = quinn::ClientConfig::new(Arc::new(
        quinn::crypto::rustls::QuicClientConfig::try_from(client_crypto).map_err(|e| e.to_string())?,
    ));
    Ok((server_config, client_config, quinn::EndpointConfig::default()))
}

async fn quic_upload_stream(
    mut send: quinn::SendStream,
    mut recv: quinn::RecvStream,
    workdir: PathBuf,
) -> Result<(), String> {
    let mut marker = [0_u8; 1];
    recv.read_exact(&mut marker).await.map_err(|e| e.to_string())?;
    if marker[0] == b'P' {
        loop {
            let mut len_buf = [0_u8; 4];
            if recv.read_exact(&mut len_buf).await.is_err() {
                break;
            }
            let len = u32::from_be_bytes(len_buf) as usize;
            let mut payload = vec![0_u8; len];
            if recv.read_exact(&mut payload).await.is_err() {
                break;
            }
            if send.write_all(&len_buf).await.is_err() {
                break;
            }
            if send.write_all(&payload).await.is_err() {
                break;
            }
        }
        let _ = send.finish();
        return Ok(());
    }
    if marker[0] != b'U' {
        return Err("invalid quic marker".into());
    }
    let path = workdir.join("quic-upload.tmp");
    let mut file = std::io::BufWriter::new(File::create(&path).map_err(|e| e.to_string())?);
    let mut hasher = Sha256::new();
    let mut buffer = vec![0_u8; 256 * 1024];
    loop {
        let read = recv.read(&mut buffer).await.map_err(|e| e.to_string())?.unwrap_or(0);
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read]);
        file.write_all(&buffer[..read]).map_err(|e| e.to_string())?;
    }
    file.flush().map_err(|e| e.to_string())?;
    let response = encode_hex(&hasher.finalize());
    let _ = send.write_all(response.as_bytes()).await;
    let _ = send.finish();
    Ok(())
}

async fn run_quic(args: &Args) -> Result<(), String> {
    let (server_config, client_config, _) = quic_configs()?;
    let server_endpoint = quinn::Endpoint::server(server_config, "127.0.0.1:0".parse().unwrap())
        .map_err(|e| e.to_string())?;
    let addr = server_endpoint.local_addr().map_err(|e| e.to_string())?;
    let workdir = args.workdir.clone();
    tokio::spawn(async move {
        while let Some(incoming) = server_endpoint.accept().await {
            let Ok(connection) = incoming.await else {
                continue;
            };
            let workdir = workdir.clone();
            tokio::spawn(async move {
                loop {
                    match connection.accept_bi().await {
                        Ok((send, recv)) => {
                            let workdir = workdir.clone();
                            tokio::spawn(async move {
                                let _ = quic_upload_stream(send, recv, workdir).await;
                            });
                        }
                        Err(_) => break,
                    }
                }
            });
        }
    });
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    let mut client_endpoint = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap())
        .map_err(|e| e.to_string())?;
    client_endpoint.set_default_client_config(client_config);
    let connection = client_endpoint
        .connect(addr, "localhost")
        .map_err(|e| e.to_string())?
        .await
        .map_err(|e| e.to_string())?;

    if args.workload == "latency" {
        let (mut send, mut recv) = connection.open_bi().await.map_err(|e| e.to_string())?;
        send.write_all(b"P").await.map_err(|e| e.to_string())?;
        let payload = vec![b'q'; args.size as usize];
        macro_rules! op { () => { async {
            let mut verified = true;
            for _ in 0..LATENCY_MESSAGES {
                let len = (payload.len() as u32).to_be_bytes();
                send.write_all(&len).await.map_err(|e| e.to_string())?;
                send.write_all(&payload).await.map_err(|e| e.to_string())?;
                let mut len_buf = [0_u8; 4];
                recv.read_exact(&mut len_buf).await.map_err(|e| e.to_string())?;
                let expected_len = u32::from_be_bytes(len_buf) as usize;
                let mut reply = vec![0_u8; expected_len];
                recv.read_exact(&mut reply).await.map_err(|e| e.to_string())?;
                if expected_len != payload.len() || reply[0] != payload[0] {
                    verified = false;
                }
            }
            Ok::<bool, String>(verified)
        } }; }
        for _ in 0..args.warmup {
            op!().await?;
        }
        for run in 1..=args.runs {
            let pending = start_measure();
            let verified = op!().await?;
            end_measure(pending, verified, args, args.size, true, run);
        }
    } else {
        let source = args.source.clone().expect("source path required");
        let expected = sha256_file(&source);
        macro_rules! op { () => { async {
            let (mut send, mut recv) = connection.open_bi().await.map_err(|e| e.to_string())?;
            send.write_all(b"U").await.map_err(|e| e.to_string())?;
            let mut file = tokio::fs::File::open(&source)
                .await
                .map_err(|e| e.to_string())?;
            let mut buffer = vec![0_u8; 1024 * 1024];
            loop {
                let read = file.read(&mut buffer).await.map_err(|e| e.to_string())?;
                if read == 0 {
                    break;
                }
                send.write_all(&buffer[..read]).await.map_err(|e| e.to_string())?;
            }
            send.finish().map_err(|e| e.to_string())?;
            let response = recv
                .read_to_end(1024 * 1024)
                .await
                .map_err(|e| e.to_string())?;
            let hash = String::from_utf8_lossy(&response);
            Ok::<bool, String>(hash == expected)
        } }; }
        for _ in 0..args.warmup {
            op!().await?;
        }
        for run in 1..=args.runs {
            let pending = start_measure();
            let verified = op!().await?;
            end_measure(pending, verified, args, args.size, false, run);
        }
    }
    Ok(())
}

#[derive(Default)]
struct GrpcService {
    workdir: PathBuf,
}

#[tonic::async_trait]
impl grpc_proto::bench_server::Bench for GrpcService {
    async fn ping(
        &self,
        request: tonic::Request<grpc_proto::PingRequest>,
    ) -> Result<tonic::Response<grpc_proto::PingResponse>, tonic::Status> {
        Ok(tonic::Response::new(grpc_proto::PingResponse {
            payload: request.into_inner().payload,
        }))
    }

    async fn upload(
        &self,
        request: tonic::Request<tonic::Streaming<grpc_proto::Chunk>>,
    ) -> Result<tonic::Response<grpc_proto::UploadSummary>, tonic::Status> {
        let mut stream = request.into_inner();
        let path = self.workdir.join("grpc-upload.tmp");
        let mut file = std::io::BufWriter::new(
            File::create(&path).map_err(|e| tonic::Status::internal(e.to_string()))?,
        );
        let mut hasher = Sha256::new();
        let mut size = 0u64;
        while let Some(chunk) = stream.message().await? {
            size += chunk.data.len() as u64;
            hasher.update(&chunk.data);
            file.write_all(&chunk.data)
                .map_err(|e| tonic::Status::internal(e.to_string()))?;
        }
        file.flush().map_err(|e| tonic::Status::internal(e.to_string()))?;
        Ok(tonic::Response::new(grpc_proto::UploadSummary {
            sha256: encode_hex(&hasher.finalize()),
            size,
        }))
    }
}

async fn run_grpc(args: &Args) -> Result<(), String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let incoming = tokio_stream::wrappers::TcpListenerStream::new(listener);
    let service = GrpcService {
        workdir: args.workdir.clone(),
    };
    tokio::spawn(async move {
        let _ = tonic::transport::Server::builder()
            .add_service(grpc_proto::bench_server::BenchServer::new(service))
            .serve_with_incoming(incoming)
            .await;
    });
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    let mut client = grpc_proto::bench_client::BenchClient::connect(format!("http://127.0.0.1:{port}"))
        .await
        .map_err(|e| e.to_string())?;

    if args.workload == "latency" {
        let payload = vec![b'g'; args.size as usize];
        macro_rules! op { () => { async {
            let mut verified = true;
            for _ in 0..LATENCY_MESSAGES {
                let response = client
                    .ping(grpc_proto::PingRequest {
                        payload: payload.clone(),
                    })
                    .await
                    .map_err(|e| e.to_string())?
                    .into_inner();
                if response.payload.len() != payload.len() || response.payload[0] != payload[0] {
                    verified = false;
                }
            }
            Ok::<bool, String>(verified)
        } }; }
        for _ in 0..args.warmup {
            op!().await?;
        }
        for run in 1..=args.runs {
            let pending = start_measure();
            let verified = op!().await?;
            end_measure(pending, verified, args, args.size, true, run);
        }
    } else {
        let source = args.source.clone().expect("source path required");
        let expected = sha256_file(&source);
        macro_rules! op { () => { async {
            let (tx, rx) = tokio::sync::mpsc::channel::<grpc_proto::Chunk>(8);
            let producer_source = source.clone();
            let producer = tokio::spawn(async move {
                let mut file = tokio::fs::File::open(&producer_source).await.unwrap();
                let mut buffer = vec![0_u8; 1024 * 1024];
                loop {
                    let read = file.read(&mut buffer).await.unwrap();
                    if read == 0 {
                        break;
                    }
                    if tx
                        .send(grpc_proto::Chunk {
                            data: buffer[..read].to_vec(),
                        })
                        .await
                        .is_err()
                    {
                        break;
                    }
                }
            });
            let summary = client
                .upload(tokio_stream::wrappers::ReceiverStream::new(rx))
                .await
                .map_err(|e| e.to_string())?
                .into_inner();
            let _ = producer.await;
            Ok::<bool, String>(summary.sha256 == expected)
        } }; }
        for _ in 0..args.warmup {
            op!().await?;
        }
        for run in 1..=args.runs {
            let pending = start_measure();
            let verified = op!().await?;
            end_measure(pending, verified, args, args.size, false, run);
        }
    }
    Ok(())
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args = parse_args();
    std::fs::create_dir_all(&args.workdir)?;
    let source = match args.source.clone() {
        Some(path) => path,
        None => {
            let path = args.workdir.join(format!("source-{}.bin", args.size));
            generate_fixture(&path, args.size);
            path
        }
    };
    let mut args = args;
    if args.source.is_none() {
        args.source = Some(source);
    }
    match args.protocol.as_str() {
        "http1" => run_http(&args, false).await?,
        "http2" => run_http(&args, true).await?,
        "websocket" => run_websocket(&args).await?,
        "quic" => run_quic(&args).await?,
        "grpc" => run_grpc(&args).await?,
        other => return Err(format!("unknown protocol: {other}").into()),
    }
    Ok(())
}
