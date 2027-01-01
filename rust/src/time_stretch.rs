/// WSOLA with Kotlin's frame positions and summation order. A sample is covered by at most two frames,
/// so normalization is derived from the Hann window without a second output-length buffer.
pub fn stretch(input: &[f32], rate: f32, window: &[f32], tolerance: i32) -> Vec<f32> {
    let output_len = (input.len() as f32 / rate) as usize;
    let mut output = vec![0.0; output_len];
    let hop = window.len() / 2;
    let input_hop = hop as f32 * rate;
    let sample = |i: i32| input.get(i as usize).copied().unwrap_or(0.0);
    let slice = |start: i32| {
        let start = usize::try_from(start).ok()?;
        input.get(start..start + hop)
    };
    let mut previous = 0;
    for (frame, out_pos) in (0..output_len).step_by(hop).enumerate() {
        let nominal = (frame as f32 * input_hop) as i32;
        let pos = if frame == 0 {
            0
        } else {
            let continuation = previous + hop as i32;
            let target = slice(continuation);
            let mut best = nominal;
            let mut best_score = -f32::MAX;
            for delta in (-tolerance..=tolerance).step_by(2) {
                let candidate = nominal + delta;
                let score = if let (Some(a), Some(b)) = (slice(candidate), target) {
                    dot(a, b)
                } else {
                    let mut score = 0.0;
                    for j in (0..hop as i32).step_by(2) {
                        score += sample(candidate + j) * sample(continuation + j);
                    }
                    score
                };
                if score > best_score {
                    best_score = score;
                    best = candidate;
                }
            }
            best.max(0)
        };
        for (i, (dst, &weight)) in output[out_pos..].iter_mut().zip(window).enumerate() {
            *dst += sample(pos + i as i32) * weight;
        }
        previous = pos;
    }
    for (i, value) in output.iter_mut().enumerate() {
        let phase = i % hop;
        let norm = if i < hop {
            window[phase]
        } else {
            window[phase + hop] + window[phase]
        };
        if norm > 1e-3 {
            *value /= norm;
        }
    }
    output
}

fn dot(a: &[f32], b: &[f32]) -> f32 {
    let mut total = 0.0;
    for (x, y) in a.chunks_exact(8).zip(b.chunks_exact(8)) {
        #[cfg(target_arch = "aarch64")]
        let product: [f32; 4] = {
            use std::arch::aarch64::{vld2q_f32, vmulq_f32, vst1q_f32};
            let mut product = [0.0; 4];
            // Each load reads eight samples. The first vector contains the even-indexed four.
            unsafe {
                vst1q_f32(
                    product.as_mut_ptr(),
                    vmulq_f32(vld2q_f32(x.as_ptr()).0, vld2q_f32(y.as_ptr()).0),
                )
            };
            product
        };
        #[cfg(not(target_arch = "aarch64"))]
        let product = [x[0] * y[0], x[2] * y[2], x[4] * y[4], x[6] * y[6]];
        // Accumulate in the original order so rounding cannot change which frame wins.
        for value in product {
            total += value;
        }
    }
    let tail = a.len() / 8 * 8;
    for (&x, &y) in a[tail..].iter().zip(&b[tail..]).step_by(2) {
        total += x * y;
    }
    total
}
