//! Skaz native helpers (JNI): text alignment, book indexes, PCM DSP. The Supertonic ONNX engine that
//! used to live here was removed with the Supertonic model (December 2026).

mod sentence_alignment;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_llm_NativeSentenceAlignment_alignTokens(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    source: jni::objects::JIntArray,
    target: jni::objects::JIntArray,
) -> jni::sys::jintArray {
    let result = (|| {
        let n = env.get_array_length(&source).ok()? as usize;
        let m = env.get_array_length(&target).ok()? as usize;
        if n == 0 || m == 0 || n.checked_mul(m)? > sentence_alignment::MAX_CELLS {
            return None;
        }
        let mut left = vec![0; n];
        let mut right = vec![0; m];
        env.get_int_array_region(&source, 0, &mut left).ok()?;
        env.get_int_array_region(&target, 0, &mut right).ok()?;
        let mapping = sentence_alignment::align(&left, &right)?;
        let out = env.new_int_array(n as i32).ok()?;
        env.set_int_array_region(&out, 0, &mapping).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

mod pcm_filter;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_filterPcm16(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    history: jni::objects::JShortArray,
    input: jni::objects::JByteArray,
    taps: jni::objects::JDoubleArray,
    skip: jni::sys::jint,
) -> jni::sys::jbyteArray {
    let result = (|| {
        let n = env.get_array_length(&taps).ok()? as usize;
        if !(1..=127).contains(&n) || env.get_array_length(&history).ok()? as usize != n - 1 {
            return None;
        }
        let mut previous = [0i16; 126];
        let mut coefficients = [0.0; 127];
        env.get_short_array_region(&history, 0, &mut previous[..n - 1]).ok()?;
        env.get_double_array_region(&taps, 0, &mut coefficients[..n]).ok()?;
        let bytes = env.convert_byte_array(&input).ok()?;
        let result = pcm_filter::filter(&previous[..n - 1], &bytes, &coefficients[..n], usize::try_from(skip).ok()?)?;
        Some(env.byte_array_from_slice(&result).ok()?.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

mod time_stretch;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_stretchFloats(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JFloatArray,
    rate: jni::sys::jfloat,
    window: jni::objects::JFloatArray,
    tolerance: jni::sys::jint,
) -> jni::sys::jfloatArray {
    let result = (|| {
        let n = env.get_array_length(&input).ok()? as usize;
        let w = env.get_array_length(&window).ok()? as usize;
        if !cfg!(target_arch = "aarch64")
            || !(4096..=8_000_000).contains(&n)
            || !(2..=5760).contains(&w)
            || w % 2 != 0
            || !(1..=1920).contains(&tolerance)
            || !(0.25..=8.0).contains(&rate)
            || n as f32 / rate > 8_000_000.0
        {
            return None;
        }
        let mut samples = vec![0.0; n];
        let mut hann = vec![0.0; w];
        env.get_float_array_region(&input, 0, &mut samples).ok()?;
        env.get_float_array_region(&window, 0, &mut hann).ok()?;
        let audio = time_stretch::stretch(&samples, rate, &hann, tolerance);
        drop(samples);
        drop(hann);
        let output = env.new_float_array(audio.len() as i32).ok()?;
        env.set_float_array_region(&output, 0, &audio).ok()?;
        Some(output.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_quantizeFloats(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JFloatArray,
    scale: jni::sys::jfloat,
    soft: jni::sys::jboolean,
) -> jni::sys::jbyteArray {
    let result = (|| {
        let n = env.get_array_length(&input).ok()? as usize;
        let size = i32::try_from(n.checked_mul(2)?).ok()?;
        let output = env.new_byte_array(size).ok()?;
        let mut samples = [0.0; 2048];
        let mut bytes = [0; 4096];
        for from in (0..n).step_by(samples.len()) {
            let count = (n - from).min(samples.len());
            env.get_float_array_region(&input, from as i32, &mut samples[..count]).ok()?;
            pcm_filter::quantize(&samples[..count], &mut bytes[..count * 2], scale, soft != 0)?;
            env.set_byte_array_region(&output, (from * 2) as i32, &bytes[..count * 2]).ok()?;
        }
        Some(output.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

mod speech_filters;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_cleanPcm16(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    delay: jni::objects::JIntArray,
    cursor: jni::objects::JLongArray,
    signal: jni::objects::JDoubleArray,
    coefficients: jni::objects::JDoubleArray,
    flags: jni::sys::jint,
    finish: jni::sys::jboolean,
) -> jni::sys::jbyteArray {
    let result = (|| {
        let size = env.get_array_length(&delay).ok()? as usize;
        if !(1..=960).contains(&size)
            || env.get_array_length(&cursor).ok()? != 3
            || env.get_array_length(&signal).ok()? != 6
            || env.get_array_length(&coefficients).ok()? != 8
        {
            return None;
        }
        let input = env.convert_byte_array(&input).ok()?;
        let mut ring = [0; 960];
        let mut position = [0; 3];
        let mut state = [0.0; 6];
        let mut settings = [0.0; 8];
        env.get_int_array_region(&delay, 0, &mut ring[..size]).ok()?;
        env.get_long_array_region(&cursor, 0, &mut position).ok()?;
        env.get_double_array_region(&signal, 0, &mut state).ok()?;
        env.get_double_array_region(&coefficients, 0, &mut settings).ok()?;
        let output = speech_filters::SpeechFilter {
            delay: &mut ring[..size], cursor: &mut position, signal: &mut state,
            coefficients: &settings, flags: flags as u8,
        }.process(&input, finish != 0)?;
        let out = env.byte_array_from_slice(&output).ok()?;
        env.set_int_array_region(&delay, 0, &ring[..size]).ok()?;
        env.set_long_array_region(&cursor, 0, &position).ok()?;
        env.set_double_array_region(&signal, 0, &state).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_interpolatePcm16(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    history: jni::objects::JIntArray,
    start: jni::sys::jlong,
    emitted: jni::sys::jlong,
    until: jni::sys::jlong,
    source: jni::sys::jint,
    target: jni::sys::jint,
) -> jni::sys::jbyteArray {
    let result = (|| {
        if !(8000..=192000).contains(&source) || !(8000..=192000).contains(&target) {
            return None;
        }
        let size = env.get_array_length(&history).ok()? as usize;
        if size > 25 { return None; }
        let input = env.convert_byte_array(&input).ok()?;
        let bound = ((input.len() / 2) as i64 + 1) * i64::from(target) / i64::from(source) + 1;
        if until.checked_sub(emitted)? > bound { return None; }
        let mut previous = [0; 25];
        env.get_int_array_region(&history, 0, &mut previous[..size]).ok()?;
        let out = pcm_filter::interpolate(
            &input, &previous[..size], start, emitted, until, i64::from(source), i64::from(target),
        )?;
        Some(env.byte_array_from_slice(&out).ok()?.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

mod book_index;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_books_NativeBookIndex_lookupSorted(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    sorted: jni::objects::JByteBuffer,
    queries: jni::objects::JLongArray,
) -> jni::sys::jintArray {
    let result = (|| {
        let len = env.get_direct_buffer_capacity(&sorted).ok()?;
        if len == 0 || len % 8 != 0 { return None; }
        let base = env.get_direct_buffer_address(&sorted).ok()?;
        // The JVM keeps the direct buffer alive for this call. BookIndexKeys publishes it read-only
        // after filling it; the slice never outlives the JNI call.
        let sorted = unsafe { std::slice::from_raw_parts(base, len) };
        let count = env.get_array_length(&queries).ok()?;
        let mut queries_buffer = vec![0; count as usize];
        env.get_long_array_region(&queries, 0, &mut queries_buffer).ok()?;
        let matches: Vec<_> = queries_buffer.into_iter().map(|key| book_index::lookup(sorted, key)).collect();
        let out = env.new_int_array(count).ok()?;
        env.set_int_array_region(&out, 0, &matches).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_books_NativeBookIndex_hashWindows(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    text: jni::objects::JCharArray,
    count: jni::sys::jint,
) -> jni::sys::jlongArray {
    let result = (|| {
        let len = env.get_array_length(&text).ok()? as usize;
        let mut words = vec![0u16; len];
        env.get_char_array_region(&text, 0, &mut words).ok()?;
        let hashes = book_index::windows(&words, usize::try_from(count).ok()?)?;
        let out = env.new_long_array(count).ok()?;
        env.set_long_array_region(&out, 0, &hashes).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_books_NativeBookIndex_findUniqueQuote(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    text: jni::objects::JCharArray,
    quote: jni::objects::JCharArray,
) -> jni::sys::jint {
    let result = (|| {
        let n = env.get_array_length(&text).ok()? as usize;
        let m = env.get_array_length(&quote).ok()? as usize;
        if m == 0 || m > n { return Some(-1); }
        let mut words = vec![0u16; n];
        let mut quote_words = vec![0u16; m];
        env.get_char_array_region(&text, 0, &mut words).ok()?;
        env.get_char_array_region(&quote, 0, &mut quote_words).ok()?;
        Some(book_index::unique_quote(&words, &quote_words))
    })();
    result.unwrap_or(-2)
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_loudnessStats(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JFloatArray,
    threshold: jni::sys::jfloat,
    prior_energy: jni::sys::jdouble,
    prior_count: jni::sys::jlong,
) -> jni::sys::jdoubleArray {
    let result = (|| {
        let n = env.get_array_length(&input).ok()? as usize;
        let mut samples = [0.0; 2048];
        let mut peak = 0.0f32;
        let mut energy = prior_energy;
        let mut count = prior_count;
        for start in (0..n).step_by(samples.len()) {
            let len = (n - start).min(samples.len());
            env.get_float_array_region(&input, start as i32, &mut samples[..len]).ok()?;
            for &sample in &samples[..len] {
                if !sample.is_finite() { return None; }
                let abs = sample.abs();
                if threshold < 0.0 {
                    peak = peak.max(abs);
                } else if abs >= threshold {
                    energy += f64::from(sample) * f64::from(sample);
                    count += 1;
                }
            }
        }
        let output = env.new_double_array(3).ok()?;
        env.set_double_array_region(&output, 0, &[f64::from(peak), energy, count as f64]).ok()?;
        Some(output.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_books_NativeBookIndex_resolveRoles(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    matches: jni::objects::JIntArray,
    offsets: jni::objects::JIntArray,
    anchored_start: jni::sys::jboolean,
) -> jni::sys::jintArray {
    let result = (|| {
        let n = env.get_array_length(&matches).ok()? as usize;
        if env.get_array_length(&offsets).ok()? as usize != n { return None; }
        let mut voices = vec![0; n];
        let mut cuts = vec![0; n];
        env.get_int_array_region(&matches, 0, &mut voices).ok()?;
        env.get_int_array_region(&offsets, 0, &mut cuts).ok()?;
        let spans = book_index::role_spans(&voices, &cuts, anchored_start != 0);
        let out = env.new_int_array(spans.len() as i32).ok()?;
        env.set_int_array_region(&out, 0, &spans).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

mod room_reverb;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_reverbPcm16(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    ring: jni::objects::JByteBuffer,
    ends: jni::objects::JIntArray,
    cursor: jni::objects::JIntArray,
    signal: jni::objects::JFloatArray,
    parameters: jni::objects::JFloatArray,
) -> jni::sys::jbyteArray {
    let result = (|| {
        if env.get_array_length(&ends).ok()? != 13 || env.get_array_length(&cursor).ok()? != 13
            || env.get_array_length(&signal).ok()? != 10 || env.get_array_length(&parameters).ok()? != 7 {
            return None;
        }
        let size = env.get_direct_buffer_capacity(&ring).ok()?;
        let base = env.get_direct_buffer_address(&ring).ok()?;
        if size % 4 != 0 || (base as usize) % std::mem::align_of::<f32>() != 0 { return None; }
        let mut ends_jni = [0; 13];
        let mut cursor_jni = [0; 13];
        let mut state = [0.0; 10];
        let mut settings = [0.0; 7];
        env.get_int_array_region(&ends, 0, &mut ends_jni).ok()?;
        env.get_int_array_region(&cursor, 0, &mut cursor_jni).ok()?;
        env.get_float_array_region(&signal, 0, &mut state).ok()?;
        env.get_float_array_region(&parameters, 0, &mut settings).ok()?;
        let mut limit = [0; 13];
        let mut position = [0; 13];
        let mut start = 0;
        for i in 0..13 {
            limit[i] = usize::try_from(ends_jni[i]).ok()?;
            position[i] = usize::try_from(cursor_jni[i]).ok()?;
            let length = limit[i].checked_sub(start)?;
            if limit[i] > size / 4 || (i < 12 && length == 0) || position[i] >= length.max(1) { return None; }
            start = limit[i];
        }
        let input = env.convert_byte_array(&input).ok()?;
        let output = env.new_byte_array(input.len() as i32).ok()?;
        // RoomReverb owns this native-order buffer and serializes feed(). No JVM writes occur
        // while this slice is borrowed, and JNI keeps the buffer alive until the call returns.
        let buffer = unsafe { std::slice::from_raw_parts_mut(base.cast::<f32>(), size / 4) };
        let out = room_reverb::reverb(&input, buffer, &limit, &mut position, &mut state, &settings);
        let cursor_data = position.map(|x| x as i32);
        env.set_int_array_region(&cursor, 0, &cursor_data).ok()?;
        env.set_float_array_region(&signal, 0, &state).ok()?;
        env.set_byte_array_region(&output, 0, &out).ok()?;
        Some(output.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

mod book_text;

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeBookText_prepareText(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JCharArray,
    spacing: jni::sys::jboolean,
) -> jni::sys::jcharArray {
    let result = (|| {
        let mut text = vec![0u16; env.get_array_length(&input).ok()? as usize];
        env.get_char_array_region(&input, 0, &mut text).ok()?;
        let normalized = book_text::prepare(&text, spacing != 0)?;
        let out = env.new_char_array(normalized.len() as i32).ok()?;
        env.set_char_array_region(&out, 0, &normalized).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_stereoPcm16(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    left: jni::sys::jfloat,
    right: jni::sys::jfloat,
) -> jni::sys::jbyteArray {
    let result = (|| {
        let input = env.convert_byte_array(&input).ok()?;
        if input.len() > i32::MAX as usize / 2 { return None; }
        let stereo = pcm_filter::stereo(&input, left, right);
        Some(env.byte_array_from_slice(&stereo).ok()?.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_binauralPcm16(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    frames: jni::sys::jint,
    silent: jni::sys::jboolean,
    history: jni::objects::JFloatArray,
    at: jni::sys::jint,
    left: jni::objects::JFloatArray,
    right: jni::objects::JFloatArray,
) -> jni::sys::jfloatArray {
    let result = (|| {
        let n = env.get_array_length(&left).ok()? as usize;
        let at = usize::try_from(at).ok()?;
        let frames = usize::try_from(frames).ok()?;
        let bytes = env.get_array_length(&input).ok()? as usize;
        if !(1..=4096).contains(&n) || at >= n
            || env.get_array_length(&right).ok()? as usize != n
            || env.get_array_length(&history).ok()? as usize != n * 2
            || frames > bytes / 2 { return None; }
        let mut ring = vec![0.0; n * 2];
        let mut kernel_l = vec![0.0; n];
        let mut kernel_r = vec![0.0; n];
        env.get_float_array_region(&history, 0, &mut ring).ok()?;
        env.get_float_array_region(&left, 0, &mut kernel_l).ok()?;
        env.get_float_array_region(&right, 0, &mut kernel_r).ok()?;
        let pcm = if silent != 0 { Vec::new() } else { env.convert_byte_array(&input).ok()? };
        let samples = pcm_filter::binaural(&pcm, frames, silent != 0, &mut ring, at, &kernel_l, &kernel_r);
        let out = env.new_float_array(samples.len() as i32).ok()?;
        env.set_float_array_region(&out, 0, &samples).ok()?;
        env.set_float_array_region(&history, 0, &ring).ok()?;
        Some(out.into_raw())
    })();
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_countTrailingSilence(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    limit: jni::sys::jint,
) -> jni::sys::jint {
    let result = (|| {
        let n = env.get_array_length(&input).ok()? as usize;
        let size = usize::try_from(limit).ok()?.min(n / 2) * 2;
        let mut tail = vec![0i8; size];
        env.get_byte_array_region(&input, (n - size) as i32, &mut tail).ok()?;
        let bytes: Vec<u8> = tail.into_iter().map(|c| c as u8).collect();
        Some(pcm_filter::trailing_silence(&bytes, size / 2))
    })();
    result.unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_utils_NativeAudioDsp_measureSpeechDuration(
    env: jni::JNIEnv,
    _receiver: jni::objects::JObject,
    input: jni::objects::JByteArray,
    frame_samples: jni::sys::jint,
) -> jni::sys::jlong {
    let result = (|| {
        let frame = usize::try_from(frame_samples).ok()?;
        if !(1..=1920).contains(&frame) { return None; }
        let bytes = env.convert_byte_array(&input).ok()?;
        Some(pcm_filter::speech_duration(&bytes, frame))
    })();
    result.unwrap_or(-1)
}
