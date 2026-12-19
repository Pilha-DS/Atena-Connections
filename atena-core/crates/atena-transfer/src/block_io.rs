//! Random-access verified block reads and writes driven by a block manifest.
//! Used for resumable, concurrent and multi-source transfers: each block is
//! verified against the manifest before it is accepted into the destination.

use crate::manifest::BlockManifest;
use crate::{is_sha256_hex, sha256_hex, TransferError, PIPELINE_BUFFER_BYTES};
use sha2::{Digest, Sha256};
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

fn descriptor<'a>(
    manifest: &'a BlockManifest,
    index: u32,
) -> Result<&'a crate::manifest::BlockDescriptor, TransferError> {
    manifest.validate()?;
    manifest
        .blocks
        .get(index as usize)
        .ok_or(TransferError::InvalidBlockIndex)
}

/// Reads and verifies a single block using a random-access seek.
pub fn read_block(
    path: &Path,
    manifest: &BlockManifest,
    index: u32,
) -> Result<Vec<u8>, TransferError> {
    let block = descriptor(manifest, index)?;
    let mut file = File::open(path)?;
    file.seek(SeekFrom::Start(block.offset))?;
    let mut data = vec![0_u8; block.size as usize];
    file.read_exact(&mut data)?;
    let actual = sha256_hex(&data);
    if !actual.eq_ignore_ascii_case(&block.sha256) {
        return Err(TransferError::IntegrityMismatch);
    }
    Ok(data)
}

/// Verifies that `data` is the exact block described by the manifest.
pub fn validate_block_bytes(
    manifest: &BlockManifest,
    index: u32,
    data: &[u8],
) -> Result<(), TransferError> {
    let block = descriptor(manifest, index)?;
    if data.len() as u64 != block.size {
        return Err(TransferError::IntegrityMismatch);
    }
    if !sha256_hex(data).eq_ignore_ascii_case(&block.sha256) {
        return Err(TransferError::IntegrityMismatch);
    }
    Ok(())
}

/// Writes a verified block into `path` at the offset declared by the manifest.
/// Creates the destination when missing so blocks can arrive out of order or
/// after an interrupted transfer.
pub fn write_block(
    path: &Path,
    manifest: &BlockManifest,
    index: u32,
    data: &[u8],
    sync: bool,
) -> Result<(), TransferError> {
    let block = descriptor(manifest, index)?;
    validate_block_bytes(manifest, index, data)?;
    let mut file = OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .open(path)?;
    file.seek(SeekFrom::Start(block.offset))?;
    file.write_all(data)?;
    if sync {
        file.sync_all()?;
    }
    Ok(())
}

/// Streams a block file into `payload` at the manifest offset while computing
/// SHA-256 in a single pass, then verifies the block descriptor. This avoids
/// holding a whole block in RAM and is the primitive used by multi-source and
/// resumable downloads.
pub fn write_block_from_file(
    payload: &Path,
    manifest: &BlockManifest,
    index: u32,
    block_path: &Path,
    sync: bool,
) -> Result<(), TransferError> {
    let block = descriptor(manifest, index)?;
    let mut source = File::open(block_path)?;
    let mut target = OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .open(payload)?;
    target.seek(SeekFrom::Start(block.offset))?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0_u8; PIPELINE_BUFFER_BYTES];
    let mut total = 0_u64;
    loop {
        let read = source.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        total += read as u64;
        if total > block.size {
            return Err(TransferError::IntegrityMismatch);
        }
        hasher.update(&buffer[..read]);
        target.write_all(&buffer[..read])?;
    }
    if total != block.size {
        return Err(TransferError::IntegrityMismatch);
    }
    let actual = crate::encode_hex(&hasher.finalize());
    if !actual.eq_ignore_ascii_case(&block.sha256) {
        return Err(TransferError::IntegrityMismatch);
    }
    if sync {
        target.sync_all()?;
    }
    Ok(())
}

/// Returns true when the block file matches the manifest descriptor.
pub fn verify_block_file(
    manifest: &BlockManifest,
    index: u32,
    block_path: &Path,
) -> Result<bool, TransferError> {
    let block = descriptor(manifest, index)?;
    let mut source = File::open(block_path)?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0_u8; PIPELINE_BUFFER_BYTES];
    let mut total = 0_u64;
    loop {
        let read = source.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        total += read as u64;
        if total > block.size {
            return Ok(false);
        }
        hasher.update(&buffer[..read]);
    }
    if total != block.size {
        return Ok(false);
    }
    let actual = crate::encode_hex(&hasher.finalize());
    Ok(actual.eq_ignore_ascii_case(&block.sha256))
}


/// Returns true when `path` already contains a block whose bytes match the
/// manifest descriptor. Used to resume transfers without re-downloading blocks.
pub fn is_block_present(
    path: &Path,
    manifest: &BlockManifest,
    index: u32,
) -> Result<bool, TransferError> {
    let block = descriptor(manifest, index)?;
    let mut file = match File::open(path) {
        Ok(file) => file,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(TransferError::Io(error)),
    };
    if file.metadata()?.len() < block.offset + block.size {
        return Ok(false);
    }
    if file.seek(SeekFrom::Start(block.offset)).is_err() {
        return Ok(false);
    }
    let mut hasher = Sha256::new();
    let mut remaining = block.size;
    let mut buffer = vec![0_u8; PIPELINE_BUFFER_BYTES.min(block.size as usize).max(1)];
    while remaining > 0 {
        let want = buffer.len().min(remaining as usize);
        match file.read(&mut buffer[..want]) {
            Ok(0) => return Ok(false),
            Ok(read) => {
                hasher.update(&buffer[..read]);
                remaining -= read as u64;
            }
            Err(error) => return Err(TransferError::Io(error)),
        }
    }
    let actual = crate::encode_hex(&hasher.finalize());
    Ok(actual.eq_ignore_ascii_case(&block.sha256))
}

/// Validates that `path` has the manifest size and full-file SHA-256.
pub fn verify_reconstructed_file(
    path: &Path,
    manifest: &BlockManifest,
) -> Result<bool, TransferError> {
    manifest.validate()?;
    let digest = crate::hash_file_checked(path, Some(&manifest.sha256), None)?;
    Ok(digest.size == manifest.size)
}

/// Checks that a digest string is a lowercase or uppercase SHA-256 value.
pub fn validate_hash(value: &str) -> bool {
    is_sha256_hex(value)
}
