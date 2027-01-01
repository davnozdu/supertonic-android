/* gigaam.h — распознавание GigaAM v4 e2e RNN-T без ONNX Runtime.
 *
 * Веса — файл, который пишет tools/gigaam_export.py; он отображается в память
 * через mmap и не копируется, поэтому под нехваткой памяти система просто
 * отбрасывает его страницы, а не пишет их в своп.
 *
 * Движок отдаёт номера токенов; сборка текста по словарю остаётся в Rust. */
#ifndef LLM_DICT_GIGAAM_H
#define LLM_DICT_GIGAAM_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct gigaam gigaam;

/* Открывает файл весов. threads — сколько потоков считать (1..16).
 * При ошибке возвращает NULL и пишет причину в err. */
gigaam *gigaam_open(const char *path, int threads, char *err, size_t err_len);
gigaam *gigaam_open_fd(int fd, const char *path, int threads, char *err, size_t err_len);
void gigaam_close(gigaam *g);

/* Распознаёт запись 16 кГц моно (−1…1). max_tokens — предел токенов на кадр
 * в жадном RNN-T (у v4 — 10). Номера токенов пишутся в ids (не больше cap);
 * возвращается их число или −1 при ошибке. */
int gigaam_transcribe(gigaam *g, const float *pcm, size_t n, int max_tokens, int *ids, int cap);

/* Для сверки с ONNX Runtime: выход энкодера [кадры][768]. Возвращает число
 * кадров или −1; буфер освобождается free(). */
int gigaam_encode(gigaam *g, const float *pcm, size_t n, float **out);

/* Шаги декодера по отдельности — для поиска с подсказками словаря в Rust.
 * GIGAAM_HID — ширина состояний и проекций. */
#define GIGAAM_HID 320
int gigaam_vocab_size(const gigaam *g);
/* Проекция выхода энкодера [кадры][768] в [кадры][GIGAAM_HID]; 0 или −1. */
int gigaam_project(gigaam *g, const float *enc, int frames, float *out);
/* Шаг предиктора: обновляет h и c, пишет проекцию в pred. */
void gigaam_predict(const gigaam *g, int token, float *h, float *c, float *pred);
/* Логиты joint для кадра и состояния предиктора, gigaam_vocab_size чисел. */
void gigaam_joint(const gigaam *g, const float *frame, const float *pred, float *logits);

/* Время по этапам последнего вызова, секунды: признаки, энкодер, декодер. */
void gigaam_timings(const gigaam *g, double *mel, double *enc, double *dec);

/* Причина последней ошибки gigaam_transcribe или gigaam_encode. */
const char *gigaam_error(const gigaam *g);

#ifdef __cplusplus
}
#endif
#endif
