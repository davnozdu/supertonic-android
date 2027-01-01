pub fn lookup(sorted: &[u8], key: i64) -> i32 {
    let count = sorted.len() / 8;
    let read = |i: usize| {
        let start = i * 8;
        i64::from_le_bytes(sorted[start..start + 8].try_into().unwrap())
    };
    let (mut low, mut high) = (0, count);
    while low < high {
        let mid = low + (high - low) / 2;
        if read(mid) < key {
            low = mid + 1;
        } else {
            high = mid;
        }
    }
    if low < count && read(low) == key {
        low as i32
    } else {
        -1
    }
}

/// The wire index hashes Java UTF-16 code units, including signed ordering of the resulting keys.
pub fn windows(text: &[u16], count: usize) -> Option<Vec<i64>> {
    if text.is_empty() || count > text.len() {
        return None;
    }
    let mut starts = [0; 4];
    let mut word = 0;
    let mut hashes = Vec::with_capacity(count);
    for (i, &c) in text.iter().enumerate() {
        if c != 32 && i + 1 != text.len() {
            continue;
        }
        if word >= 3 {
            let start = starts[(word - 3) % 4];
            let end = if c == 32 { i } else { i + 1 };
            let mut hash = 0xcbf29ce484222325u64;
            for &unit in &text[start..end] {
                hash = (hash ^ u64::from(unit)).wrapping_mul(0x100000001b3);
            }
            hashes.push(hash as i64);
        }
        word += 1;
        starts[word % 4] = i + 1;
    }
    (hashes.len() == count).then_some(hashes)
}

/// Find the only occurrence of the quote at whole-word boundaries.
pub fn unique_quote(text: &[u16], quote: &[u16]) -> i32 {
    if quote.is_empty() || quote.len() > text.len() {
        return -1;
    }
    let mut word = 0;
    let mut found = -1;
    for start in 0..=text.len() - quote.len() {
        if start > 0 {
            if text[start - 1] != 32 {
                continue;
            }
            word += 1;
        }
        let end = start + quote.len();
        if (end == text.len() || text[end] == 32) && &text[start..end] == quote {
            if found >= 0 {
                return -1;
            }
            found = word;
        }
    }
    found
}

/// Resolve gaps and return (character offset, voice code) pairs for the final speech spans.
pub fn role_spans(matches: &[i32], offsets: &[i32], anchored_start: bool) -> Vec<i32> {
    if matches.len() != offsets.len() {
        return Vec::new();
    }
    let Some(&first) = matches.iter().find(|&&voice| voice >= 0) else {
        return Vec::new();
    };
    if matches.len() >= 8
        && !anchored_start
        && matches
            .iter()
            .skip(3)
            .filter(|&&voice| voice >= 0)
            .take(2)
            .count()
            < 2
    {
        return Vec::new();
    }
    let mut spans = vec![0, first];
    let mut previous = first;
    let mut last_cut = 0;
    for (&voice, &offset) in matches.iter().zip(offsets).skip(1) {
        if voice >= 0 && voice != previous {
            if offset > last_cut {
                spans.extend([offset, voice]);
                last_cut = offset;
            }
            previous = voice;
        }
    }
    spans
}
