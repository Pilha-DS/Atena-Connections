//! Security primitives shared by the Kotlin layers.
//!
//! Formats, labels and algorithms match the existing Kotlin implementation:
//! Ed25519, X25519, RFC 9180 HPKE, HKDF-SHA256, AES-256-GCM, keyed Argon2id,
//! canonical JSON and envelope validation. The server never holds content keys.

use std::cmp::Ordering;

use aes_gcm::aead::{Aead as AeadTrait, Payload};
use aes_gcm::{Aes256Gcm, KeyInit};
use argon2::{Algorithm, Argon2, Params, Version};
use base64::engine::general_purpose::STANDARD_PAD_INDIFFERENT;
use base64::Engine;
use ed25519_dalek::{Signature, Signer, SigningKey, VerifyingKey};
use hkdf::Hkdf;
use hpke::aead::AesGcm256;
use hpke::kdf::HkdfSha256;
use hpke::kem::X25519HkdfSha256;
use hpke::{Deserializable, Kem as KemTrait, OpModeR, OpModeS, Serializable};
use serde_json::Value;
use sha2::Sha256;
use thiserror::Error;
use x25519_dalek::{PublicKey as X25519PublicKey, StaticSecret};

pub const ENVELOPE_FORMAT: &str = "atena-envelope-v2";
pub const ENVELOPE_VERSION: i32 = 2;
pub const SUITE: &str = "X25519-HKDF-SHA256-AES256GCM";

const REQUIRED_ENVELOPE_FIELDS: [&str; 10] = [
    "format",
    "version",
    "suite",
    "contextId",
    "keyId",
    "generation",
    "nonce",
    "header",
    "ciphertext",
    "signature",
];

/// Typed errors for security operations.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum SecurityError {
    #[error("invalid key material")]
    InvalidKey,

    #[error("invalid nonce")]
    InvalidNonce,

    #[error("invalid parameter")]
    InvalidParameter,

    #[error("cryptographic operation failed")]
    Crypto,

    #[error("invalid sealed payload")]
    InvalidPayload,
}

fn fill_random(out: &mut [u8]) -> Result<(), SecurityError> {
    getrandom::fill(out).map_err(|_| SecurityError::Crypto)
}

// ---------------------------------------------------------------------------
// Ed25519
// ---------------------------------------------------------------------------

/// Derives the 32-byte Ed25519 public key from a 32-byte seed.
pub fn ed25519_public_key(seed: &[u8]) -> Result<Vec<u8>, SecurityError> {
    let seed: [u8; 32] = seed.try_into().map_err(|_| SecurityError::InvalidKey)?;
    let signing = SigningKey::from_bytes(&seed);
    Ok(signing.verifying_key().to_bytes().to_vec())
}

/// Generates a 32-byte Ed25519 seed.
pub fn ed25519_generate() -> Result<Vec<u8>, SecurityError> {
    let mut seed = [0u8; 32];
    fill_random(&mut seed)?;
    Ok(seed.to_vec())
}

/// Signs `message` with the Ed25519 seed and returns the 64-byte signature.
pub fn ed25519_sign(seed: &[u8], message: &[u8]) -> Result<Vec<u8>, SecurityError> {
    let seed: [u8; 32] = seed.try_into().map_err(|_| SecurityError::InvalidKey)?;
    let signing = SigningKey::from_bytes(&seed);
    let signature: Signature = signing.sign(message);
    Ok(signature.to_bytes().to_vec())
}

/// Verifies an Ed25519 signature. Malformed inputs verify as `false`.
pub fn ed25519_verify(public_key: &[u8], message: &[u8], signature: &[u8]) -> bool {
    let Ok(public_key) = <[u8; 32]>::try_from(public_key) else {
        return false;
    };
    let Ok(verifying) = VerifyingKey::from_bytes(&public_key) else {
        return false;
    };
    let Ok(signature) = <[u8; 64]>::try_from(signature) else {
        return false;
    };
    let signature = Signature::from_bytes(&signature);
    verifying.verify_strict(message, &signature).is_ok()
}

// ---------------------------------------------------------------------------
// X25519 and HPKE (RFC 9180)
// ---------------------------------------------------------------------------

