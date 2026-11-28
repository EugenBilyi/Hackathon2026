# STT model comparison (stage 5.1)

Date: 2026-11-28. Decision context: ADR 0039.

## Setup

- Recordings: four sessions recorded on the SM-R875F watch (16 kHz mono Opus 16 kbit/s, `VOICE_RECOGNITION` source), transferred over BLE to the Pixel 7 and copied from the phone queue before upload. One speaker reading the same prepared sentence in English, Ukrainian, Russian and Slovak (12–18 s each, two segments per session). Copies were deleted after the measurement.
- Host: laptop CPU (8 threads, `OMP_NUM_THREADS=4`), no GPU. Faster-Whisper 1.2.1, CTranslate2 int8 (`compute_type=default` now resolves to int8 on CPU; the float16 weights otherwise fall back to float32 and run about 2–3× slower).
- Tool: `wearable-stt-bench --references DIR`, whole-session transcription with VAD and beam 5.
- WER is pessimistic: the references spell "ten/десять/десятій/desiatej" as words, while the models write `10`; every sentence loses one or two words on that alone.

## Results

Auto = language detection restricted to `en,uk,ru,sk`; forced = language set explicitly (what the phone's language setting does).

| Model | Mode | en WER | uk WER | ru WER | sk WER | sk detected as | RTF (CPU) |
| --- | --- | --- | --- | --- | --- | --- | --- |
| tiny | auto | 6.7% | 37.5% | 30.4% | 75.0% | sk (p=0.43) | 0.05 |
| small | auto | 3.3% | 20.8% | 4.3% | 100% | **uk** (p=0.93) | 0.19 |
| large-v3-turbo | auto | 3.3% | 16.7% | 8.7% | 100% | **uk** (p=0.88) | 0.83 |
| small | forced | 3.3% | 20.8% | 4.3% | 33.3% | — | 0.10–0.20 |
| large-v3-turbo | forced | 3.3% | 16.7% | 8.7% | 33.3% | — | 0.35–0.70 |

Observations:

- `tiny` (the previous default) produces garbled words in every Slavic language: "до сяки", "розплату", "в суде результат от". This matches the user's report that words were recognized incorrectly.
- `large-v3-turbo` output is close to verbatim. Its Russian "errors" are real speech the reference does not contain ("ну и", a filler the speaker said); its Ukrainian is grammatically cleaner than `small` (`оновлений` vs the Russianism `обновлений`).
- Slovak is the hard case. Whisper's language detection does not even put `sk` in its top 8 for this speaker (uk 0.88, ru 0.08), so automatic detection transcribes Slovak speech as Cyrillic pseudo-Ukrainian with 100% WER. Trying each allowed language and comparing decoding confidence did not fix it (`large-v3-turbo` still preferred uk: −0.22 vs −0.36 mean log-probability). With the language forced, both models produce readable Slovak; the remaining errors follow the speaker's accent (`govorom`, `baterie`).
- Speed: on the laptop CPU `large-v3-turbo` runs at roughly 0.4–0.8× real time, so a 30-minute session takes 12–25 minutes. Acceptable for short demo recordings; long sessions need the GPU host.

## End-to-end check on devices

After the changes, two new watch recordings went through watch → phone → backend (`large-v3-turbo`, laptop CPU) → phone → watch notification:

- Slovak with the phone's language set to Slovenčina: near verbatim, one error (`týmom` for `tímom`).
- Russian with English words mixed in (`schedule`, `meeting`): Russian text with the English words kept as spoken.

## Decisions taken from this measurement

- Default model `large-v3-turbo`, int8 on CPU and float16 on GPU.
- The phone gets a "Language" setting (Auto, English, Українська, Русский, Slovenčina) sent as `X-Speech-Language` with each upload; the backend uses it instead of detection. Auto remains for en/uk/ru, where detection was correct with p ≥ 0.88.
- Watch Opus bitrate stays at 16 kbit/s: recognition with the language set is near verbatim, so codec quality is not the limiting factor.
- Next: repeat on the supercomputer GPU (setup in `../deployment/supercomputer.md`) with `large-v3` and Canary-1B-v2/Parakeet-TDT-0.6B-v3, which are expected to handle Slovak better; add more speakers and longer, spontaneous speech.
