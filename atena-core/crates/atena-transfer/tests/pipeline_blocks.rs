use atena_transfer::*;
use std::fs;

#[test]
fn copy_hash_write_matches_direct_hash() {
    let dir = std::env::temp_dir().join(format!("atena-pipeline-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let src = dir.join("src.bin");
    let dst = dir.join("dst.bin");
    let data: Vec<u8> = (0..300_000u32).map(|i| (i % 251) as u8).collect();
    fs::write(&src, &data).unwrap();
    let expected = sha256_hex(&data);
    let digest = copy_hash_write(&src, &dst, Some(&expected), None, true).unwrap();
    assert_eq!(digest.sha256, expected);
    assert_eq!(digest.size, data.len() as u64);
    assert_eq!(fs::read(&dst).unwrap(), data);
    fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn block_io_roundtrip_and_resume_order() {
    let dir = std::env::temp_dir().join(format!("atena-blocks-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let src = dir.join("src.bin");
    let out = dir.join("out.bin");
    let data: Vec<u8> = (0..2_500_000u32).map(|i| ((i * 7) % 253) as u8).collect();
    fs::write(&src, &data).unwrap();
    let manifest = build_block_manifest(&src, 256 * 1024).unwrap();
    assert_eq!(manifest.block_count, 10);
    for index in [3u32, 0, 9, 5, 1, 8, 2, 7, 4, 6] {
        let block = read_block(&src, &manifest, index).unwrap();
        write_block(&out, &manifest, index, &block, false).unwrap();
    }
    assert!(verify_reconstructed_file(&out, &manifest).unwrap());
    let block = read_block(&src, &manifest, 2).unwrap();
    let tampered = vec![0u8; block.len()];
    assert!(matches!(
        write_block(&out, &manifest, 2, &tampered, false),
        Err(TransferError::IntegrityMismatch)
    ));
    fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn gzip_roundtrip_and_limit() {
    let data: Vec<u8> = (0..1_000_000u32).map(|i| (i % 17) as u8).collect();
    let compressed = gzip_compress_bytes(&data, 6).unwrap();
    assert!(compressed.len() < data.len());
    assert_eq!(gzip_decompress_bytes(&compressed, 2_000_000).unwrap(), data);
    assert!(matches!(
        gzip_decompress_bytes(&compressed, 10),
        Err(TransferError::FileTooLarge)
    ));
}