/// Derives the 32-byte X25519 public key from a 32-byte private key.
pub fn x25519_public_key(private_key: &[u8]) -> Result<Vec<u8>, SecurityError> {
    let raw: [u8; 32] = private_key
        .try_into()
        .map_err(|_| SecurityError::InvalidKey)?;
    let secret = StaticSecret::from(raw);
    let public = X25519PublicKey::from(&secret);
    Ok(public.as_bytes().to_vec())
}

/// Generates a 32-byte X25519 private key.
pub fn x25519_generate() -> Result<Vec<u8>, SecurityError> {
    let mut private = [0u8; 32];
    fill_random(&mut private)?;
    Ok(private.to_vec())
}

type Kem = X25519HkdfSha256;
type Kdf = HkdfSha256;
type Aead = AesGcm256;

fn hpke_private_key(bytes: &[u8]) -> Result<<Kem as KemTrait>::PrivateKey, SecurityError> {
    if bytes.len() != 32 {
        return Err(SecurityError::InvalidKey);
    }
    <<Kem as KemTrait>::PrivateKey as Deserializable>::from_bytes(bytes)
        .map_err(|_| SecurityError::InvalidKey)
}

fn hpke_public_key(bytes: &[u8]) -> Result<<Kem as KemTrait>::PublicKey, SecurityError> {
    if bytes.len() != 32 {
        return Err(SecurityError::InvalidKey);
    }
    <<Kem as KemTrait>::PublicKey as Deserializable>::from_bytes(bytes)
        .map_err(|_| SecurityError::InvalidKey)
}

fn hpke_encapped_key(bytes: &[u8]) -> Result<<Kem as KemTrait>::EncappedKey, SecurityError> {
    if bytes.len() != 32 {
        return Err(SecurityError::InvalidKey);
    }
    <<Kem as KemTrait>::EncappedKey as Deserializable>::from_bytes(bytes)
        .map_err(|_| SecurityError::InvalidPayload)
}

fn serialize_encapped(key: &<Kem as KemTrait>::EncappedKey) -> Vec<u8> {
    key.to_bytes().as_slice().to_vec()
}

/// HPKE base-mode seal. Returns `(encapsulation, ciphertext)`.
pub fn hpke_seal_base(
    recipient_public: &[u8],
    info: &[u8],
    aad: &[u8],
    plaintext: &[u8],
) -> Result<(Vec<u8>, Vec<u8>), SecurityError> {
    let recipient = hpke_public_key(recipient_public)?;
    let (encapsulation, mut context) =
        hpke::setup_sender::<Aead, Kdf, Kem>(&OpModeS::Base, &recipient, info)
            .map_err(|_| SecurityError::Crypto)?;
    let ciphertext = context
        .seal(plaintext, aad)
        .map_err(|_| SecurityError::Crypto)?;
    Ok((serialize_encapped(&encapsulation), ciphertext))
}

/// HPKE base-mode open.
pub fn hpke_open_base(
    recipient_private: &[u8],
    encapsulation: &[u8],
    info: &[u8],
    aad: &[u8],
    ciphertext: &[u8],
) -> Result<Vec<u8>, SecurityError> {
    let recipient = hpke_private_key(recipient_private)?;
    let enc = hpke_encapped_key(encapsulation)?;
    let mut context =
        hpke::setup_receiver::<Aead, Kdf, Kem>(&OpModeR::Base, &recipient, &enc, info)
            .map_err(|_| SecurityError::Crypto)?;
    context
        .open(ciphertext, aad)
        .map_err(|_| SecurityError::InvalidPayload)
}

/// HPKE authenticated-mode seal; authenticates the sender's static X25519 key.
pub fn hpke_seal_auth(
    sender_private: &[u8],
    recipient_public: &[u8],
    info: &[u8],
    aad: &[u8],
    plaintext: &[u8],
) -> Result<(Vec<u8>, Vec<u8>), SecurityError> {
    let sender_private = hpke_private_key(sender_private)?;
    let sender_public = Kem::sk_to_pk(&sender_private);
    let recipient = hpke_public_key(recipient_public)?;
    let (encapsulation, mut context) = hpke::setup_sender::<Aead, Kdf, Kem>(
        &OpModeS::Auth((sender_private, sender_public)),
        &recipient,
        info,
    )
    .map_err(|_| SecurityError::Crypto)?;
    let ciphertext = context
        .seal(plaintext, aad)
        .map_err(|_| SecurityError::Crypto)?;
    Ok((serialize_encapped(&encapsulation), ciphertext))
}

