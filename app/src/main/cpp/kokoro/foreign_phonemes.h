// Phonemes of other languages for Piper voices: one line per clause, "<punctuation or -><IPA>\n".
// eSpeak NG 1.52.0 does not report what ended a clause, so it is read from the text the clause consumed.
#pragma once
#include <espeak-ng/speak_lib.h>
#include <cstring>
#include <string>

// Where the clause ended: eSpeak's cursor stands after its mark, or one character further when it looked ahead.
inline char clause_mark(const char *begin, const char *to) {
    const char *at = to;
    for (int skipped = 0; at > begin && skipped < 12; ++skipped) {
        const char *start = at - 1;
        while (start > begin && (static_cast<unsigned char>(*start) & 0xC0) == 0x80) --start;
        const std::string ch(start, at);
        if (ch.size() == 1 && std::strchr(".,!?;:", ch[0])) return ch[0];
        if (ch == "\xE2\x80\xA6") return '.';
        const bool passes = ch == " " || ch == "\n" || ch == "\"" || ch == "'" || ch == ")" || ch == "]" || ch == "-" || ch == "\xC2\xA0" ||
            ch == "\xC2\xBB" || ch == "\xC2\xAB" || (ch.size() == 3 && ch.compare(0, 2, "\xE2\x80") == 0);
        if (!passes && skipped > 0) break;
        at = start;
    }
    return '-';
}

inline std::string foreign_phonemes(const std::string &input) {
    const void *cursor = input.c_str();
    std::string output;
    size_t clauses = 0;
    while (cursor && *static_cast<const char *>(cursor) && clauses++ < 1024) {
        const char *before = static_cast<const char *>(cursor);
        const char *ipa = espeak_TextToPhonemes(&cursor, espeakCHARS_UTF8, espeakPHONEMES_IPA);
        const char *after = cursor ? static_cast<const char *>(cursor) : input.c_str() + input.size();
        if (ipa && *ipa) { output += clause_mark(before, after); output += ipa; output += '\n'; }
        if (cursor == before) break;
    }
    return output;
}
