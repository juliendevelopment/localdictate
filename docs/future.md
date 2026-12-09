# Future development

Ideas and candidates that are **not** started. Being listed here commits to nothing: each entry gives
what is known, what blocks it and the measurement needed before a maintainer decision. Facts below
come from the cited sources on the given date and are not measurements of LocalDictate.

## How the recognition engine fits (context for model changes)

Both apps run speech recognition through **sherpa-onnx** (k2-fsa, Apache 2.0), a library that runs
ONNX-converted speech models locally on the CPU through ONNX Runtime, with no network use:

- Android: the static-link AAR 2.0.1 (arm64-v8a), called from Kotlin ([architecture.md](architecture.md)).
- Linux: the `sherpa-onnx` 2.0.1 Python wheels, pinned by hash in `linux/requirements.lock`
  ([linux.md](linux.md)).

Two models run through it: **Silero VAD** (speech detection, segments of at most 20 s) and
**Parakeet TDT 0.6B v3 int8** (`nemo_transducer`, greedy search; speech to text). Capture, gain,
segmentation, history and insertion do not depend on the model. Replacing the recognizer therefore
needs (1) an export of the new model that sherpa-onnx can load and (2) a sherpa-onnx version that
supports it. Changing sherpa-onnx or the model is a maintainer decision with its own phone check
([status.md](status.md#open-review-points)).

## Candidate recognizer: Cohere Transcribe 2 Nano (noted 9 December 2026)

Cohere released **Transcribe 2** (2B parameters) and **Transcribe 2 Nano** (450M) on 7 December 2026,
open weights under **Apache 2.0** (Parakeet is CC BY 4.0). Seen through Korben's article; Korben
refuses automated fetches, so the facts below come from Cohere's own pages.

| | Transcribe 2 | Transcribe 2 Nano | Parakeet TDT 0.6B v3 (current) |
|---|---|---|---|
| Parameters | 2B | 450M | 600M |
| License | Apache 2.0 | Apache 2.0 | CC BY 4.0 |
| French WER, FLEURS (Cohere's table) | 2.73 % | 4.31 % | 4.81 % |
| Architecture | FastConformer encoder + autoregressive Transformer decoder (AED) | same | transducer (TDT) |
| Languages | 14, including FR, EN, NL | same | 25 |

Whisper large-v3 is 5.01 % on the same French FLEURS table. All figures are Cohere's, not
independent and not on a phone.

Other stated features: automatic or explicit language (`language=None` detects; Cohere advises
passing the language for clips under 4 s), audio over 35 s split at quiet points, word-level
timestamps, `transcript_mode="clean"` that drops fillers ("suits dictation"). Nano is described as
"suited to on-device use", without CPU speed, RAM or disk figures. Official weights are BF16
safetensors (transformers, vLLM, MLX through mlx-audio, community GGUF); **no official ONNX**.

### Why it is not a drop-in replacement

1. **No sherpa-onnx export of Transcribe 2 yet.** sherpa-onnx supports the previous
   `cohere-transcribe-03-2026` (2B) since 1.12.39, as an offline model that needs a language code
   per decode. Transcribe 2 changes the encoder (rotary embeddings, QK normalization, SwiGLU), so a
   new export is needed, and possibly a sherpa-onnx newer than 2.0.1.
2. **Only Nano fits a phone.** The 2B model is too large for the Pixel's RAM and speed budget.
3. **Hallucination risk.** An attention decoder, like Whisper's, can invent text on silence or noise
   and is slower per token on a CPU than a transducer. This touches the "no invented transcript"
   invariant and must be measured, not assumed.
4. **Language handling.** Parakeet recognizes FR and EN without a setting. With sherpa-onnx's language
   code per decode, mixed FR/EN dictation needs a language choice or detection, to be measured.
5. **No CPU or phone figures** from Cohere: decode time, real-time factor and peak RAM are unknown.
6. **Segment length is compatible**: VAD segments of at most 20 s are below the 35 s split.

### What would make it worth it

- Slightly better French than Parakeet with a smaller model.
- Dutch coverage, matching the FR/EN then NL goal of the meeting mode ([mvp.md](mvp.md)).
- Apache 2.0 weights.

### Next steps (when an export exists)

1. Wait for a sherpa-onnx export of **Transcribe 2 Nano** (or a verified ONNX export it can load);
   record its license, sizes and SHA-256 per file, as for Parakeet ([licences.md](licences.md)).
2. Host replay on Linux with the protocol of [architecture.md](architecture.md#users-words-v039):
   FR/EN samples and the 5 minutes of French speech, same VAD settings. Compare with Parakeet: lost
   words, invented words (silence and noise samples included), decode time, peak RAM, FR/EN mixing.
3. If better on the host: maintainer decision, then a Pixel session (decode time, RAM, heat) before any
   release. Keep Parakeet as the default until the phone confirms.

### Sources

- [Cohere blog: Transcribe 2](https://cohere.com/blog/transcribe-2)
- [Model card: cohere-transcribe-2.0](https://huggingface.co/CohereLabs/cohere-transcribe-2.0)
- [Model card: cohere-transcribe-2.0-nano](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano)
- [TechCrunch, 7 December 2026](https://techcrunch.com/2026/12/07/cohere-updates-its-open-source-transcription-model-launches-a-nano-version/)
- [Korben (English version)](https://korben.info/en/cohere-transcribe-2-14-languages-no-cloud.html)
- [sherpa-onnx: Cohere Transcribe](https://k2-fsa.github.io/sherpa/onnx/cohere_transcribe/huggingface-space.html)
- [sherpa_onnx changelog (1.12.39)](https://pub.dev/packages/sherpa_onnx/changelog)