/// HPKE authenticated-mode open.
pub fn hpke_open_auth(
    recipient_private: &[u8],
    sender_public: &[u8],
    encapsulation: &[u8],
    info: &[u8],
    aad: &[u8],
    ciphertext: &[u8],
) -> Result<Vec<u8>, SecurityError> {
    let recipient = hpke_private_key(recipient_private)?;
    let sender = hpke_public_key(sender_public)?;
    let enc = hpke_encapped_key(encapsulation)?;
    let mut context =
        hpke::setup_receiver::<Aead, Kdf, Kem>(&OpModeR::Auth(sender), &recipient, &enc, info)
            .map_err(|_| SecurityError::Crypto)?;
    context
        .open(ciphertext, aad)
        .map_err(|_| SecurityError::InvalidPayload)
}

/// Exports key material from an authenticated HPKE receiver context.
pub fn hpke_open_auth_export(
    recipient_private: &[u8],
    sender_public: &[u8],
    encapsulation: &[u8],
    info: &[u8],
    exporter_context: &[u8],
    length: u32,
) -> Result<Vec<u8>, SecurityError> {
    if length == 0 || length >= 65_536 {
        return Err(SecurityError::InvalidParameter);
    }
    let recipient = hpke_private_key(recipient_private)?;
    let sender = hpke_public_key(sender_public)?;
    let enc = hpke_encapped_key(encapsulation)?;
    let context =
        hpke::setup_receiver::<Aead, Kdf, Kem>(&OpModeR::Auth(sender), &recipient, &enc, info)
            .map_err(|_| SecurityError::Crypto)?;
    let mut out = vec![0u8; length as usize];
    context
        .export(exporter_context, &mut out)
        .map_err(|_| SecurityError::Crypto)?;
    Ok(out)
}

/// Seals nothing and exports key material from an authenticated HPKE sender context.
/// Returns `(encapsulation, exported)`.
pub fn hpke_seal_auth_export(
    sender_private: &[u8],
    recipient_public: &[u8],
    info: &[u8],
    exporter_context: &[u8],
    length: u32,
) -> Result<(Vec<u8>, Vec<u8>), SecurityError> {
    if length == 0 || length >= 65_536 {
        return Err(SecurityError::InvalidParameter);
    }
    let sender_private = hpke_private_key(sender_private)?;
    let sender_public = Kem::sk_to_pk(&sender_private);
    let recipient = hpke_public_key(recipient_public)?;
    let (encapsulation, context) = hpke::setup_sender::<Aead, Kdf, Kem>(
        &OpModeS::Auth((sender_private, sender_public)),
        &recipient,
        info,
    )
    .map_err(|_| SecurityError::Crypto)?;
    let mut out = vec![0u8; length as usize];
    context
        .export(exporter_context, &mut out)
        .map_err(|_| SecurityError::Crypto)?;
    Ok((serialize_encapped(&encapsulation), out))
}

// ---------------------------------------------------------------------------
// HKDF-SHA256, AES-256-GCM, Argon2id
// ---------------------------------------------------------------------------

/// HKDF-SHA256 extract-and-expand, matching RFC 5869.
pub fn hkdf_sha256(
    ikm: &[u8],
    salt: &[u8],
    info: &[u8],
    length: u32,
) -> Result<Vec<u8>, SecurityError> {
    if length > 255 * 32 {
        return Err(SecurityError::InvalidParameter);
    }
    let hkdf = Hkdf::<Sha256>::new(Some(salt), ikm);
    let mut out = vec![0u8; length as usize];
    hkdf.expand(info, &mut out)
        .map_err(|_| SecurityError::InvalidParameter)?;
    Ok(out)
}

/// AES-256-GCM seal; output is ciphertext followed by the 16-byte tag.
pub fn aes_gcm_seal(
    key: &[u8],
    nonce: &[u8],
    plaintext: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>, SecurityError> {
    if key.len() != 32 {
        return Err(SecurityError::InvalidKey);
    }
    let nonce_array: [u8; 12] = nonce.try_into().map_err(|_| SecurityError::InvalidNonce)?;
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| SecurityError::InvalidKey)?;
    let nonce = aes_gcm::Nonce::from(nonce_array);
    cipher
        .encrypt(
            &nonce,
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|_| SecurityError::Crypto)
}

