use atena_transfer::{build_block_manifest, CANDIDATE_BLOCK_SIZES_BYTES, DEFAULT_BLOCK_SIZE_BYTES};
use criterion::{criterion_group, criterion_main, BenchmarkId, Criterion, Throughput};
use std::hint::black_box;
use std::io::Write;
use std::time::Duration;

fn bench_block_manifests(criterion: &mut Criterion) {
    let size = 64 * 1024 * 1024;
    let file_path = std::env::temp_dir().join(format!(
        "atena-core-blocks-criterion-{}.bin",
        std::process::id()
    ));
    {
        let mut file = std::fs::File::create(&file_path).expect("create benchmark file");
        let chunk: Vec<u8> = (0..1024 * 1024).map(|index| (index % 251) as u8).collect();
        for _ in 0..64 {
            file.write_all(&chunk).expect("write benchmark file");
        }
    }

    let mut group = criterion.benchmark_group("block_manifest_64MiB");
    group.sample_size(10);
    group.measurement_time(Duration::from_secs(2));
    group.throughput(Throughput::Bytes(size as u64));
    for block_size in CANDIDATE_BLOCK_SIZES_BYTES {
        let label = format!("{}KiB", block_size / 1024);
        assert_ne!(block_size, 0);
        assert_eq!(DEFAULT_BLOCK_SIZE_BYTES, 1024 * 1024);
        group.bench_with_input(
            BenchmarkId::from_parameter(label),
            &block_size,
            |bencher, block_size| {
                bencher.iter(|| {
                    build_block_manifest(black_box(&file_path), black_box(*block_size))
                        .expect("manifest")
                });
            },
        );
    }
    group.finish();

    let _ = std::fs::remove_file(file_path);
}

criterion_group!(benches, bench_block_manifests);
criterion_main!(benches);
