//! Versioned block manifests for streaming file transfers.
//!
//! A manifest describes how one file version is split into blocks, with the
//! SHA-256 of the whole content and of every block. The split is fixed per
//! manifest, so changing the default block size later never changes a file
//! already being distributed. Building and verifying a manifest streams the
//! file with a fixed 64 KiB read buffer; memory use does not grow with the
//! file or the block size.

use crate::{is_sha256_hex, sha256_hex, TransferError, FILE_HASH_BUFFER_BYTES};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::Read;
use std::path::Path;

/// Wire format identifier of the block manifest contract.
pub const BLOCK_MANIFEST_FORMAT: &str = "atena-block-manifest-v1";

/// Version of the block manifest contract.
pub const BLOCK_MANIFEST_VERSION: u32 = 1;

/// Default block size selected by the benchmark in `docs/BENCHMARKS.md`.
pub const DEFAULT_BLOCK_SIZE_BYTES: u64 = 1024 * 1024;

/// Block sizes evaluated by the benchmark harness and documented as candidates.
pub const CANDIDATE_BLOCK_SIZES_BYTES: [u64; 6] = [
    256 * 1024,
    512 * 1024,
    1024 * 1024,
    2 * 1024 * 1024,
    4 * 1024 * 1024,
    8 * 1024 * 1024,
];

/// One block of a file manifest. `offset` is relative to the file start and
/// `size` is the number of content bytes; the last block may be shorter.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockDescriptor {
    pub index: u32,
    pub offset: u64,
    pub size: u64,
    pub sha256: String,
}

/// Versioned file manifest shared by transfer paths and future block engines.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockManifest {
    pub format: String,
    pub version: u32,
    pub sha256: String,
    pub size: u64,
    pub block_size: u64,
    pub block_count: u32,
    pub blocks: Vec<BlockDescriptor>,
}

impl BlockManifest {
    /// Rejects inconsistent, out-of-order, overlapping or malformed manifests.
    pub fn validate(&self) -> Result<(), TransferError> {
        if self.format != BLOCK_MANIFEST_FORMAT || self.version != BLOCK_MANIFEST_VERSION {
            return Err(TransferError::InvalidManifest);
        }
        if !is_lowercase_sha256_hex(&self.sha256) || self.block_size == 0 {
            return Err(TransferError::InvalidManifest);
        }
        if self.block_count as usize != self.blocks.len() {
            return Err(TransferError::InvalidManifest);
        }
        let last = self.blocks.len().saturating_sub(1);
        let mut expected_offset = 0_u64;
        for (position, block) in self.blocks.iter().enumerate() {
            if block.index as usize != position || block.offset != expected_offset {
                return Err(TransferError::InvalidManifest);
            }
            if block.size == 0 || block.size > self.block_size {
                return Err(TransferError::InvalidManifest);
            }
            if position != last && block.size != self.block_size {
                return Err(TransferError::InvalidManifest);
            }
            if !is_lowercase_sha256_hex(&block.sha256) {
                return Err(TransferError::InvalidManifest);
            }
            expected_offset = expected_offset
                .checked_add(block.size)
                .ok_or(TransferError::InvalidManifest)?;
        }
        if expected_offset != self.size {
            return Err(TransferError::InvalidManifest);
        }
        Ok(())
    }
}