/// AES-256-GCM open; verifies the authentication tag before returning plaintext.
pub fn aes_gcm_open(
    key: &[u8],
    nonce: &[u8],
    ciphertext: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>, SecurityError> {
    if key.len() != 32 {
        return Err(SecurityError::InvalidKey);
    }
    let nonce_array: [u8; 12] = nonce.try_into().map_err(|_| SecurityError::InvalidNonce)?;
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| SecurityError::InvalidKey)?;
    let nonce = aes_gcm::Nonce::from(nonce_array);
    cipher
        .decrypt(
            &nonce,
            Payload {
                msg: ciphertext,
                aad,
            },
        )
        .map_err(|_| SecurityError::InvalidPayload)
}

/// Argon2id with optional secret key material (`secret` is the recovery secret).
pub fn argon2id_derive(
    passphrase: &[u8],
    salt: &[u8],
    secret: &[u8],
    memory_kb: u32,
    iterations: u32,
    parallelism: u32,
    length: u32,
) -> Result<Vec<u8>, SecurityError> {
    if !(8..=64).contains(&salt.len()) {
        return Err(SecurityError::InvalidParameter);
    }
    if memory_kb < 8 || iterations < 1 || !(1..=16).contains(&parallelism) {
        return Err(SecurityError::InvalidParameter);
    }
    if length == 0 || length > 1024 * 1024 {
        return Err(SecurityError::InvalidParameter);
    }
    let params = Params::new(memory_kb, iterations, parallelism, None)
        .map_err(|_| SecurityError::InvalidParameter)?;
    let argon2 = Argon2::new_with_secret(secret, Algorithm::Argon2id, Version::V0x13, params)
        .map_err(|_| SecurityError::InvalidParameter)?;
    let mut out = vec![0u8; length as usize];
    argon2
        .hash_password_into(passphrase, salt, &mut out)
        .map_err(|_| SecurityError::Crypto)?;
    Ok(out)
}

// ---------------------------------------------------------------------------
// Canonical JSON
// ---------------------------------------------------------------------------

fn compare_utf16(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

fn write_canonical(value: &Value, out: &mut String) {
    match value {
        Value::Null => out.push_str("null"),
        Value::Bool(true) => out.push_str("true"),
        Value::Bool(false) => out.push_str("false"),
        Value::Number(number) => out.push_str(&number.to_string()),
        Value::String(text) => {
            let encoded = serde_json::to_string(text).expect("serializing a string cannot fail");
            out.push_str(&encoded);
        }
        Value::Array(items) => {
            out.push('[');
            for (index, item) in items.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                write_canonical(item, out);
            }
            out.push(']');
        }
        Value::Object(map) => {
            let mut entries: Vec<(&String, &Value)> = map.iter().collect();
            entries.sort_by(|left, right| compare_utf16(left.0, right.0));
            out.push('{');
            for (index, (key, item)) in entries.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                let encoded_key =
                    serde_json::to_string(key).expect("serializing a string cannot fail");
                out.push_str(&encoded_key);
                out.push(':');
                write_canonical(item, out);
            }
            out.push('}');
        }
    }
}

/// Canonical JSON: object keys sorted (UTF-16 lexicographic), arrays kept in
/// order, no insignificant whitespace.
pub fn canonical_json(input: &str) -> Result<String, SecurityError> {
    let value: Value = serde_json::from_str(input).map_err(|_| SecurityError::InvalidParameter)?;
    let mut out = String::with_capacity(input.len());
    write_canonical(&value, &mut out);
    Ok(out)
}

// ---------------------------------------------------------------------------
// Envelope validation
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Profile {
    Legacy,
    Migrating,
    Secure,
}

fn parse_profile(name: &str) -> Option<Profile> {
    match name {
        "LEGACY" => Some(Profile::Legacy),
        "MIGRATING" => Some(Profile::Migrating),
        "SECURE" => Some(Profile::Secure),
        _ => None,
    }
}

fn decode_base64(value: &str) -> Option<Vec<u8>> {
    STANDARD_PAD_INDIFFERENT.decode(value).ok()
}

