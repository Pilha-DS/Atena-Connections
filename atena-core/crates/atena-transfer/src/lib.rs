//! Shared transfer primitives for the Atena Core.
//!
//! This crate currently contains the incremental and streaming SHA-256
//! implementation used for integrity validation. The hexadecimal output is
//! lowercase with 64 characters, matching the Kotlin `MessageDigest` path.

use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::{self, Read};
use std::path::Path;
use thiserror::Error;

pub mod block_io;
pub mod compression;
pub mod manifest;
pub mod pipeline;

pub use block_io::{
    is_block_present, read_block, validate_block_bytes, verify_block_file,
    verify_reconstructed_file, write_block, write_block_from_file,
};
pub use compression::{
    gzip_compress_bytes, gzip_compress_file, gzip_decompress_bytes, gzip_decompress_file,
};
pub use manifest::{
    build_block_manifest, build_block_manifest_bytes, manifest_from_json, manifest_to_json,
    verify_file_block_manifest, BlockDescriptor, BlockManifest, BLOCK_MANIFEST_FORMAT,
    BLOCK_MANIFEST_VERSION, CANDIDATE_BLOCK_SIZES_BYTES, DEFAULT_BLOCK_SIZE_BYTES,
};
pub use pipeline::{
    copy_hash_write, hash_file_checked, validate_expected, FileBlobWriter, FileDigest,
    PIPELINE_BUFFER_BYTES,
};

/// Fixed-size read buffer used by streaming file hashing (64 KiB).
pub const FILE_HASH_BUFFER_BYTES: usize = 64 * 1024;

/// Errors from transfer primitives. Messages never contain file content or
/// sensitive paths.
#[derive(Debug, Error)]
pub enum TransferError {
    #[error("sha256 hasher is already finalized")]
    HasherFinalized,

    #[error("expected sha256 must be 64 hexadecimal characters")]
    InvalidExpectedHash,

    #[error("block size must be positive")]
    InvalidBlockSize,

    #[error("invalid block manifest")]
    InvalidManifest,

    #[error("invalid block index")]
    InvalidBlockIndex,

    #[error("sha256 mismatch")]
    IntegrityMismatch,

    #[error("file too large")]
    FileTooLarge,

    #[error("i/o error while hashing")]
    Io(#[from] io::Error),
}

/// Incremental SHA-256 hasher.
///
/// The caller can feed chunks of any size and finalize once. After `finish`,
/// `update` and `finish` return [`TransferError::HasherFinalized`].
pub struct Sha256Hasher {
    inner: Option<Sha256>,
}

impl Sha256Hasher {
    /// Creates a new hasher.
    pub fn new() -> Self {
        Self {
            inner: Some(Sha256::new()),
        }
    }

    /// Feeds one chunk into the hasher.
    pub fn update(&mut self, data: &[u8]) -> Result<(), TransferError> {
        let hasher = self.inner.as_mut().ok_or(TransferError::HasherFinalized)?;
        hasher.update(data);
        Ok(())
    }

    /// Finalizes and returns lowercase hexadecimal SHA-256.
    pub fn finish(&mut self) -> Result<String, TransferError> {
        let hasher = self.inner.take().ok_or(TransferError::HasherFinalized)?;
        Ok(encode_hex(&hasher.finalize()))
    }
}

impl Default for Sha256Hasher {
    fn default() -> Self {
        Self::new()
    }
}

/// Returns lowercase hexadecimal SHA-256 of a byte slice.
pub fn sha256_hex(data: &[u8]) -> String {
    encode_hex(&Sha256::digest(data))
}

/// Returns the raw 32-byte SHA-256 digest of a byte slice.
pub fn sha256_bytes(data: &[u8]) -> Vec<u8> {
    Sha256::digest(data).to_vec()
}

/// Hashes a file incrementally with a fixed 64 KiB buffer.
pub fn sha256_file(path: &Path) -> Result<String, TransferError> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256Hasher::new();
    let mut buffer = vec![0_u8; FILE_HASH_BUFFER_BYTES];
    loop {
        let read = file.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read])?;
    }
    hasher.finish()
}

/// Checks whether the file content matches `expected_hex`.
///
/// Accepts uppercase or lowercase hexadecimal and validates that the expected
/// value has exactly 64 hex characters before reading the file.
pub fn verify_file_sha256(path: &Path, expected_hex: &str) -> Result<bool, TransferError> {
    if !is_sha256_hex(expected_hex) {
        return Err(TransferError::InvalidExpectedHash);
    }
    let actual = sha256_file(path)?;
    Ok(actual.eq_ignore_ascii_case(expected_hex))
}

/// Returns true when the value is exactly 64 hexadecimal characters.
pub fn is_sha256_hex(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
}

pub(crate) fn encode_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_vectors() {
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }

    #[test]
    fn incremental_matches_one_shot() {
        let data = b"atena incremental sha256";
        let mut hasher = Sha256Hasher::new();
        hasher.update(&data[..4]).expect("update");
        hasher.update(&data[4..11]).expect("update");
        hasher.update(&data[11..]).expect("update");
        assert_eq!(hasher.finish().expect("finish"), sha256_hex(data));
    }

    #[test]
    fn update_and_finish_after_finish_fail() {
        let mut hasher = Sha256Hasher::new();
        hasher.finish().expect("first finish");
        assert!(matches!(
            hasher.update(b"x"),
            Err(TransferError::HasherFinalized)
        ));
        assert!(matches!(
            hasher.finish(),
            Err(TransferError::HasherFinalized)
        ));
    }

    #[test]
    fn hash_is_lowercase_hex_of_64_chars() {
        let digest = sha256_hex(b"format check");
        assert_eq!(digest.len(), 64);
        assert!(digest
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte)));
    }

    #[test]
    fn verify_rejects_invalid_expected_hash() {
        let path = std::env::temp_dir().join("atena-transfer-verify-invalid.txt");
        std::fs::write(&path, b"abc").expect("write fixture");
        let result = verify_file_sha256(&path, "abc");
        std::fs::remove_file(&path).expect("remove fixture");
        assert!(matches!(result, Err(TransferError::InvalidExpectedHash)));
    }
}
