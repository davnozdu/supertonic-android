/// Convolve one PCM16 chunk with its preceding samples, newest coefficient first.
pub fn filter(history: &[i16], input: &[u8], taps: &[f64], skip: usize) -> Option<Vec<u8>> {
    let count = input.len() / 2;
    if input.len() % 2 != 0 || taps.is_empty() || history.len() + 1 != taps.len() || skip > count {
        return None;
    }
    let mut samples = Vec::with_capacity(history.len() + count);
    samples.extend_from_slice(history);
    samples.extend(
        input
            .chunks_exact(2)
            .map(|p| i16::from_le_bytes([p[0], p[1]])),
    );
    let mut output = Vec::with_capacity((count - skip) * 2);
    for window in samples.windows(taps.len()).skip(skip) {
        let mut y = 0.0;
        for (&tap, &sample) in taps.iter().zip(window.iter().rev()) {
            y += tap * f64::from(sample);
        }
        // Equivalent to Java Math.round, including negative half-integers.
        let floor = y.floor();
        let rounded = if y - floor >= 0.5 { floor + 1.0 } else { floor };
        let value = rounded.clamp(-32768.0, 32767.0) as i16;
        output.extend_from_slice(&value.to_le_bytes());
    }
    Some(output)
}

/// Quantize one block of float samples into PCM16. Keep scratch storage bounded at the JNI boundary.
pub fn quantize(samples: &[f32], output: &mut [i8], scale: f32, soft: bool) -> Option<()> {
    for (&sample, out) in samples.iter().zip(output.chunks_exact_mut(2)) {
        if !sample.is_finite() {
            return None;
        }
        let x = sample * scale;
        let v = if !soft {
            x.clamp(-0.98, 0.98)
        } else if x.abs() <= 0.8 {
            x
        } else {
            let span = 0.98f32 - 0.8f32;
            let position = f64::from((x.abs() - 0.8) / span);
            let level = 0.8 + span * position.tanh() as f32;
            if x < 0.0 {
                -level
            } else {
                level
            }
        };
        let pair = ((v * 32767.0) as i16).to_le_bytes();
        out[0] = pair[0] as i8;
        out[1] = pair[1] as i8;
    }
    Some(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_history_and_rounds_like_java() {
        let bytes = [
            (-3i16).to_le_bytes(),
            2i16.to_le_bytes(),
            5i16.to_le_bytes(),
        ]
        .concat();
        let actual = filter(&[-2], &bytes, &[0.5, 0.5], 0).unwrap();
        let values: Vec<_> = actual
            .chunks_exact(2)
            .map(|p| i16::from_le_bytes([p[0], p[1]]))
            .collect();
        assert_eq!(values, [-2, 0, 4]);
        assert_eq!(filter(&[-2], &bytes, &[0.5, 0.5], 1).unwrap(), &actual[2..]);
    }
}

/// Process the positions known to the caller, including at most one history suffix before this chunk.
pub fn interpolate(
    input: &[u8],
    history: &[i32],
    start: i64,
    emitted: i64,
    until: i64,
    source: i64,
    target: i64,
) -> Option<Vec<u8>> {
    let count = usize::try_from(until.checked_sub(emitted)?).ok()?;
    if source <= 0 || target <= 0 || start < 0 || emitted < 0 {
        return None;
    }
    let sample = |index: i64| -> Option<i32> {
        if index < start {
            let at = usize::try_from(history.len() as i64 + index - start).ok()?;
            return history.get(at).copied();
        }
        let offset = usize::try_from(index - start).ok()?.checked_mul(2)?;
        let pcm = input.get(offset..offset + 2)?;
        Some(i32::from(i16::from_le_bytes([pcm[0], pcm[1]])))
    };
    let mut output = Vec::with_capacity(count.checked_mul(2)?);
    for position in emitted..until {
        let at = position.checked_mul(source)?;
        let left = at / target;
        let fraction = at % target;
        let a = sample(left)?;
        let value = if fraction == 0 {
            a
        } else {
            (f64::from(a) + f64::from(sample(left + 1)? - a) * fraction as f64 / target as f64)
                as i32
        };
        output.extend_from_slice(&(value as i16).to_le_bytes());
    }
    Some(output)
}

pub fn stereo(input: &[u8], left: f32, right: f32) -> Vec<u8> {
    let mut output = vec![0; input.len() * 2];
    for (sample, out) in input.chunks_exact(2).zip(output.chunks_exact_mut(4)) {
        let sample = f32::from(i16::from_le_bytes([sample[0], sample[1]]));
        // Java converts to i32 first, before storing the low 16 bits.
        let l = (sample * left) as i32 as i16;
        let r = (sample * right) as i32 as i16;
        out[..2].copy_from_slice(&l.to_le_bytes());
        out[2..].copy_from_slice(&r.to_le_bytes());
    }
    output
}

pub fn binaural(
    input: &[u8],
    frames: usize,
    silent: bool,
    history: &mut [f32],
    at: usize,
    left: &[f32],
    right: &[f32],
) -> Vec<f32> {
    let n = left.len();
    let mut output = Vec::with_capacity(frames * 2);
    let mut offset = at;
    for i in 0..frames {
        let x = if silent {
            0.0
        } else {
            f32::from(i16::from_le_bytes([input[i * 2], input[i * 2 + 1]])) / 32768.0
        };
        history[offset] = x;
        history[offset + n] = x;
        let (mut l, mut r) = (0.0, 0.0);
        let window = &history[offset + 1..=offset + n];
        for ((&sample, &lk), &rk) in window.iter().rev().zip(left).zip(right) {
            l += sample * lk;
            r += sample * rk;
        }
        output.extend([l, r]);
        offset += 1;
        if offset == n {
            offset = 0;
        }
    }
    output
}

pub fn trailing_silence(pcm: &[u8], limit: usize) -> i32 {
    pcm.rchunks_exact(2)
        .take(limit)
        .take_while(|p| i16::from_le_bytes([p[0], p[1]]).unsigned_abs() <= 160)
        .count() as i32
}

pub fn speech_duration(pcm: &[u8], frame_samples: usize) -> i64 {
    let rms: Vec<_> = pcm
        .chunks_exact(frame_samples * 2)
        .map(|frame| {
            let energy: u64 = frame
                .chunks_exact(2)
                .map(|p| {
                    let sample = i64::from(i16::from_le_bytes([p[0], p[1]]));
                    (sample * sample) as u64
                })
                .sum();
            (energy as f64 / frame_samples as f64).sqrt()
        })
        .collect();
    let peak = rms.iter().copied().fold(0.0, f64::max);
    if peak == 0.0 {
        return 0;
    }
    let floor = peak / 100.0;
    let first = rms.iter().position(|&x| x >= floor).unwrap();
    let last = rms.iter().rposition(|&x| x >= floor).unwrap();
    (last - first + 1) as i64 * 10
}