/// Returns true when `data` is a structurally valid `atena-envelope-v2`.
pub fn envelope_is_v2(data_json: Option<&str>) -> bool {
    let Some(data_json) = data_json else {
        return false;
    };
    let Ok(Value::Object(object)) = serde_json::from_str::<Value>(data_json) else {
        return false;
    };
    for field in REQUIRED_ENVELOPE_FIELDS {
        if !object.contains_key(field) {
            return false;
        }
    }
    let string_field = |key: &str| -> Option<&str> { object.get(key).and_then(Value::as_str) };
    let number_field = |key: &str| -> Option<i64> {
        let value = object.get(key)?;
        match value {
            Value::Number(number) => number.as_i64(),
            Value::String(text) => text.parse::<i64>().ok(),
            _ => None,
        }
    };
    if string_field("format") != Some(ENVELOPE_FORMAT) {
        return false;
    }
    if number_field("version").unwrap_or(0) < i64::from(ENVELOPE_VERSION) {
        return false;
    }
    if string_field("suite") != Some(SUITE) {
        return false;
    }
    if string_field("contextId").is_none_or(|value| value.trim().is_empty())
        || string_field("keyId").is_none_or(|value| value.trim().is_empty())
    {
        return false;
    }
    if number_field("generation").unwrap_or(0) < 1 {
        return false;
    }
    let Some(nonce) = string_field("nonce") else {
        return false;
    };
    let Some(ciphertext) = string_field("ciphertext") else {
        return false;
    };
    let Some(signature) = string_field("signature") else {
        return false;
    };
    let Some(Value::Object(header)) = object.get("header") else {
        return false;
    };
    if header.is_empty() {
        return false;
    }
    let Some(nonce_bytes) = decode_base64(nonce) else {
        return false;
    };
    let Some(ciphertext_bytes) = decode_base64(ciphertext) else {
        return false;
    };
    let Some(signature_bytes) = decode_base64(signature) else {
        return false;
    };
    nonce_bytes.len() == 12 && !ciphertext_bytes.is_empty() && signature_bytes.len() == 64
}