/// Builds a block manifest by streaming `path` once with a fixed 64 KiB buffer.
///
/// The whole-file hash and the per-block hashes are computed from the same
/// bytes read, without loading the file or a full block into memory.
pub fn build_block_manifest(path: &Path, block_size: u64) -> Result<BlockManifest, TransferError> {
    if block_size == 0 {
        return Err(TransferError::InvalidBlockSize);
    }
    let mut file = File::open(path)?;
    let mut buffer = vec![0_u8; FILE_HASH_BUFFER_BYTES];
    let mut file_hasher = Sha256::new();
    let mut block_hasher = Sha256::new();
    let mut blocks: Vec<BlockDescriptor> = Vec::new();
    let mut block_offset = 0_u64;
    let mut block_length = 0_u64;

    loop {
        let read = file.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        let mut slice = &buffer[..read];
        while !slice.is_empty() {
            let remaining = block_size - block_length;
            let take = remaining.min(slice.len() as u64) as usize;
            let chunk = &slice[..take];
            file_hasher.update(chunk);
            block_hasher.update(chunk);
            block_length += take as u64;
            slice = &slice[take..];
            if block_length == block_size {
                let index =
                    u32::try_from(blocks.len()).map_err(|_| TransferError::InvalidManifest)?;
                blocks.push(BlockDescriptor {
                    index,
                    offset: block_offset,
                    size: block_length,
                    sha256: encode_lower_hex(&block_hasher.finalize_reset()),
                });
                block_offset = block_offset
                    .checked_add(block_length)
                    .ok_or(TransferError::InvalidManifest)?;
                block_length = 0;
            }
        }
    }

    if block_length > 0 {
        let index = u32::try_from(blocks.len()).map_err(|_| TransferError::InvalidManifest)?;
        blocks.push(BlockDescriptor {
            index,
            offset: block_offset,
            size: block_length,
            sha256: encode_lower_hex(&block_hasher.finalize()),
        });
        block_offset = block_offset
            .checked_add(block_length)
            .ok_or(TransferError::InvalidManifest)?;
    }

    let block_count = u32::try_from(blocks.len()).map_err(|_| TransferError::InvalidManifest)?;
    let manifest = BlockManifest {
        format: BLOCK_MANIFEST_FORMAT.to_string(),
        version: BLOCK_MANIFEST_VERSION,
        sha256: encode_lower_hex(&file_hasher.finalize()),
        size: block_offset,
        block_size,
        block_count,
        blocks,
    };
    manifest.validate()?;
    Ok(manifest)
}

/// Serializes a validated manifest to deterministic JSON.
pub fn manifest_to_json(manifest: &BlockManifest) -> Result<String, TransferError> {
    manifest.validate()?;
    serde_json::to_string(manifest).map_err(|_| TransferError::InvalidManifest)
}

/// Parses and validates a block manifest received from another peer or storage.
pub fn manifest_from_json(json: &str) -> Result<BlockManifest, TransferError> {
    let manifest: BlockManifest =
        serde_json::from_str(json).map_err(|_| TransferError::InvalidManifest)?;
    manifest.validate()?;
    Ok(manifest)
}

/// Streams `path` again and checks every block descriptor and the full hash
/// against `manifest`.
pub fn verify_file_block_manifest(
    path: &Path,
    manifest: &BlockManifest,
) -> Result<bool, TransferError> {
    manifest.validate()?;
    let actual = build_block_manifest(path, manifest.block_size)?;
    Ok(&actual == manifest)
}

fn is_lowercase_sha256_hex(value: &str) -> bool {
    is_sha256_hex(value)
        && value
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}

fn encode_lower_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

