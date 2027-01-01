pub const MAX_CELLS: usize = 16_000_000;

pub fn align(source: &[i32], target: &[i32]) -> Option<Vec<i32>> {
    let width = target.len();
    let cells = source.len().checked_mul(width)?;
    if cells > MAX_CELLS {
        return None;
    }
    let mut map = vec![-1; source.len()];
    if cells == 0 {
        return Some(map);
    }
    let mut down = vec![0u8; cells.div_ceil(8)];
    let mut row = vec![0u32; width + 1];
    for i in (0..source.len()).rev() {
        let mut diagonal = 0;
        for j in (0..width).rev() {
            let below = row[j];
            if source[i] == target[j] {
                row[j] = diagonal + 1;
            } else if below >= row[j + 1] {
                let cell = i * width + j;
                down[cell / 8] |= 1 << (cell % 8);
            } else {
                row[j] = row[j + 1];
            }
            diagonal = below;
        }
    }
    let (mut i, mut j) = (0, 0);
    while i < source.len() && j < width {
        let cell = i * width + j;
        if source[i] == target[j] {
            map[i] = j as i32;
            i += 1;
            j += 1;
        } else if down[cell / 8] & (1 << (cell % 8)) != 0 {
            i += 1;
        } else {
            j += 1;
        }
    }
    Some(map)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_reference_for_repeated_tokens() {
        for a in 0..128 {
            for b in 0..128 {
                let source: Vec<i32> = (0..7).map(|i| (a >> i) & 1).collect();
                let target: Vec<i32> = (0..7).map(|i| (b >> i) & 1).collect();
                let mut dp = [[0; 8]; 8];
                for i in (0..7).rev() {
                    for j in (0..7).rev() {
                        dp[i][j] = if source[i] == target[j] {
                            dp[i + 1][j + 1] + 1
                        } else {
                            dp[i + 1][j].max(dp[i][j + 1])
                        };
                    }
                }
                let mut expected = vec![-1; 7];
                let (mut i, mut j) = (0, 0);
                while i < 7 && j < 7 {
                    if source[i] == target[j] {
                        expected[i] = j as i32;
                        i += 1;
                        j += 1;
                    } else if dp[i + 1][j] >= dp[i][j + 1] {
                        i += 1;
                    } else {
                        j += 1;
                    }
                }
                assert_eq!(align(&source, &target), Some(expected));
            }
        }
    }
}
