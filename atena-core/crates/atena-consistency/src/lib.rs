//! Deterministic convergence rules shared by the SDK, Sync and the Hub.
//!
//! The rule is intentionally tiny: last write wins on the app-provided write
//! clock, and ties are broken by the origin device id. It never consults a
//! local sync clock, so two replicas receiving the same set of writes reach
//! the same winner without coordination.

use std::cmp::Ordering;

/// Compares strings using UTF-16 code units so Kotlin and Rust agree on the
/// tie-break order even for non-BMP characters.
fn compare_utf16(left: &str, right: &str) -> Ordering {
    left.encode_utf16().cmp(right.encode_utf16())
}

/// Returns `true` when the incoming stream version should replace the stored
/// one.
///
/// Higher `updated` wins. On equal clocks the incoming origin must be
/// non-empty and lexicographically greater than the stored origin (UTF-16
/// code-unit order, matching Kotlin `String.compareTo`). Identical versions
/// never win, which keeps repeated pulls idempotent.
pub fn stream_wins(
    incoming_updated: i64,
    incoming_origin: &str,
    stored_updated: i64,
    stored_origin: &str,
) -> bool {
    match incoming_updated.cmp(&stored_updated) {
        Ordering::Greater => true,
        Ordering::Less => false,
        Ordering::Equal => {
            !incoming_origin.is_empty()
                && compare_utf16(incoming_origin, stored_origin) == Ordering::Greater
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn newer_clock_always_wins() {
        assert!(stream_wins(2, "device-a", 1, "device-z"));
        assert!(!stream_wins(1, "device-z", 2, "device-a"));
        assert!(stream_wins(0, "", -1, "device-z"));
    }

    #[test]
    fn ties_break_by_non_empty_origin() {
        assert!(stream_wins(5, "device-b", 5, "device-a"));
        assert!(!stream_wins(5, "device-a", 5, "device-b"));
        assert!(!stream_wins(5, "device-a", 5, "device-a"));
        assert!(!stream_wins(5, "", 5, ""));
        assert!(!stream_wins(5, "", 5, "device-a"));
        assert!(stream_wins(5, "device-a", 5, ""));
    }

    #[test]
    fn rule_is_deterministic_and_ordered() {
        let writes = [
            (10, "device-a"),
            (10, "device-b"),
            (9, "device-z"),
            (11, "device-0"),
        ];
        let winner = writes
            .iter()
            .copied()
            .reduce(|current, candidate| {
                if stream_wins(candidate.0, candidate.1, current.0, current.1) {
                    candidate
                } else {
                    current
                }
            })
            .expect("non-empty writes");
        // Every order over distinct versions must elect the same winner.
        assert_eq!((11, "device-0"), winner);
        let mut reversed = writes;
        reversed.reverse();
        let winner_reversed = reversed
            .iter()
            .copied()
            .reduce(|current, candidate| {
                if stream_wins(candidate.0, candidate.1, current.0, current.1) {
                    candidate
                } else {
                    current
                }
            })
            .expect("non-empty writes");
        assert_eq!(winner, winner_reversed);
    }
}