/// Validates an incoming stream write against the existing security state.
///
/// Profiles must be normalized (`LEGACY`, `MIGRATING` or `SECURE`). Returns
/// either the protocol problem message or `None` when the write is accepted.
pub fn validate_incoming_envelope(
    existing_profile: &str,
    _existing_version: i32,
    incoming_profile: &str,
    incoming_version: i32,
    data_json: Option<&str>,
) -> Result<Option<String>, SecurityError> {
    let incoming = parse_profile(incoming_profile).ok_or(SecurityError::InvalidParameter)?;
    let existing = parse_profile(existing_profile).ok_or(SecurityError::InvalidParameter)?;
    if existing == Profile::Secure {
        if incoming != Profile::Secure {
            return Ok(Some("security downgrade rejected".to_string()));
        }
        if incoming_version < ENVELOPE_VERSION {
            return Ok(Some("security downgrade rejected".to_string()));
        }
        if !envelope_is_v2(data_json) {
            return Ok(Some("security downgrade rejected".to_string()));
        }
    } else if incoming == Profile::Secure
        && (incoming_version < ENVELOPE_VERSION || !envelope_is_v2(data_json))
    {
        return Ok(Some("invalid secure envelope".to_string()));
    }
    if incoming == Profile::Legacy && existing == Profile::Migrating && incoming_version > 0 {
        return Ok(Some("security downgrade rejected".to_string()));
    }
    Ok(None)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value as JsonValue;

    fn decode_hex(value: &str) -> Vec<u8> {
        assert_eq!(0, value.len() % 2);
        (0..value.len())
            .step_by(2)
            .map(|index| u8::from_str_radix(&value[index..index + 2], 16).expect("hex"))
            .collect()
    }

    fn encode_hex(bytes: &[u8]) -> String {
        bytes.iter().map(|byte| format!("{byte:02x}")).collect()
    }

    fn vectors() -> JsonValue {
        serde_json::from_str(include_str!("../../../tests/vectors/security-v1.json"))
            .expect("security vectors")
    }

    #[test]
    fn ed25519_matches_rfc_8032_vector_1() {
        let seed = decode_hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        let expected_public = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";
        let expected_signature = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b";
        assert_eq!(
            encode_hex(&ed25519_public_key(&seed).expect("public")),
            expected_public
        );
        let signature = ed25519_sign(&seed, b"").expect("sign");
        assert_eq!(encode_hex(&signature), expected_signature);
        assert!(ed25519_verify(
            &decode_hex(expected_public),
            b"",
            &signature
        ));
        assert!(!ed25519_verify(
            &decode_hex(expected_public),
            b"tampered",
            &signature
        ));
        assert!(!ed25519_verify(b"short", b"", &signature));
    }

    #[test]
    fn shared_vectors_match() {
        let vectors = vectors();

        let private = decode_hex(vectors["x25519Private"].as_str().expect("x25519 private"));
        assert_eq!(
            encode_hex(&x25519_public_key(&private).expect("x25519 public")),
            vectors["x25519Public"].as_str().expect("x25519 public")
        );

        let key = decode_hex(vectors["aesKey"].as_str().expect("aes key"));
        let nonce = decode_hex(vectors["aesNonce"].as_str().expect("aes nonce"));
        let plaintext = decode_hex(vectors["aesPlaintext"].as_str().expect("aes plaintext"));
        let aad = decode_hex(vectors["aesAad"].as_str().expect("aes aad"));
        let ciphertext = aes_gcm_seal(&key, &nonce, &plaintext, &aad).expect("aes seal");
        assert_eq!(
            encode_hex(&ciphertext),
            vectors["aesCiphertext"].as_str().expect("aes ciphertext")
        );
        assert_eq!(
            plaintext,
            aes_gcm_open(&key, &nonce, &ciphertext, &aad).expect("aes open")
        );

        let passphrase = vectors["argon2Passphrase"]
            .as_str()
            .expect("argon passphrase");
        let salt = decode_hex(vectors["argon2Salt"].as_str().expect("argon salt"));
        let secret = decode_hex(vectors["argon2Secret"].as_str().expect("argon secret"));
        let output = argon2id_derive(
            passphrase.as_bytes(),
            &salt,
            &secret,
            vectors["argon2MemoryKb"].as_u64().expect("memory") as u32,
            vectors["argon2Iterations"].as_u64().expect("iterations") as u32,
            vectors["argon2Parallelism"].as_u64().expect("parallelism") as u32,
            vectors["argon2Length"].as_u64().expect("length") as u32,
        )
        .expect("argon2");
        assert_eq!(
            encode_hex(&output),
            vectors["argon2Output"].as_str().expect("argon output")
        );

        for case in vectors["canonical"].as_array().expect("canonical cases") {
            let input = case["input"].as_str().expect("input");
            let expected = case["output"].as_str().expect("output");
            assert_eq!(canonical_json(input).expect("canonical"), expected);
        }
    }

    #[test]
    fn hkdf_matches_rfc_5869_case_1() {
        let ikm = [0x0b; 22];
        let salt = decode_hex("000102030405060708090a0b0c");
        let info = decode_hex("f0f1f2f3f4f5f6f7f8f9");
        let expected =
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865";
        assert_eq!(
            encode_hex(&hkdf_sha256(&ikm, &salt, &info, 42).expect("hkdf")),
            expected
        );
    }

    #[test]
    fn aes_gcm_rejects_tampering_and_bad_parameters() {
        let key = [7u8; 32];
        let nonce = [9u8; 12];
        let ciphertext = aes_gcm_seal(&key, &nonce, b"payload", b"aad").expect("seal");
        assert_eq!(
            b"payload".to_vec(),
            aes_gcm_open(&key, &nonce, &ciphertext, b"aad").expect("open")
        );
        let mut tampered = ciphertext.clone();
        tampered[0] ^= 1;
        assert!(matches!(
            aes_gcm_open(&key, &nonce, &tampered, b"aad"),
            Err(SecurityError::InvalidPayload)
        ));
        assert!(matches!(
            aes_gcm_open(&key, &nonce, &ciphertext, b"other"),
            Err(SecurityError::InvalidPayload)
        ));
        assert!(matches!(
            aes_gcm_seal(&[0u8; 31], &nonce, b"x", b""),
            Err(SecurityError::InvalidKey)
        ));
        assert!(matches!(
            aes_gcm_seal(&key, &[0u8; 11], b"x", b""),
            Err(SecurityError::InvalidNonce)
        ));
    }

    #[test]
    fn hpke_base_and_auth_roundtrip_and_reject_wrong_sender() {
        let recipient_private = x25519_generate().expect("recipient private");
        let recipient_public = x25519_public_key(&recipient_private).expect("recipient public");
        let sender_private = x25519_generate().expect("sender private");
        let sender_public = x25519_public_key(&sender_private).expect("sender public");
        let info = b"context-info";
        let aad = b"context-aad";
        let plaintext = "segredo de conteudo".as_bytes();

        let (encapsulation, ciphertext) =
            hpke_seal_base(&recipient_public, info, aad, plaintext).expect("seal base");
        assert_eq!(
            plaintext.to_vec(),
            hpke_open_base(&recipient_private, &encapsulation, info, aad, &ciphertext)
                .expect("open base")
        );
        assert!(matches!(
            hpke_open_base(
                &recipient_private,
                &encapsulation,
                info,
                b"other-aad",
                &ciphertext
            ),
            Err(SecurityError::InvalidPayload)
        ));

        let (encapsulation, ciphertext) =
            hpke_seal_auth(&sender_private, &recipient_public, info, aad, plaintext)
                .expect("seal auth");
        assert_eq!(
            plaintext.to_vec(),
            hpke_open_auth(
                &recipient_private,
                &sender_public,
                &encapsulation,
                info,
                aad,
                &ciphertext
            )
            .expect("open auth")
        );
        let wrong_sender_private = x25519_generate().expect("wrong private");
        let wrong_sender_public = x25519_public_key(&wrong_sender_private).expect("wrong public");
        assert!(hpke_open_auth(
            &recipient_private,
            &wrong_sender_public,
            &encapsulation,
            info,
            aad,
            &ciphertext
        )
        .is_err());

        let (sender_enc, sender_export) =
            hpke_seal_auth_export(&sender_private, &recipient_public, info, b"channel-key", 32)
                .expect("export sender");
        let receiver_export = hpke_open_auth_export(
            &recipient_private,
            &sender_public,
            &sender_enc,
            info,
            b"channel-key",
            32,
        )
        .expect("export receiver");
        assert_eq!(sender_export, receiver_export);
        assert_eq!(32, receiver_export.len());
        assert!(matches!(
            hpke_open_auth_export(
                &recipient_private,
                &sender_public,
                &sender_enc,
                info,
                b"channel-key",
                0
            ),
            Err(SecurityError::InvalidParameter)
        ));
    }

    #[test]
    fn generated_keys_are_usable() {
        let seed = ed25519_generate().expect("ed25519 generate");
        let public = ed25519_public_key(&seed).expect("ed25519 public");
        let signature = ed25519_sign(&seed, b"message").expect("ed25519 sign");
        assert!(ed25519_verify(&public, b"message", &signature));
        let private = x25519_generate().expect("x25519 generate");
        assert_eq!(
            32,
            x25519_public_key(&private).expect("x25519 public").len()
        );
    }

    #[test]
    fn envelope_validation_matches_downgrade_rules() {
        let envelope = serde_json::json!({
            "format": ENVELOPE_FORMAT,
            "version": 2,
            "suite": SUITE,
            "contextId": "ctx",
            "keyId": "key",
            "generation": 1,
            "nonce": base64::engine::general_purpose::STANDARD.encode([1u8; 12]),
            "header": {"appId": "com.test.app"},
            "ciphertext": base64::engine::general_purpose::STANDARD.encode(b"cipher"),
            "signature": base64::engine::general_purpose::STANDARD.encode([2u8; 64]),
        });
        let json = envelope.to_string();
        assert!(envelope_is_v2(Some(&json)));
        assert!(!envelope_is_v2(None));
        assert!(!envelope_is_v2(Some("{}")));

        assert_eq!(
            Ok(None),
            validate_incoming_envelope("LEGACY", 0, "SECURE", 2, Some(&json))
        );
        assert_eq!(
            Ok(Some("security downgrade rejected".to_string())),
            validate_incoming_envelope("SECURE", 2, "LEGACY", 2, Some(&json))
        );
        assert_eq!(
            Ok(Some("invalid secure envelope".to_string())),
            validate_incoming_envelope("LEGACY", 0, "SECURE", 2, Some("{}"))
        );
        assert_eq!(
            Ok(Some("invalid secure envelope".to_string())),
            validate_incoming_envelope("LEGACY", 0, "SECURE", 1, Some(&json))
        );
        assert_eq!(
            Ok(Some("security downgrade rejected".to_string())),
            validate_incoming_envelope("MIGRATING", 1, "LEGACY", 1, None)
        );
        assert_eq!(
            Ok(None),
            validate_incoming_envelope("MIGRATING", 1, "LEGACY", 0, None)
        );
        assert!(matches!(
            validate_incoming_envelope("UNKNOWN", 0, "LEGACY", 0, None),
            Err(SecurityError::InvalidParameter)
        ));
    }
}
