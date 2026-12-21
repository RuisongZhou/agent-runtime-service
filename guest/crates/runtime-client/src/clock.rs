//! Host time. Deadlines are absolute timestamps on the host clock, which a guest clock may not match.

use std::time::{Duration, Instant};

/// Follows the host clock from the moment the Runtime reported it.
#[derive(Debug, Clone, Copy)]
pub struct HostClock {
    host_millis: u64,
    at: Instant,
}

impl HostClock {
    pub fn starting_at(rfc3339: &str) -> Option<Self> {
        Some(Self {
            host_millis: parse_millis(rfc3339)?,
            at: Instant::now(),
        })
    }

    /// Timestamp `after` from now, in RFC 3339.
    pub fn deadline(&self, after: Duration) -> String {
        format_millis(self.host_millis + (self.at.elapsed() + after).as_millis() as u64)
    }
}

/// The timestamp `elapsed` after `rfc3339`.
pub fn advance(rfc3339: &str, elapsed: Duration) -> Option<String> {
    Some(format_millis(parse_millis(rfc3339)? + elapsed.as_millis() as u64))
}

/// Parses the UTC form the Runtime sends, for example `2026-12-22T02:00:05.120Z`.
fn parse_millis(text: &str) -> Option<u64> {
    let text = text.strip_suffix('Z')?;
    let (date, time) = text.split_once('T')?;
    let mut date = date.splitn(3, '-').map(str::parse::<i64>);
    let (year, month, day) = (date.next()?.ok()?, date.next()?.ok()?, date.next()?.ok()?);
    let (time, fraction) = time.split_once('.').unwrap_or((time, ""));
    let mut time = time.splitn(3, ':').map(str::parse::<u64>);
    let (hour, minute) = (time.next()?.ok()?, time.next()?.ok()?);
    // java.time omits zero seconds.
    let second = time.next().unwrap_or(Ok(0)).ok()?;
    if !fraction.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let millis: u64 = format!("{fraction:0<3}")[..3].parse().ok()?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) || hour > 23 || minute > 59 || second > 60 {
        return None;
    }
    let days = u64::try_from(days_from_civil(year, month, day)).ok()?;
    Some(((days * 24 + hour) * 60 + minute) * 60_000 + second * 1_000 + millis)
}

fn format_millis(millis: u64) -> String {
    let (year, month, day) = civil_from_days((millis / 86_400_000) as i64);
    let rest = millis % 86_400_000;
    format!(
        "{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}.{:03}Z",
        rest / 3_600_000,
        rest / 60_000 % 60,
        rest / 1_000 % 60,
        rest % 1_000
    )
}

/// Days since 1970-01-01 in the proleptic Gregorian calendar, with years starting in March.
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = year.div_euclid(400);
    let year_of_era = year.rem_euclid(400);
    let day_of_year = (153 * ((month + 9) % 12) + 2) / 5 + day - 1;
    era * 146_097 + year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year - 719_468
}

fn civil_from_days(days: i64) -> (i64, i64, i64) {
    let days = days + 719_468;
    let era = days.div_euclid(146_097);
    let day_of_era = days.rem_euclid(146_097);
    let year_of_era = (day_of_era - day_of_era / 1_460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let month_index = (5 * day_of_year + 2) / 153;
    let month = if month_index < 10 { month_index + 3 } else { month_index - 9 };
    let year = year_of_era + era * 400 + i64::from(month <= 2);
    (year, month, day_of_year - (153 * month_index + 2) / 5 + 1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timestamps_round_trip() {
        for (text, millis) in [
            ("1970-01-01T00:00:00.000Z", 0),
            ("2000-02-29T12:30:45.678Z", 951_827_445_678),
            ("2026-12-22T02:00:05.000Z", 1_797_904_805_000),
        ] {
            assert_eq!(parse_millis(text), Some(millis));
            assert_eq!(format_millis(millis), text);
        }
        assert_eq!(parse_millis("2026-12-22T02:00Z"), Some(1_797_904_800_000));
        assert_eq!(parse_millis("2026-12-22T02:00:05.120456Z"), Some(1_797_904_805_120));
        for text in ["", "2026-12-22", "2026-13-01T00:00:00Z", "2026-12-22T02:00:05+01:00"] {
            assert_eq!(parse_millis(text), None, "{text}");
        }
    }
}
