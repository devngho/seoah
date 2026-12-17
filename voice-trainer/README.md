# voice-trainer

Create voice samples for training a styled TTS model.

## How It Works

1. The user provides a corpus and a voice style reference.
   - Corpus could be generated from LLMs, supports Gemini in default.
2. The system generates a set of voice samples that match the provided style using large TTS models that supports natural language instructions.
   - It supports Qwen3 TTS models and OmniVoice for reference-based augmentation.
3. The user picks the best samples.
4. Using the selected samples, the system generates additional samples to augment the dataset by cloning the style of the selected samples.
5. The generated samples are then used to train a smaller, more efficient TTS model that can produce styled speech in real-time.

## Why

- We had to create realtime, styled TTS models without reference audio
- To ensure consistency of results and low latency, we can't use large models like `Qwen/Qwen3-TTS-12Hz-1.7B-VoiceDesign` directly
- We also wanted to avoid some issues such as high costs and copyright concerns

## Seoah v2: independently generated Qwen lineage

The v2 experiment does **not** use existing `audio_clone*` or `audio_design*`
folders as cloning references. The historical OmniVoice backend remains
available for legacy work; its noncommercial pretrained-weight license is not a
commercial provenance clearance for those old datasets.

`src/voice_trainer/v2.py` provides pinned Qwen design/cloning, reference/audio
hashes, incremental generation and explicit pending review. Use the separate
compatible Qwen environment and explicit device placement:

```sh
PYTHONPATH=src .venv-qwen-v2/bin/python -m voice_trainer.v2 design \
  --device cpu --output seoah_v2/design_cpu
PYTHONPATH=src .venv-qwen-v2/bin/python -m voice_trainer.v2 clone \
  --device hybrid --reference seoah_v2/design_cpu/design_00.wav \
  --corpus seoah_v2/corpus_v2.jsonl --output seoah_v2/clone_v2
```

The current experiment uses Qwen 1.7B Base; the 0.6B pilot was not selected.
Hybrid placement fits the available 8 GiB GPU by keeping audio processing and the
large text embedding on CPU. It is intentionally different from generic
`augment`/automatic offload. Manifests pin the source model revisions and actual
reference/audio hashes. Model licensing does not replace content/voice rights
or listening review.

Full training, Korean normalization, emotion/control retention, GGUF deployment
and evaluation are documented in the sibling CosyVoice checkout at
`docs/seoah-v2/README.md`. New generated data stays under `seoah_v2/`; old audio
and checkpoints are not overwritten or promoted into the new lineage.
