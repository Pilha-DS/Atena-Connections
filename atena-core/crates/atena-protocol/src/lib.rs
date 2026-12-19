//! Shared Atena Protocol v1 identifiers and validation rules.
//!
//! The validation mirrors the Kotlin `Identifiers` contract exactly: the same
//! character classes and length limits, so the SDK, Sync and Hub can never
//! disagree about whether a stream identity is valid. Inputs are ASCII by
//! construction; anything outside the allowed character class is rejected.

use thiserror::Error;

/// Protocol version of the universal app-stream contract.
pub const STREAM_PROTOCOL_VERSION: u8 = 1;

/// Minimum length of an `app_id` (the regex itself requires at least `a.b`).
pub const APP_ID_MIN_LENGTH: usize = 3;

/// Maximum length of an `app_id`.
pub const APP_ID_MAX_LENGTH: usize = 128;

/// Maximum length of an `atena_id`.
pub const ATENA_ID_MAX_LENGTH: usize = 128;

/// Maximum length of a `contract`.
pub const CONTRACT_MAX_LENGTH: usize = 160;

/// Maximum length of a blob name.
pub const BLOB_NAME_MAX_LENGTH: usize = 128;

/// Typed validation errors for protocol identities.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Error)]
pub enum ProtocolError {
    #[error("invalid app id")]
    InvalidAppId,

    #[error("invalid atena id")]
    InvalidAtenaId,

    #[error("invalid contract")]
    InvalidContract,

    #[error("invalid blob name")]
    InvalidBlobName,
}

/// Reverse-DNS style application id, e.g. `com.openappslabs.jotter`.
///
/// Equivalent to `^[a-z][a-z0-9]*(\.[a-z0-9][a-z0-9_-]*)+$` with length
/// between 3 and 128.
pub fn app_id(value: &str) -> bool {
    let bytes = value.as_bytes();
    if !(APP_ID_MIN_LENGTH..=APP_ID_MAX_LENGTH).contains(&bytes.len()) {
        return false;
    }
    if !bytes[0].is_ascii_lowercase() {
        return false;
    }
    let mut index = 1;
    while index < bytes.len() && is_lower_alnum(bytes[index]) {
        index += 1;
    }
    let mut groups = 0;
    while index < bytes.len() {
        if bytes[index] != b'.' {
            return false;
        }
        index += 1;
        if index >= bytes.len() || !is_lower_alnum(bytes[index]) {
            return false;
        }
        index += 1;
        while index < bytes.len() && is_app_group_tail(bytes[index]) {
            index += 1;
        }
        groups += 1;
    }
    groups > 0
}

/// Opaque app-chosen stream id, e.g. `atena_adwnd2qoi21n1902e0o2iqdan992e3`.
///
/// Equivalent to `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`.
pub fn atena_id(value: &str) -> bool {
    opaque_name(value, ATENA_ID_MAX_LENGTH)
}

/// Contract identifier `app_id/contract@N`, e.g.
/// `com.openappslabs.jotter/notes@1`.
///
/// Equivalent to `^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+@[0-9]+$` with length at
/// most 160.
pub fn contract(value: &str) -> bool {
    let bytes = value.as_bytes();
    if bytes.len() > CONTRACT_MAX_LENGTH {
        return false;
    }
    let Some(slash) = bytes.iter().position(|&byte| byte == b'/') else {
        return false;
    };
    let namespace = &bytes[..slash];
    let rest = &bytes[slash + 1..];
    if rest.contains(&b'/') {
        return false;
    }
    let Some(at) = rest.iter().position(|&byte| byte == b'@') else {
        return false;
    };
    let name = &rest[..at];
    let version = &rest[at + 1..];
    !namespace.is_empty()
        && namespace.iter().all(|&byte| is_contract_char(byte))
        && !name.is_empty()
        && name.iter().all(|&byte| is_contract_char(byte))
        && !version.is_empty()
        && version.iter().all(|byte| byte.is_ascii_digit())
}

/// Safe file name inside a blob collection (no path separators or traversal).
///
/// Equivalent to `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`.
pub fn blob_name(value: &str) -> bool {
    opaque_name(value, BLOB_NAME_MAX_LENGTH)
}

