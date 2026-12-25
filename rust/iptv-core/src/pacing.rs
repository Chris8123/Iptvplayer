pub const NORMAL: f32 = 1.0;
pub const SLOW: f32 = 0.97;

const PEAK_MS: u32 = 8_000;
const LOW_MS: u32 = 6_000;
const RECOVERED_MS: u32 = 9_000;
const MAX_DRAIN_PERCENT: u64 = 8;

#[uniffi::export]
pub fn live_speed(buffered_ms: u32, peak_ms: u32, since_peak_ms: u32, slowed: bool) -> f32 {
    if slowed {
        return if buffered_ms >= RECOVERED_MS { NORMAL } else { SLOW };
    }
    let drained = u64::from(peak_ms.saturating_sub(buffered_ms));
    let gentle = drained * 100 <= u64::from(since_peak_ms) * MAX_DRAIN_PERCENT;
    if peak_ms >= PEAK_MS && buffered_ms < LOW_MS && gentle { SLOW } else { NORMAL }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reconnects(delivery: f64, pacing: bool) -> u32 {
        let (mut buffer, mut peak, mut peak_at, mut slowed, mut count) = (12_000.0_f64, 0_u32, 0_u32, false, 0);
        for now in (0..3_600_000_u32).step_by(1_000) {
            let b = buffer as u32;
            if b >= peak {
                (peak, peak_at) = (b, now);
            }
            if b < 2_000 {
                (buffer, peak, slowed) = (12_000.0, 0, false);
                count += 1;
                continue;
            }
            slowed = pacing && live_speed(b, peak, now - peak_at, slowed) < NORMAL;
            buffer += 1_000.0 * (delivery - f64::from(if slowed { SLOW } else { NORMAL }));
        }
        count
    }

    #[test]
    fn slow_senders_need_fewer_reconnects() {
        assert_eq!(reconnects(1.0, true), 0);
        assert!(reconnects(0.98, false) >= 6);
        assert_eq!(reconnects(0.98, true), 0);
        assert!(reconnects(0.96, true) * 2 <= reconnects(0.96, false));
    }

    #[test]
    fn hopeless_senders_are_not_slowed() {
        assert_eq!(reconnects(0.84, true), reconnects(0.84, false));
        assert_eq!(live_speed(5_000, 12_000, 40_000, false), NORMAL);
    }

    #[test]
    fn speed_changes_only_with_a_reason() {
        assert_eq!(live_speed(3_000, 3_500, 600_000, false), NORMAL);
        assert_eq!(live_speed(6_000, 12_000, 600_000, false), NORMAL);
        assert_eq!(live_speed(5_999, 12_000, 600_000, false), SLOW);
        assert_eq!(live_speed(8_999, 12_000, 600_000, true), SLOW);
        assert_eq!(live_speed(9_000, 12_000, 600_000, true), NORMAL);
    }

    #[test]
    fn extremes_stay_in_range() {
        for b in [0, 1, u32::MAX] {
            for p in [0, 8_000, u32::MAX] {
                for t in [0, 1, u32::MAX] {
                    for s in [false, true] {
                        assert!((SLOW..=NORMAL).contains(&live_speed(b, p, t, s)));
                    }
                }
            }
        }
    }
}
