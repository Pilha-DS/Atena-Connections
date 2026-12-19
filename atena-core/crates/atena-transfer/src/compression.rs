//! GZIP compression/decompression preserving the standard gzip wire format so
//! files remain interoperable with `java.util.zip.GZIPInputStream/OutputStream`.
//! Streaming file variants use bounded buffers and an output limit.

use crate::TransferError;
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::{Compression, GzBuilder};
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Write};
use std::path::Path;

const IO_BUFFER_BYTES: usize = 256 * 1024;

/// Compresses `data` to GZIP with level 0..=9 (6 when omitted).
pub fn gzip_compress_bytes(data: &[u8], level: u32) -> Result<Vec<u8>, TransferError> {
    let level = level.min(9) as u32;
    let mut encoder = GzBuilder::new().write(Vec::with_capacity(data.len() / 2), Compression::new(level));
    encoder.write_all(data)?;
    encoder.finish().map_err(TransferError::Io)
}

/// Decompresses GZIP data, refusing output larger than `max_output_bytes`.
pub fn gzip_decompress_bytes(data: &[u8], max_output_bytes: u64) -> Result<Vec<u8>, TransferError> {
    let decoder = GzDecoder::new(data);
    let mut limited = decoder.take(max_output_bytes.saturating_add(1));
    let mut output = Vec::new();
    limited.read_to_end(&mut output)?;
    if output.len() as u64 > max_output_bytes {
        return Err(TransferError::FileTooLarge);
    }
    Ok(output)
}

/// Streams `src` through GZIP into `dst` with bounded memory.
pub fn gzip_compress_file(
    src: &Path,
    dst: &Path,
    level: u32,
) -> Result<u64, TransferError> {
    let input = File::open(src)?;
    let output = File::create(dst)?;
    let mut reader = BufReader::with_capacity(IO_BUFFER_BYTES, input);
    let mut writer = BufWriter::with_capacity(IO_BUFFER_BYTES, output);
    let mut encoder = GzEncoder::new(&mut writer, Compression::new(level.min(9)));
    let mut buffer = vec![0_u8; IO_BUFFER_BYTES];
    let mut read_total = 0_u64;
    loop {
        let read = reader.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        read_total += read as u64;
        encoder.write_all(&buffer[..read])?;
    }
    encoder.finish()?;
    writer.flush()?;
    Ok(read_total)
}

/// Streams a GZIP file into `dst`, refusing to write more than `max_output_bytes`.
pub fn gzip_decompress_file(
    src: &Path,
    dst: &Path,
    max_output_bytes: u64,
) -> Result<u64, TransferError> {
    let input = File::open(src)?;
    let output = File::create(dst)?;
    let mut decoder = GzDecoder::new(BufReader::with_capacity(IO_BUFFER_BYTES, input));
    let mut writer = BufWriter::with_capacity(IO_BUFFER_BYTES, output);
    let mut buffer = vec![0_u8; IO_BUFFER_BYTES];
    let mut written = 0_u64;
    loop {
        let read = decoder.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        written = written
            .checked_add(read as u64)
            .ok_or(TransferError::FileTooLarge)?;
        if written > max_output_bytes {
            return Err(TransferError::FileTooLarge);
        }
        writer.write_all(&buffer[..read])?;
    }
    writer.flush()?;
    Ok(written)
}
