# Лицензии и сторонние компоненты

MyTTS (пакет `com.davnozdu.supertonic.tts.fork`) распространяется по GNU General Public
License v3 — полный текст в [LICENSE](LICENSE). Ниже перечислено, что внутри и на каких
условиях, чтобы получатель сборки видел состав и мог проверить каждую часть отдельно.

Лицензия приложения покрывает только наш код. Чужие веса, словари и записи голосов
остаются под своими лицензиями, перечисленными здесь.

## Код

| Компонент | Лицензия | Где уведомление |
|---|---|---|
| TeraTTS (форк) | GPL-3 | `LICENSE`, исходники в репозитории |
| eSpeak NG (JNI) | GPL-3 | `LICENSE`, исходники в репозитории |
| Pocket TTS Android Engine | MIT | `vendor/pockettts/ANDROID-ENGINE-LICENSE`, `UPSTREAM-NOTICES.md` |
| ONNX Runtime | MIT | `app/src/main/assets/executorch.LICENSE.txt`, `pytorch.LICENSE.txt` |
| PyTorch, ExecuTorch | BSD-3 | там же |
| SentencePiece | Apache-2.0 | `app/src/main/assets/pocket_third_party_notices.txt` |
| RUAccent | MIT | `app/src/main/assets/TERA_RUACCENT_NOTICE.txt` |
| Церковнославянские ударения (словарь mr430, 4PDA; из TeraTTS 1.59) | GPL-3 | `LICENSE`, источник указан в коде |
| Исправление ошибок в словах (WordFixer, из TeraTTS 1.66–1.67) | GPL-3 | `LICENSE`, источник указан в коде |
| GLiNER2.5 (порт токенизатора и декодера) | Apache-2.0 | `app/src/main/assets/gliner.NOTICE.txt` |

## Модели

| Модель | Лицензия | Как попадает в приложение |
|---|---|---|
| Silero TTS v5.6 (русский) | CC BY-NC-SA 4.0 | скачивается из нашего релиза по команде пользователя |
| Kokoro-RU v2 (Света, Маша, Дима) | OpenRAIL | скачивается по команде пользователя |
| GLiNER2.5-multi-v1 | Apache-2.0 | скачивается с Hugging Face, 1,1 ГБ |
| Stable Audio 3 Small/Medium (музыка и звуки) | Stability AI Community License | скачивается из нашего релиза; в интерфейсе строка «Powered by Stability AI» |
| Gemma 4 (локальный резерв LLM) | Gemma Terms of Use | скачивается по команде пользователя |

Модели не входят в APK: они лежат отдельными файлами, скачиваются по явной команде
и проверяются по SHA-256.

## Словари и данные

| Файл | Источник | Лицензия |
|---|---|---|
| `app/src/main/assets/names_ru.tsv` | Викисловарь через kaikki.org | CC BY-SA 4.0, `names_ru.NOTICE.txt` |
| `app/src/main/assets/book_morph_ru.tsv.gz` | OpenCorpora (pymorphy3-dicts-ru) | CC BY-SA 3.0, `book_morph_ru.NOTICE.txt` |
| `app/src/main/assets/silero_phrases.tsv.gz` | silero-stress 1.5 | MIT, `silero_phrases.NOTICE.txt` |

## Голоса и звуки

| Что | Источник | Лицензия |
|---|---|---|
| Голосовые референсы Shtorm (alba, marius и др.) | kyutai/tts-voices | CC BY 4.0, `docs/SHTORM_VOICES.md` |
| Библиотека голосов Tera | наши записи и открытые источники | указана в описании каждого голоса |
| Пространственные отклики головы KEMAR | Bill Gardner и Keith Martin, MIT Media Laboratory (1994), [TR #280](https://sound.media.mit.edu/resources/KEMAR.html) | свободное использование с указанием авторов, `kemar_diffuse_horizontal.NOTICE.txt` |
| Steam Audio 4.8.1 (объёмная сцена в наушниках) | Valve Corporation, [steam-audio](https://github.com/ValveSoftware/steam-audio) | Apache-2.0; сторонние компоненты — `steam_audio_THIRDPARTY.md`, `steam_audio.NOTICE.txt` |
| Голова Neumann KU100 (HRIR_L2702, по выбору) | Benjamin Bernschütz, TH Köln, [zenodo 3928297](https://doi.org/10.5281/zenodo.3928297) | CC BY 3.0, скачивается из релиза headphone-hrtf-v1 |
| Головы SADIE II H3, H6 (по выбору) | University of York, [zenodo 12092466](https://doi.org/10.5281/zenodo.12092466) | Apache-2.0, скачивается из релиза headphone-hrtf-v1 |
| База звуков событий и локаций | сгенерирована Stable Audio 3 + записи Freesound | по лицензии каждой записи, см. `CREDITS` внутри архива базы |

## Что нельзя распространять

- Голосовые референсы, у которых нет письменной лицензии (часть записей Shtorm), —
  только локально, не в сборках и не в релизах.
- Модели Silero (CC BY-NC-SA 4.0) — некоммерческое использование; для коммерческого
  продукта нужна замена.

Вопросы по составу и лицензиям — через issue в этом репозитории.
