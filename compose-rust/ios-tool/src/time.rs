//! Wall clock time as UTC text, without a date crate.

use std::time::{SystemTime, UNIX_EPOCH};

/// Days since 1970-01-01 to a civil date (Howard Hinnant's algorithm).
fn civil(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = (if mp < 10 { mp + 3 } else { mp - 9 }) as u32;
    let year = yoe + era * 400 + i64::from(month <= 2);
    (year, month, day)
}

fn parts(seconds: u64) -> (i64, u32, u32, u64, u64, u64) {
    let days = (seconds / 86_400) as i64;
    let rest = seconds % 86_400;
    let (y, m, d) = civil(days);
    (y, m, d, rest / 3_600, rest % 3_600 / 60, rest % 60)
}

/// `20261204-153000`, for a directory name.
pub fn compact(seconds: u64) -> String {
    let (y, m, d, h, min, s) = parts(seconds);
    format!("{y:04}{m:02}{d:02}-{h:02}{min:02}{s:02}")
}

/// `2026-12-04T15:30:00Z`.
pub fn iso(seconds: u64) -> String {
    let (y, m, d, h, min, s) = parts(seconds);
    format!("{y:04}-{m:02}-{d:02}T{h:02}:{min:02}:{s:02}Z")
}

pub fn now_seconds() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fr95_times_are_utc() {
        assert_eq!(iso(0), "1970-01-01T00:00:00Z");
        assert_eq!(iso(1_796_398_200), "2026-12-04T15:30:00Z");
        assert_eq!(compact(1_796_398_200), "20261204-153000");
        assert_eq!(iso(951_782_400), "2000-02-29T00:00:00Z");
    }
}
