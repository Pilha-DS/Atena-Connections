//! Single-pass file processing: incremental read, SHA-256, optional
//! verification, incremental write and reusable buffers. Memory use is fixed
//! regardless of the file size and file contents never cross the FFI boundary.

use crate::{encode_hex, is_sha256_hex, TransferError};
use sha2::{Digest, Sha256};
use std::fs::{File, OpenOptions};
use std::io::{BufWriter, Read, Write};
use std::path::Path;

/// Fixed buffer used by file-to-file pipelines (256 KiB).
pub const PIPELINE_BUFFER_BYTES: usize = 256 * 1024;

/// Result of hashing (and optionally copying) a file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileDigest {
    pub sha256: String,
    pub size: u64,
}

/// Verifies the digest options used by the pipeline helpers.
pub fn validate_expected(expected_hex: &str) -> Result<(), TransferError> {
    if expected_hex.is_empty() || is_sha256_hex(expected_hex) {
        Ok(())
    } else {
        Err(TransferError::InvalidExpectedHash)
    }
}

/// Reads `src`, computes SHA-256 and writes `dst` in one pass with a reusable
/// buffer. On success `dst` is flushed (and fsynced when `sync` is true).
pub fn copy_hash_write(
    src: &Path,
    dst: &Path,
    expected_hex: Option<&str>,
    max_bytes: Option<u64>,
    sync: bool,
) -> Result<FileDigest, TransferError> {
    if let Some(expected) = expected_hex {
        validate_expected(expected)?;
    }
    let mut input = File::open(src)?;
    let output = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(dst)?;
    let mut output = BufWriter::with_capacity(PIPELINE_BUFFER_BYTES, output);
    let mut hasher = Sha256::new();
    let mut buffer = vec![0_u8; PIPELINE_BUFFER_BYTES];
    let mut total = 0_u64;
    loop {
        let read = input.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        total = total
            .checked_add(read as u64)
            .ok_or(TransferError::FileTooLarge)?;
        if let Some(limit) = max_bytes {
            if total > limit {
                return Err(TransferError::FileTooLarge);
            }
        }
        hasher.update(&buffer[..read]);
        output.write_all(&buffer[..read])?;
    }
    output.flush()?;
    let file = output
        .into_inner()
        .map_err(|error| TransferError::Io(error.into_error()))?;
    if sync {
        file.sync_all()?;
    }
    let sha256 = encode_hex(&hasher.finalize());
    if let Some(expected) = expected_hex {
        if !expected.is_empty() && !sha256.eq_ignore_ascii_case(expected) {
            return Err(TransferError::IntegrityMismatch);
        }
    }
    Ok(FileDigest { sha256, size: total })
}

/// Streams an existing file once to compute its SHA-256 and size, optionally
/// rejecting files larger than `max_bytes` and validating `expected_hex`.
pub fn hash_file_checked(
    path: &Path,
    expected_hex: Option<&str>,
    max_bytes: Option<u64>,
) -> Result<FileDigest, TransferError> {
    if let Some(expected) = expected_hex {
        validate_expected(expected)?;
    }
    let mut input = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0_u8; PIPELINE_BUFFER_BYTES];
    let mut total = 0_u64;
    loop {
        let read = input.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        total = total
            .checked_add(read as u64)
            .ok_or(TransferError::FileTooLarge)?;
        if let Some(limit) = max_bytes {
            if total > limit {
                return Err(TransferError::FileTooLarge);
            }
        }
        hasher.update(&buffer[..read]);
    }
    let sha256 = encode_hex(&hasher.finalize());
    if let Some(expected) = expected_hex {
        if !expected.is_empty() && !sha256.eq_ignore_ascii_case(expected) {
            return Err(TransferError::IntegrityMismatch);
        }
    }
    Ok(FileDigest { sha256, size: total })
}

/// Incremental writer that computes SHA-256 while bytes are written to disk.
/// Used to stream network uploads into the content-addressed store without
/// buffering the whole payload in RAM.
pub struct FileBlobWriter {
    output: Option<BufWriter<File>>,
    hasher: Sha256,
    size: u64,
    max_bytes: Option<u64>,
    finished: bool,
}

impl FileBlobWriter {
    pub fn begin(path: &Path, max_bytes: Option<u64>) -> Result<Self, TransferError> {
        let file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(path)?;
        Ok(Self {
            output: Some(BufWriter::with_capacity(PIPELINE_BUFFER_BYTES, file)),
            hasher: Sha256::new(),
            size: 0,
            max_bytes,
            finished: false,
        })
    }

    pub fn write_chunk(&mut self, data: &[u8]) -> Result<(), TransferError> {
        if self.finished {
            return Err(TransferError::HasherFinalized);
        }
        let next = self
            .size
            .checked_add(data.len() as u64)
            .ok_or(TransferError::FileTooLarge)?;
        if let Some(limit) = self.max_bytes {
            if next > limit {
                return Err(TransferError::FileTooLarge);
            }
        }
        let output = self
            .output
            .as_mut()
            .ok_or(TransferError::HasherFinalized)?;
        output.write_all(data)?;
        self.hasher.update(data);
        self.size = next;
        Ok(())
    }

    pub fn finish(mut self, sync: bool) -> Result<FileDigest, TransferError> {
        if self.finished {
            return Err(TransferError::HasherFinalized);
        }
        self.finished = true;
        let mut output = self
            .output
            .take()
            .ok_or(TransferError::HasherFinalized)?;
        output.flush()?;
        let file = output
            .into_inner()
            .map_err(|error| TransferError::Io(error.into_error()))?;
        if sync {
            file.sync_all()?;
        }
        let hasher = std::mem::replace(&mut self.hasher, Sha256::new());
        Ok(FileDigest {
            sha256: encode_hex(&hasher.finalize()),
            size: self.size,
        })
    }

    pub fn abort(mut self) {
        self.finished = true;
        self.output.take();
    }

    pub fn bytes_written(&self) -> u64 {
        self.size
    }
}
