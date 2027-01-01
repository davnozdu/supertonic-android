fn invisible(c: u16) -> bool {
    matches!(c, 0xAD | 0xFEFF | 0x2060 | 0x200C | 0x200D | 0x180E)
}

fn russian(c: u16) -> bool {
    matches!(c, 0x410..=0x44f | 0x401 | 0x451)
}

fn latin(c: u16) -> bool {
    matches!(c, 65..=90 | 97..=122)
}

fn lookalike(c: u16) -> Option<u16> {
    match c {
        97 => Some(0x430),
        101 => Some(0x435),
        111 => Some(0x43e),
        112 => Some(0x440),
        99 => Some(0x441),
        121 => Some(0x443),
        120 => Some(0x445),
        107 => Some(0x43a),
        65 => Some(0x410),
        66 => Some(0x412),
        69 => Some(0x415),
        75 => Some(0x41a),
        77 => Some(0x41c),
        72 => Some(0x41d),
        79 => Some(0x41e),
        80 => Some(0x420),
        67 => Some(0x421),
        84 => Some(0x422),
        88 => Some(0x425),
        89 => Some(0x423),
        _ => None,
    }
}

fn basic(c: u16) -> bool {
    russian(c)
        || matches!(c, 0..=127 | 0x85 | 0xa0 | 0xab | 0xbb | 0x1680 | 0x2000..=0x200b
        | 0x2010..=0x2014 | 0x2018..=0x201f | 0x2026 | 0x2028 | 0x2029 | 0x202f
        | 0x2043 | 0x205f | 0x2212 | 0x3000 | 0xfe63 | 0xff0d)
}

fn spacing(c: u16) -> u16 {
    match c {
        10 | 13 => c,
        9..=13
        | 28..=32
        | 0x85
        | 0xa0
        | 0x1680
        | 0x2000..=0x200b
        | 0x2028
        | 0x2029
        | 0x202f
        | 0x205f
        | 0x3000 => 32,
        0x2010..=0x2012 | 0x2043 | 0x2212 | 0xfe63 | 0xff0d => 45,
        _ => c,
    }
}

/// Common Russian text. Other scripts and combining marks retain the JVM's full Unicode path.
pub fn prepare(input: &[u16], normalize_spacing: bool) -> Option<Vec<u16>> {
    let mut result = Vec::with_capacity(input.len());
    let mut token_start = 0;
    let mut has_russian = false;
    let mut has_latin = false;
    let mut convertible = true;
    for &c in input {
        if invisible(c) {
            continue;
        }
        if !basic(c) {
            return None;
        }
        if russian(c) || latin(c) {
            has_russian |= russian(c);
            if latin(c) {
                has_latin = true;
                convertible &= lookalike(c).is_some();
            }
            result.push(c);
            continue;
        }
        finish_token(
            &mut result[token_start..],
            has_russian && has_latin && convertible,
        );
        result.push(if normalize_spacing { spacing(c) } else { c });
        token_start = result.len();
        has_russian = false;
        has_latin = false;
        convertible = true;
    }
    finish_token(
        &mut result[token_start..],
        has_russian && has_latin && convertible,
    );
    Some(result)
}

fn finish_token(token: &mut [u16], convert: bool) {
    if convert {
        for c in token {
            if let Some(replacement) = lookalike(*c) {
                *c = replacement;
            }
        }
    }
}
