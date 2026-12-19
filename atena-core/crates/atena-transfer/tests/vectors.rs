use atena_transfer::{sha256_file, sha256_hex, verify_file_sha256, Sha256Hasher};
use proptest::prelude::*;
use serde_json::Value;
use std::io::Write;
use std::path::PathBuf;

fn vectors_path() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../tests/vectors/sha256-v1.json")
}

fn vector_bytes(vector: &Value) -> Vec<u8> {
    match vector["kind"].as_str().expect("vector kind") {
        "utf8" => vector["value"]
            .as_str()
            .expect("utf8 value")
            .as_bytes()
            .to_vec(),
        "mod251" => {
            let size = vector["size"].as_u64().expect("size") as usize;
            (0..size).map(|index| (index % 251) as u8).collect()
        }
        "repeat" => {
            let pattern = vector["pattern"].as_str().expect("pattern").as_bytes();
            let size = vector["size"].as_u64().expect("size") as usize;
            pattern
                .iter()
                .copied()
                .cycle()
                .take(size)
                .collect::<Vec<u8>>()
        }
        other => panic!("unsupported vector kind: {other}"),
    }
}

#[test]
fn shared_vectors_match() {
    let json: Value =
        serde_json::from_str(&std::fs::read_to_string(vectors_path()).expect("read vectors"))
            .expect("parse vectors");
    assert_eq!(json["version"].as_u64(), Some(1));
    let vectors = json["vectors"].as_array().expect("vectors array");
    assert!(!vectors.is_empty());

    for vector in vectors {
        let name = vector["name"].as_str().expect("name");
        let data = vector_bytes(vector);
        let expected = vector["sha256"].as_str().expect("sha256");

        assert_eq!(sha256_hex(&data), expected, "one-shot vector {name}");

        let mut hasher = Sha256Hasher::new();
        for chunk in data.chunks(4096) {
            hasher.update(chunk).expect("update");
        }
        assert_eq!(
            hasher.finish().expect("finish"),
            expected,
            "incremental vector {name}"
        );
    }
}

#[test]
fn file_hash_matches_memory_and_verifies() {
    let data = (0..200_000)
        .map(|index| (index % 251) as u8)
        .collect::<Vec<u8>>();
    let expected = sha256_hex(&data);
    let path = std::env::temp_dir().join(format!(
        "atena-core-vector-file-{}-{}.bin",
        std::process::id(),
        expected
    ));
    {
        let mut file = std::fs::File::create(&path).expect("create temp file");
        file.write_all(&data).expect("write");
    }

    assert_eq!(sha256_file(&path).expect("hash file"), expected);
    assert!(verify_file_sha256(&path, &expected).expect("verify"));
    assert!(verify_file_sha256(&path, &expected.to_uppercase()).expect("verify uppercase"));
    assert!(!verify_file_sha256(&path, &"0".repeat(64)).expect("verify mismatch"));
    std::fs::remove_file(&path).expect("remove temp file");
}

#[test]
fn missing_file_returns_io_error() {
    let path = std::env::temp_dir().join("atena-core-missing-file-for-hash-test");
    let result = sha256_file(&path);
    assert!(matches!(result, Err(atena_transfer::TransferError::Io(_))));
}

proptest! {
    #[test]
    fn incremental_chunking_is_equivalent(data: Vec<u8>, chunk_size in 1usize..257) {
        let expected = sha256_hex(&data);
        let mut hasher = Sha256Hasher::new();
        for chunk in data.chunks(chunk_size) {
            hasher.update(chunk).expect("update");
        }
        prop_assert_eq!(hasher.finish().expect("finish"), expected);
    }
}