/// Validates [`app_id`] with a typed error.
pub fn validate_app_id(value: &str) -> Result<(), ProtocolError> {
    if app_id(value) {
        Ok(())
    } else {
        Err(ProtocolError::InvalidAppId)
    }
}

/// Validates [`atena_id`] with a typed error.
pub fn validate_atena_id(value: &str) -> Result<(), ProtocolError> {
    if atena_id(value) {
        Ok(())
    } else {
        Err(ProtocolError::InvalidAtenaId)
    }
}

/// Validates [`contract`] with a typed error.
pub fn validate_contract(value: &str) -> Result<(), ProtocolError> {
    if contract(value) {
        Ok(())
    } else {
        Err(ProtocolError::InvalidContract)
    }
}

/// Validates [`blob_name`] with a typed error.
pub fn validate_blob_name(value: &str) -> Result<(), ProtocolError> {
    if blob_name(value) {
        Ok(())
    } else {
        Err(ProtocolError::InvalidBlobName)
    }
}

fn opaque_name(value: &str, max_length: usize) -> bool {
    let bytes = value.as_bytes();
    let Some((&first, tail)) = bytes.split_first() else {
        return false;
    };
    bytes.len() <= max_length
        && first.is_ascii_alphanumeric()
        && tail.iter().all(|&byte| is_atena_char(byte))
}

fn is_lower_alnum(byte: u8) -> bool {
    byte.is_ascii_lowercase() || byte.is_ascii_digit()
}

fn is_app_group_tail(byte: u8) -> bool {
    is_lower_alnum(byte) || byte == b'_' || byte == b'-'
}

fn is_atena_char(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-')
}

fn is_contract_char(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-')
}

#[cfg(test)]
mod tests {
    use super::*;

    fn evaluate(kind: &str, value: &str) -> bool {
        match kind {
            "appId" => app_id(value),
            "atenaId" => atena_id(value),
            "contract" => contract(value),
            "blobName" => blob_name(value),
            other => panic!("unknown identifier kind: {other}"),
        }
    }

    #[test]
    fn shared_vectors_match_validation_rules() {
        let root: serde_json::Value =
            serde_json::from_str(include_str!("../../../tests/vectors/identifiers-v1.json"))
                .expect("parse identifier vectors");
        assert_eq!(1, root["version"].as_u64().expect("version"));
        let vectors = root["vectors"].as_array().expect("vectors array");
        assert!(!vectors.is_empty());
        for vector in vectors {
            let kind = vector["kind"].as_str().expect("kind");
            let value = vector["value"].as_str().expect("value");
            let expected = vector["valid"].as_bool().expect("valid");
            assert_eq!(
                expected,
                evaluate(kind, value),
                "vector {kind} value {value:?}"
            );
        }
    }

    #[test]
    fn validates_typed_errors_and_limits() {
        assert_eq!(Ok(()), validate_app_id("com.openappslabs.jotter"));
        assert_eq!(
            Err(ProtocolError::InvalidAppId),
            validate_app_id("Com.OpenAppsLabs.Jotter")
        );
        assert_eq!(Ok(()), validate_atena_id("atena_1"));
        assert_eq!(
            Err(ProtocolError::InvalidAtenaId),
            validate_atena_id("../atena_1")
        );
        assert_eq!(Ok(()), validate_contract("com.openappslabs.jotter/notes@1"));
        assert_eq!(
            Err(ProtocolError::InvalidContract),
            validate_contract("com.openappslabs.jotter/notes@v1")
        );
        assert_eq!(Ok(()), validate_blob_name("2026_ferias.jpg"));
        assert_eq!(
            Err(ProtocolError::InvalidBlobName),
            validate_blob_name("2026/ferias.jpg")
        );
        assert!(!atena_id(&"a".repeat(ATENA_ID_MAX_LENGTH + 1)));
        assert!(atena_id(&"a".repeat(ATENA_ID_MAX_LENGTH)));
        assert!(!contract(&format!(
            "{}/{}@1",
            "a".repeat(80),
            "b".repeat(80)
        )));
    }
}
