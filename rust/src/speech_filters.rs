pub struct SpeechFilter<'a> {
    /// Delay, cursor (held, head, emitted), and signal (x1, x2, y1, y2, envelope, gain) belong to the stream.
    pub delay: &'a mut [i32],
    pub cursor: &'a mut [i64; 3],
    pub signal: &'a mut [f64; 6],
    /// Biquad (b0, b1, b2, a1, a2), envelope release, gate open and close.
    pub coefficients: &'a [f64; 8],
    pub flags: u8,
}

impl SpeechFilter<'_> {
    pub fn process(&mut self, input: &[u8], finish: bool) -> Option<Vec<u8>> {
        let delay = self.delay.len();
        let held = usize::try_from(self.cursor[0]).ok()?;
        let mut head = usize::try_from(self.cursor[1]).ok()?;
        if delay == 0 || held > delay || head >= delay || self.cursor[2] < 0 || input.len() % 2 != 0
        {
            return None;
        }
        let fade = self.flags & 1 != 0;
        if finish {
            let mut output = Vec::with_capacity(held * 2);
            for i in 0..held {
                let tail = if fade {
                    (held - i) as f64 / (held + 1) as f64
                } else {
                    1.0
                };
                self.emit(&mut output, self.delay[head], tail);
                head = (head + 1) % delay;
            }
            self.cursor[0] = 0;
            self.cursor[1] = head as i64;
            return Some(output);
        }

        let mut held = held;
        let mut output = Vec::with_capacity(input.len().saturating_sub((delay - held) * 2));
        let [b0, b1, b2, a1, a2, release, _, _] = *self.coefficients;
        for pair in input.chunks_exact(2) {
            let mut x = f64::from(i16::from_le_bytes([pair[0], pair[1]]));
            if self.flags & 2 != 0 {
                let [x1, x2, y1, y2, _, _] = *self.signal;
                let y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
                self.signal[..4].copy_from_slice(&[x, x1, y, y1]);
                x = y;
            }
            if self.flags & 4 != 0 {
                let level = x.abs();
                let envelope = self.signal[4];
                self.signal[4] = if level > envelope {
                    level
                } else {
                    level + (envelope - level) * release
                };
            }
            let sample = x as i16 as i32;
            if held < delay {
                self.delay[(head + held) % delay] = sample;
                held += 1;
            } else {
                self.emit(&mut output, self.delay[head], 1.0);
                self.delay[head] = sample;
                head += 1;
                if head == delay {
                    head = 0;
                }
            }
        }
        self.cursor[0] = held as i64;
        self.cursor[1] = head as i64;
        Some(output)
    }

    fn emit(&mut self, output: &mut Vec<u8>, sample: i32, tail: f64) {
        let mut gain = tail;
        if self.flags & 1 != 0 && self.cursor[2] < self.delay.len() as i64 {
            gain *= (self.cursor[2] + 1) as f64 / (self.delay.len() + 1) as f64;
        }
        if self.flags & 4 != 0 {
            let target = if self.signal[4] >= 32768.0 * 0.004 {
                1.0
            } else {
                0.18
            };
            let last = self.signal[5];
            let rate = if target > last {
                self.coefficients[6]
            } else {
                self.coefficients[7]
            };
            self.signal[5] = target + (last - target) * rate;
            gain *= self.signal[5];
        }
        self.cursor[2] += 1;
        let value = f64::from(sample) * gain;
        let floor = value.floor();
        let rounded = if value - floor >= 0.5 {
            floor + 1.0
        } else {
            floor
        };
        output.extend_from_slice(&(rounded as i16).to_le_bytes());
    }
}