/// Convenience: manifest of an in-memory slice, for callers that already hold
/// small content (tests and small metadata blobs).
pub fn build_block_manifest_bytes(
    data: &[u8],
    block_size: u64,
) -> Result<BlockManifest, TransferError> {
    if block_size == 0 {
        return Err(TransferError::InvalidBlockSize);
    }
    let blocks = data
        .chunks(block_size.min(usize::MAX as u64) as usize)
        .enumerate()
        .map(|(position, chunk)| {
            let index = u32::try_from(position).map_err(|_| TransferError::InvalidManifest)?;
            Ok(BlockDescriptor {
                index,
                offset: (position as u64)
                    .checked_mul(block_size)
                    .ok_or(TransferError::InvalidManifest)?,
                size: chunk.len() as u64,
                sha256: sha256_hex(chunk),
            })
        })
        .collect::<Result<Vec<_>, TransferError>>()?;
    let block_count = u32::try_from(blocks.len()).map_err(|_| TransferError::InvalidManifest)?;
    let manifest = BlockManifest {
        format: BLOCK_MANIFEST_FORMAT.to_string(),
        version: BLOCK_MANIFEST_VERSION,
        sha256: sha256_hex(data),
        size: data.len() as u64,
        block_size,
        block_count,
        blocks,
    };
    manifest.validate()?;
    Ok(manifest)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;
    use std::io::Write;
    use std::path::PathBuf;

    fn temp_path(label: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "atena-transfer-manifest-{label}-{}-{}.bin",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .expect("clock")
                .as_nanos()
        ))
    }

    fn write_temp(label: &str, bytes: &[u8]) -> PathBuf {
        let path = temp_path(label);
        let mut file = File::create(&path).expect("create fixture");
        file.write_all(bytes).expect("write fixture");
        path
    }

    fn vector_bytes(vector: &Value) -> Vec<u8> {
        match vector["kind"].as_str().expect("kind") {
            "utf8" => vector["value"].as_str().expect("value").as_bytes().to_vec(),
            "mod251" => {
                let size = vector["size"].as_u64().expect("size") as usize;
                (0..size).map(|index| (index % 251) as u8).collect()
            }
            other => panic!("unsupported vector kind: {other}"),
        }
    }

    #[test]
    fn shared_manifest_vectors_match_rust_builder() {
        let root: Value = serde_json::from_str(include_str!(
            "../../../tests/vectors/block-manifest-v1.json"
        ))
        .expect("parse manifest vectors");
        assert_eq!(1, root["version"].as_u64().expect("version"));
        let vectors = root["vectors"].as_array().expect("vectors array");
        assert!(!vectors.is_empty());
        for vector in vectors {
            let name = vector["name"].as_str().expect("name");
            let bytes = vector_bytes(vector);
            let block_size = vector["blockSize"].as_u64().expect("blockSize");
            let path = write_temp(name, &bytes);
            let manifest = build_block_manifest(&path, block_size).expect("build manifest");
            let json = manifest_to_json(&manifest).expect("serialize manifest");
            let parsed: Value = serde_json::from_str(&json).expect("parse generated json");
            assert_eq!(
                vector["manifest"], parsed,
                "manifest json mismatch for {name}"
            );
            assert_eq!(
                manifest,
                build_block_manifest_bytes(&bytes, block_size).expect("bytes manifest"),
                "bytes builder mismatch for {name}"
            );
            let parsed_from_json = manifest_from_json(&json).expect("manifest from json");
            assert_eq!(manifest, parsed_from_json);
            assert!(
                verify_file_block_manifest(&path, &manifest).expect("verify manifest"),
                "manifest verification failed for {name}"
            );
            let expected_string = serde_json::to_string(&vector["manifest"]).expect("expected");
            let from_expected = manifest_from_json(&expected_string).expect("from expected");
            assert_eq!(manifest, from_expected);
            std::fs::remove_file(&path).expect("remove fixture");
        }
    }

    #[test]
    fn rejects_invalid_block_size_and_tampered_manifest() {
        let path = write_temp("tamper", &vec![7_u8; 1000]);
        assert!(matches!(
            build_block_manifest(&path, 0),
            Err(TransferError::InvalidBlockSize)
        ));
        let mut manifest = build_block_manifest(&path, 400).expect("build manifest");
        assert_eq!(manifest.blocks.len(), 3);
        manifest.blocks[1].sha256 = "0".repeat(64);
        assert!(!verify_file_block_manifest(&path, &manifest).expect("verify tampered"));
        assert!(matches!(manifest.validate(), Ok(())));
        // A structurally invalid manifest is rejected before reading the file.
        manifest.block_count = 99;
        assert!(matches!(
            manifest.validate(),
            Err(TransferError::InvalidManifest)
        ));
        assert!(matches!(
            verify_file_block_manifest(&path, &manifest),
            Err(TransferError::InvalidManifest)
        ));
        assert!(matches!(
            manifest_from_json("{\"format\":\"other\"}"),
            Err(TransferError::InvalidManifest)
        ));
        std::fs::remove_file(&path).expect("remove fixture");
    }

    #[test]
    fn empty_file_has_no_blocks_and_valid_manifest() {
        let path = write_temp("empty", b"");
        let manifest = build_block_manifest(&path, DEFAULT_BLOCK_SIZE_BYTES).expect("build");
        assert_eq!(0, manifest.size);
        assert_eq!(0, manifest.block_count);
        assert!(manifest.blocks.is_empty());
        assert_eq!(sha256_hex(b""), manifest.sha256);
        assert!(verify_file_block_manifest(&path, &manifest).expect("verify"));
        std::fs::remove_file(&path).expect("remove fixture");
    }

    #[test]
    fn one_past_block_boundary_produces_exact_split() {
        for size in [
            DEFAULT_BLOCK_SIZE_BYTES as usize - 1,
            DEFAULT_BLOCK_SIZE_BYTES as usize,
            DEFAULT_BLOCK_SIZE_BYTES as usize + 1,
        ] {
            let path = write_temp(&format!("boundary-{size}"), &vec![3_u8; size]);
            let manifest = build_block_manifest(&path, DEFAULT_BLOCK_SIZE_BYTES).expect("build");
            assert_eq!(size as u64, manifest.size);
            let expected_blocks = if size <= DEFAULT_BLOCK_SIZE_BYTES as usize {
                1
            } else {
                2
            };
            assert_eq!(expected_blocks, manifest.block_count);
            assert_eq!(
                size as u64,
                manifest.blocks.iter().map(|block| block.size).sum::<u64>()
            );
            std::fs::remove_file(&path).expect("remove fixture");
        }
    }
}
