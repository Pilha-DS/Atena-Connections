//! Direct JNI bridge used by the comparative benchmark harness (Linux JVM and
//! Android ART). Each method is coarse-grained: a whole file operation runs
//! in Rust with bounded memory, keeping Java/Kotlin only at the API boundary.

use atena_security as security;
use atena_transfer as transfer;
use atena_transfer::{manifest_from_json, manifest_to_json, BlockManifest, FileBlobWriter};
use jni::objects::{JByteArray, JByteBuffer, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::sync::Mutex;

static LAST_ERROR: Mutex<Option<String>> = Mutex::new(None);

fn set_error(message: impl Into<String>) {
    if let Ok(mut guard) = LAST_ERROR.lock() {
        *guard = Some(message.into());
    }
}

fn clear_error() {
    if let Ok(mut guard) = LAST_ERROR.lock() {
        *guard = None;
    }
}

fn java_error(env: &mut JNIEnv, context: &str, error: impl std::fmt::Display) {
    let message = format!("{context}: {error}");
    set_error(message.clone());
    let _ = env.throw_new("java/lang/RuntimeException", message);
}

fn get_path(env: &mut JNIEnv, value: &JString) -> Result<String, String> {
    env.get_string(value)
        .map(|s| String::from(s))
        .map_err(|e| format!("jni string: {e}"))
}

fn get_bytes(env: &mut JNIEnv, value: &JByteArray) -> Result<Vec<u8>, String> {
    env.convert_byte_array(value)
        .map_err(|e| format!("jni bytes: {e}"))
}

fn return_string(env: &mut JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn return_bytes(env: &mut JNIEnv, value: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

struct WriterHandle {
    path: std::path::PathBuf,
    writer: Option<FileBlobWriter>,
}

fn handle_ptr(handle: jlong) -> Option<*mut WriterHandle> {
    if handle == 0 {
        None
    } else {
        Some(handle as *mut WriterHandle)
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeSha256File(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    clear_error();
    let result = (|| -> Result<String, String> {
        let path = get_path(&mut env, &path)?;
        transfer::sha256_file(std::path::Path::new(&path))
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(value) => return_string(&mut env, &value),
        Err(error) => {
            java_error(&mut env, "sha256_file", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeCopyHashWrite(
    mut env: JNIEnv,
    _class: JClass,
    src: JString,
    dst: JString,
    sync: jboolean,
) -> jstring {
    clear_error();
    let result = (|| -> Result<String, String> {
        let src = get_path(&mut env, &src)?;
        let dst = get_path(&mut env, &dst)?;
        let digest = transfer::copy_hash_write(
            std::path::Path::new(&src),
            std::path::Path::new(&dst),
            None,
            None,
            sync != JNI_FALSE,
        )
        .map_err(|e| e.to_string())?;
        Ok(format!("{}:{}", digest.sha256, digest.size))
    })();
    match result {
        Ok(value) => return_string(&mut env, &value),
        Err(error) => {
            java_error(&mut env, "copy_hash_write", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeVerifyFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    expected: JString,
) -> jboolean {
    let result = (|| -> Result<bool, String> {
        let path = get_path(&mut env, &path)?;
        let expected = get_path(&mut env, &expected)?;
        transfer::verify_file_sha256(std::path::Path::new(&path), &expected)
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(true) => JNI_TRUE,
        Ok(false) => JNI_FALSE,
        Err(error) => {
            java_error(&mut env, "verify_file", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeBlobBegin(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    max_bytes: jlong,
) -> jlong {
    clear_error();
    let result = (|| -> Result<jlong, String> {
        let path = get_path(&mut env, &path)?;
        let limit = if max_bytes > 0 {
            Some(max_bytes as u64)
        } else {
            None
        };
        let writer = FileBlobWriter::begin(std::path::Path::new(&path), limit)
            .map_err(|e| e.to_string())?;
        let handle = Box::new(WriterHandle {
            path: std::path::PathBuf::from(&path),
            writer: Some(writer),
        });
        Ok(Box::into_raw(handle) as jlong)
    })();
    match result {
        Ok(handle) => handle,
        Err(error) => {
            java_error(&mut env, "blob_begin", error);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeBlobWriteArray(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data: JByteArray,
    offset: jint,
    length: jint,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let bytes = get_bytes(&mut env, &data)?;
        let start = offset as usize;
        let len = length as usize;
        if start.saturating_add(len) > bytes.len() {
            return Err("invalid slice".to_string());
        }
        let ptr = handle_ptr(handle).ok_or_else(|| "invalid handle".to_string())?;
        let holder = unsafe { &mut *ptr };
        let writer = holder.writer.as_mut().ok_or_else(|| "finished".to_string())?;
        writer
            .write_chunk(&bytes[start..start + len])
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "blob_write_array", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeBlobWriteBuffer(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffer: JByteBuffer,
    length: jint,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let ptr = env
            .get_direct_buffer_address(&buffer)
            .map_err(|e| format!("direct buffer: {e}"))?;
        if ptr.is_null() {
            return Err("not a direct buffer".to_string());
        }
        let len = length as usize;
        let cap = env
            .get_direct_buffer_capacity(&buffer)
            .map_err(|e| format!("direct buffer capacity: {e}"))?;
        if len > cap {
            return Err("buffer too small".to_string());
        }
        let slice = unsafe { std::slice::from_raw_parts(ptr, len) };
        let handle_ptr = handle_ptr(handle).ok_or_else(|| "invalid handle".to_string())?;
        let holder = unsafe { &mut *handle_ptr };
        let writer = holder.writer.as_mut().ok_or_else(|| "finished".to_string())?;
        writer.write_chunk(slice).map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "blob_write_buffer", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeBlobFinish(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sync: jboolean,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let ptr = handle_ptr(handle).ok_or_else(|| "invalid handle".to_string())?;
        let holder = unsafe { &mut *ptr };
        let writer = holder
            .writer
            .take()
            .ok_or_else(|| "finished".to_string())?;
        let digest = writer.finish(sync != JNI_FALSE).map_err(|e| e.to_string())?;
        unsafe {
            drop(Box::from_raw(ptr));
        }
        Ok(format!("{}:{}", digest.sha256, digest.size))
    })();
    match result {
        Ok(value) => return_string(&mut env, &value),
        Err(error) => {
            java_error(&mut env, "blob_finish", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeBlobAbort(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(ptr) = handle_ptr(handle) {
        let holder = unsafe { &mut *ptr };
        if let Some(writer) = holder.writer.take() {
            writer.abort();
        }
        let _ = &holder.path;
        unsafe {
            drop(Box::from_raw(ptr));
        }
    }
}

// ---------------------------------------------------------------------------
// Incremental hashing handles (to test granular vs coarse FFI)
// ---------------------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeHashInit(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let hasher = Box::new(transfer::Sha256Hasher::new());
    Box::into_raw(hasher) as jlong
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeHashUpdateArray(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data: JByteArray,
    offset: jint,
    length: jint,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let bytes = get_bytes(&mut env, &data)?;
        let start = offset as usize;
        let len = length as usize;
        if start.saturating_add(len) > bytes.len() {
            return Err("invalid slice".to_string());
        }
        if handle == 0 {
            return Err("invalid handle".to_string());
        }
        let hasher = unsafe { &mut *(handle as *mut transfer::Sha256Hasher) };
        hasher
            .update(&bytes[start..start + len])
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "hash_update", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeHashUpdateBuffer(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffer: JByteBuffer,
    length: jint,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let ptr = env
            .get_direct_buffer_address(&buffer)
            .map_err(|e| format!("direct buffer: {e}"))?;
        if ptr.is_null() {
            return Err("not a direct buffer".to_string());
        }
        let len = length as usize;
        let slice = unsafe { std::slice::from_raw_parts(ptr, len) };
        if handle == 0 {
            return Err("invalid handle".to_string());
        }
        let hasher = unsafe { &mut *(handle as *mut transfer::Sha256Hasher) };
        hasher.update(slice).map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "hash_update_buffer", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeHashFinish(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let result = (|| -> Result<String, String> {
        if handle == 0 {
            return Err("invalid handle".to_string());
        }
        let hasher = unsafe { Box::from_raw(handle as *mut transfer::Sha256Hasher) };
        let mut hasher = *hasher;
        hasher.finish().map_err(|e| e.to_string())
    })();
    match result {
        Ok(value) => return_string(&mut env, &value),
        Err(error) => {
            java_error(&mut env, "hash_finish", error);
            std::ptr::null_mut()
        }
    }
}

// ---------------------------------------------------------------------------
// Block manifests and block I/O
// ---------------------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeBuildManifest(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    block_size: jlong,
) -> jstring {
    clear_error();
    let result = (|| -> Result<String, String> {
        let path = get_path(&mut env, &path)?;
        let manifest = transfer::build_block_manifest(
            std::path::Path::new(&path),
            block_size as u64,
        )
        .map_err(|e| e.to_string())?;
        manifest_to_json(&manifest).map_err(|e| e.to_string())
    })();
    match result {
        Ok(value) => return_string(&mut env, &value),
        Err(error) => {
            java_error(&mut env, "build_manifest", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeVerifyManifest(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    manifest_json: JString,
) -> jboolean {
    let result = (|| -> Result<bool, String> {
        let path = get_path(&mut env, &path)?;
        let json = get_path(&mut env, &manifest_json)?;
        let manifest = manifest_from_json(&json).map_err(|e| e.to_string())?;
        transfer::verify_file_block_manifest(std::path::Path::new(&path), &manifest)
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(true) => JNI_TRUE,
        Ok(false) => JNI_FALSE,
        Err(error) => {
            java_error(&mut env, "verify_manifest", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeReadBlock(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    manifest_json: JString,
    index: jint,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let path = get_path(&mut env, &path)?;
        let json = get_path(&mut env, &manifest_json)?;
        let manifest: BlockManifest = manifest_from_json(&json).map_err(|e| e.to_string())?;
        transfer::read_block(std::path::Path::new(&path), &manifest, index as u32)
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "read_block", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeWriteBlock(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    manifest_json: JString,
    index: jint,
    data: JByteArray,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let path = get_path(&mut env, &path)?;
        let json = get_path(&mut env, &manifest_json)?;
        let manifest: BlockManifest = manifest_from_json(&json).map_err(|e| e.to_string())?;
        let bytes = get_bytes(&mut env, &data)?;
        transfer::write_block(
            std::path::Path::new(&path),
            &manifest,
            index as u32,
            &bytes,
            false,
        )
        .map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "write_block", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeWriteBlockFromFile(
    mut env: JNIEnv,
    _class: JClass,
    payload: JString,
    manifest_json: JString,
    index: jint,
    block_path: JString,
    sync: jboolean,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let payload = get_path(&mut env, &payload)?;
        let json = get_path(&mut env, &manifest_json)?;
        let block_path = get_path(&mut env, &block_path)?;
        let manifest: BlockManifest = manifest_from_json(&json).map_err(|e| e.to_string())?;
        transfer::write_block_from_file(
            std::path::Path::new(&payload),
            &manifest,
            index as u32,
            std::path::Path::new(&block_path),
            sync != JNI_FALSE,
        )
        .map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "write_block_from_file", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeVerifyReconstructed(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    manifest_json: JString,
) -> jboolean {
    let result = (|| -> Result<bool, String> {
        let path = get_path(&mut env, &path)?;
        let json = get_path(&mut env, &manifest_json)?;
        let manifest: BlockManifest = manifest_from_json(&json).map_err(|e| e.to_string())?;
        transfer::verify_reconstructed_file(std::path::Path::new(&path), &manifest)
            .map_err(|e| e.to_string())
    })();
    match result {
        Ok(true) => JNI_TRUE,
        Ok(false) => JNI_FALSE,
        Err(error) => {
            java_error(&mut env, "verify_reconstructed", error);
            JNI_FALSE
        }
    }
}

// ---------------------------------------------------------------------------
// Crypto & compression
// ---------------------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeAesSeal(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    nonce: JByteArray,
    plaintext: JByteArray,
    aad: JByteArray,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let key = get_bytes(&mut env, &key)?;
        let nonce = get_bytes(&mut env, &nonce)?;
        let data = get_bytes(&mut env, &plaintext)?;
        let aad = get_bytes(&mut env, &aad)?;
        security::aes_gcm_seal(&key, &nonce, &data, &aad).map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "aes_seal", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeAesOpen(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    nonce: JByteArray,
    ciphertext: JByteArray,
    aad: JByteArray,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let key = get_bytes(&mut env, &key)?;
        let nonce = get_bytes(&mut env, &nonce)?;
        let data = get_bytes(&mut env, &ciphertext)?;
        let aad = get_bytes(&mut env, &aad)?;
        security::aes_gcm_open(&key, &nonce, &data, &aad).map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "aes_open", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeGzipCompress(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    level: jint,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let bytes = get_bytes(&mut env, &data)?;
        transfer::gzip_compress_bytes(&bytes, level as u32).map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "gzip_compress", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeGzipDecompress(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    max_output: jlong,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let bytes = get_bytes(&mut env, &data)?;
        transfer::gzip_decompress_bytes(&bytes, max_output as u64).map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "gzip_decompress", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeGzipCompressFile(
    mut env: JNIEnv,
    _class: JClass,
    src: JString,
    dst: JString,
    level: jint,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let src = get_path(&mut env, &src)?;
        let dst = get_path(&mut env, &dst)?;
        transfer::gzip_compress_file(
            std::path::Path::new(&src),
            std::path::Path::new(&dst),
            level as u32,
        )
        .map_err(|e| e.to_string())
        .map(|_| ())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "gzip_compress_file", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeGzipDecompressFile(
    mut env: JNIEnv,
    _class: JClass,
    src: JString,
    dst: JString,
    max_output: jlong,
) -> jboolean {
    let result = (|| -> Result<(), String> {
        let src = get_path(&mut env, &src)?;
        let dst = get_path(&mut env, &dst)?;
        transfer::gzip_decompress_file(
            std::path::Path::new(&src),
            std::path::Path::new(&dst),
            max_output as u64,
        )
        .map_err(|e| e.to_string())
        .map(|_| ())
    })();
    match result {
        Ok(()) => JNI_TRUE,
        Err(error) => {
            java_error(&mut env, "gzip_decompress_file", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeEd25519Sign(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
    message: JByteArray,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let seed = get_bytes(&mut env, &seed)?;
        let message = get_bytes(&mut env, &message)?;
        security::ed25519_sign(&seed, &message).map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "ed25519_sign", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeEd25519Verify(
    mut env: JNIEnv,
    _class: JClass,
    public_key: JByteArray,
    message: JByteArray,
    signature: JByteArray,
) -> jboolean {
    let result = (|| -> Result<bool, String> {
        let public_key = get_bytes(&mut env, &public_key)?;
        let message = get_bytes(&mut env, &message)?;
        let signature = get_bytes(&mut env, &signature)?;
        Ok(security::ed25519_verify(&public_key, &message, &signature))
    })();
    match result {
        Ok(true) => JNI_TRUE,
        Ok(false) => JNI_FALSE,
        Err(error) => {
            java_error(&mut env, "ed25519_verify", error);
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeHpkeSealBase(
    mut env: JNIEnv,
    _class: JClass,
    recipient_public: JByteArray,
    info: JByteArray,
    aad: JByteArray,
    plaintext: JByteArray,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let recipient = get_bytes(&mut env, &recipient_public)?;
        let info = get_bytes(&mut env, &info)?;
        let aad = get_bytes(&mut env, &aad)?;
        let plaintext = get_bytes(&mut env, &plaintext)?;
        let (encapsulation, ciphertext) =
            security::hpke_seal_base(&recipient, &info, &aad, &plaintext)
                .map_err(|e| e.to_string())?;
        let mut out = Vec::with_capacity(4 + encapsulation.len() + ciphertext.len());
        out.extend_from_slice(&(encapsulation.len() as u32).to_be_bytes());
        out.extend_from_slice(&encapsulation);
        out.extend_from_slice(&ciphertext);
        Ok(out)
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "hpke_seal", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeArgon2id(
    mut env: JNIEnv,
    _class: JClass,
    passphrase: JByteArray,
    salt: JByteArray,
    secret: JByteArray,
    memory_kb: jint,
    iterations: jint,
    parallelism: jint,
    length: jint,
) -> jbyteArray {
    let result = (|| -> Result<Vec<u8>, String> {
        let passphrase = get_bytes(&mut env, &passphrase)?;
        let salt = get_bytes(&mut env, &salt)?;
        let secret = get_bytes(&mut env, &secret)?;
        security::argon2id_derive(
            &passphrase,
            &salt,
            &secret,
            memory_kb as u32,
            iterations as u32,
            parallelism as u32,
            length as u32,
        )
        .map_err(|e| e.to_string())
    })();
    match result {
        Ok(bytes) => return_bytes(&mut env, &bytes),
        Err(error) => {
            java_error(&mut env, "argon2id", error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeNoop(
    _env: JNIEnv,
    _class: JClass,
    value: jint,
) -> jint {
    value.wrapping_add(1)
}

#[no_mangle]
pub extern "system" fn Java_AtenaBench_nativeLastError(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let message = LAST_ERROR
        .lock()
        .ok()
        .and_then(|guard| guard.clone())
        .unwrap_or_default();
    return_string(&mut env, &message)
}
