use atena_transfer::{sha256_file, sha256_hex, Sha256Hasher};
use criterion::{criterion_group, criterion_main, BenchmarkId, Criterion, Throughput};
use std::hint::black_box;
use std::io::Write;

fn data_for_size(size: usize) -> Vec<u8> {
    (0..size).map(|index| (index % 251) as u8).collect()
}

fn bench_sha256(criterion: &mut Criterion) {
    let sizes = [
        ("1KiB", 1024usize),
        ("100KiB", 100 * 1024),
        ("1MiB", 1024 * 1024),
        ("10MiB", 10 * 1024 * 1024),
        ("100MiB", 100 * 1024 * 1024),
    ];

    let mut group = criterion.benchmark_group("sha256_byte_slice");
    for (label, size) in sizes {
        let data = data_for_size(size);
        group.throughput(Throughput::Bytes(size as u64));
        group.bench_with_input(
            BenchmarkId::from_parameter(label),
            &data,
            |bencher, data| {
                bencher.iter(|| sha256_hex(black_box(data)));
            },
        );
    }
    group.finish();

    let mut incremental = criterion.benchmark_group("sha256_incremental");
    for (label, size) in sizes.iter().take(4) {
        let data = data_for_size(*size);
        incremental.throughput(Throughput::Bytes(*size as u64));
        incremental.bench_with_input(
            BenchmarkId::from_parameter(label),
            &data,
            |bencher, data| {
                bencher.iter(|| {
                    let mut hasher = Sha256Hasher::new();
                    for chunk in data.chunks(64 * 1024) {
                        hasher.update(black_box(chunk)).expect("update");
                    }
                    hasher.finish().expect("finish")
                });
            },
        );
    }
    incremental.finish();

    let temp_dir = std::env::temp_dir();
    let file_path = temp_dir.join("atena-core-sha256-criterion.bin");
    let data = data_for_size(10 * 1024 * 1024);
    {
        let mut file = std::fs::File::create(&file_path).expect("create benchmark file");
        file.write_all(&data).expect("write benchmark file");
    }

    let mut file_group = criterion.benchmark_group("sha256_file_10MiB");
    file_group.throughput(Throughput::Bytes(data.len() as u64));
    file_group.bench_function("64KiB_buffer", |bencher| {
        bencher.iter(|| sha256_file(black_box(&file_path)).expect("hash file"));
    });
    file_group.finish();

    let _ = std::fs::remove_file(file_path);
}

criterion_group!(benches, bench_sha256);
criterion_main!(benches);
