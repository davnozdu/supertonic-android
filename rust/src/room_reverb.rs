pub fn reverb(
    input: &[u8],
    ring: &mut [f32],
    ends: &[usize; 13],
    cursor: &mut [usize; 13],
    signal: &mut [f32; 10],
    params: &[f32; 7],
) -> Vec<i8> {
    let [size, damp, wet_mix, muffle, feedback, echo_level, amount] = *params;
    let mut out = Vec::with_capacity(input.len());
    for pcm in input.chunks_exact(2) {
        let raw = f32::from(i16::from_le_bytes([pcm[0], pcm[1]])) / 32768.0;
        let x = if muffle > 0.0 {
            signal[8] += muffle * (raw - signal[8]);
            signal[9] += muffle * (signal[8] - signal[9]);
            signal[9]
        } else {
            raw
        };
        let mut start = 0;
        let mut wet = 0.0;
        for i in 0..8 {
            let at = start + cursor[i];
            let y = ring[at];
            signal[i] = y * (1.0 - damp) + signal[i] * damp;
            ring[at] = x * 0.015 + signal[i] * size;
            cursor[i] = if at + 1 == ends[i] { 0 } else { cursor[i] + 1 };
            start = ends[i];
            wet += y;
        }
        for i in 8..12 {
            let at = start + cursor[i];
            let b = ring[at];
            ring[at] = wet + b * 0.5;
            wet = -wet + b;
            cursor[i] = if at + 1 == ends[i] { 0 } else { cursor[i] + 1 };
            start = ends[i];
        }
        let mut value = x * (1.0 - wet_mix) + wet * 3.0 * wet_mix;
        if start < ends[12] {
            let at = start + cursor[12];
            let echo = ring[at];
            ring[at] = x + echo * feedback;
            cursor[12] = if at + 1 == ends[12] {
                0
            } else {
                cursor[12] + 1
            };
            value += echo * echo_level * amount;
        }
        let [lo, hi] = ((value.clamp(-1.0, 1.0) * 32767.0) as i16).to_le_bytes();
        out.extend([lo as i8, hi as i8]);
    }
    out
}
