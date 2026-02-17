# Gemma Talk Offline

A fully offline, on-device conversational AI Android app. Speak to it, it understands you, thinks, and talks back — all without internet.

## How It Works

The app runs a three-stage pipeline entirely on-device:

```
[You speak] → Whisper STT → [Text] → Gemma 3n LLM → [Response text] → Android TTS → [You hear]
```

### Pipeline Stages

**Stage 1 — Voice Recording (Recorder.kt)**

When you press and hold the mic button, the app records audio from the microphone at 16kHz, 16-bit PCM mono. When you release, it saves a temporary WAV file and immediately moves to Stage 2. The WAV file is deleted right after transcription to keep storage clean.

**Stage 2 — Speech-to-Text (WhisperEngine.kt + native C++)**

The recorded WAV is fed into a quantized Whisper Tiny English model (`whisper_tiny_en_14.tflite`) running via TensorFlow Lite. The mel spectrogram computation happens in native C++ (via JNI) for performance, and the TFLite interpreter runs the encoder-decoder to produce text. This typically takes 1–3 seconds.

**Stage 3 — Language Model Inference (GemmaModelHelper.kt)**

The transcribed text is sent to Gemma 3n E2B, a 2-billion-parameter (effective) multimodal model from Google, running on-device via the LiteRT-LM runtime. The model streams tokens back one at a time. The LiteRT-LM `Conversation` object manages chat history, prompt formatting (Gemma's `<start_of_turn>` template), and KV cache internally — no manual template handling needed.

**Stage 4 — Text-to-Speech with Batch Streaming (JetsonViewModel.kt)**

Instead of waiting for the full response before speaking, the app uses **batch TTS**: as tokens stream in, they accumulate in a buffer. When a sentence boundary (`.` `?` `!` `\n`) is detected or the buffer hits 10+ words, that chunk is immediately sent to Android's TTS engine (`TextToSpeech.QUEUE_ADD`). This means the app starts talking within a few seconds of the model beginning to generate, rather than waiting for the entire response.

**Multimodal / Image Input (CameraBottomSheet + GemmaModelHelper)**

You can tap the camera icon to capture a photo. The image becomes a "pending attachment." When you next speak, both the image and your spoken text are sent together to Gemma 3n using `Content.ImageFile` + `Content.Text`. The model can then describe, analyze, or answer questions about the image.

---

## Project Structure

```
java/com/example/jetsonapp/
├── MainActivity.kt              # Entry point, sets up Compose + Hilt
├── JetsonApplication.kt         # Hilt application class
├── JetsonViewModel.kt           # Main ViewModel — orchestrates the full pipeline
├── chat/
│   ├── ChatMessage.kt           # Data class for UI chat messages + inference stats
│   └── GemmaModelHelper.kt      # LiteRT-LM engine management (init, inference, reset)
├── composables/
│   └── MainScreen.kt            # Compose UI — chat bubbles, mic button, camera, stats
├── recorder/
│   └── Recorder.kt              # Audio recording to WAV file
├── whisperengine/
│   ├── IWhisperEngine.kt        # Whisper interface
│   └── WhisperEngine.kt         # TFLite Whisper implementation + JNI native calls
└── utils/
    ├── CameraUtil.kt            # Camera helpers (front camera check, temp URI)
    ├── WaveUtil.kt              # WAV file read/write utilities
    └── WhisperUtil.kt           # Mel spectrogram, FFT, vocab/filter loading

assets/
├── whisper_tiny_en_14.tflite              # Whisper Tiny English STT model
└── filters_vocab_en.bin                   # Whisper vocabulary + mel filters

Device storage (pushed via adb):
└── /data/local/tmp/llm/
    └── gemma-3n-E2B-it-int4.litertlm     # Gemma 3n E2B quantized model
```

---

## Configuration Guide

### Making the model talk less or more

All the knobs that control response length and style are in two files.

#### 1. Sampler Parameters — `GemmaModelHelper.kt`

These are in the companion/constants section near the top:

```kotlin
private const val DEFAULT_MAX_TOKENS = 4096   // Max tokens the model can generate
private const val DEFAULT_TEMPERATURE = 0.7    // Randomness (0.0 = deterministic, 1.0+ = creative)
private const val DEFAULT_TOP_K = 40           // Consider top K tokens at each step
private const val DEFAULT_TOP_P = 0.95         // Nucleus sampling threshold
```

**To make responses shorter:**
- Lower `DEFAULT_MAX_TOKENS` to `256` or `512` — the model will be forced to stop after that many tokens
- Lower `DEFAULT_TEMPERATURE` to `0.3`–`0.5` — less creative, more focused, tends to be more concise
- Lower `DEFAULT_TOP_K` to `10`–`20` — restricts vocabulary choices, generally shorter outputs

**To make responses longer / more detailed:**
- Raise `DEFAULT_MAX_TOKENS` to `2048` or `4096`
- Raise `DEFAULT_TEMPERATURE` to `0.8`–`1.0`
- Raise `DEFAULT_TOP_K` to `50`–`100`

**Recommended presets:**

| Style | MAX_TOKENS | TEMPERATURE | TOP_K | TOP_P |
|-------|-----------|-------------|-------|-------|
| Quick & concise | 256 | 0.3 | 15 | 0.9 |
| Balanced (default) | 4096 | 0.7 | 40 | 0.95 |
| Detailed & creative | 4096 | 0.9 | 64 | 0.95 |

#### 2. Batch TTS Word Threshold — `JetsonViewModel.kt`

In the `processRecording()` method, find this line:

```kotlin
if (hasSentenceEnd || wordCount >= 10) {
```

- Change `10` to a **lower** number (e.g., `5`) to start speaking sooner with smaller chunks
- Change `10` to a **higher** number (e.g., `20`) for more natural-sounding longer phrases

#### 3. Model Path — `JetsonViewModel.kt`

```kotlin
companion object {
    private const val WHISPER_MODEL_PATH = "whisper_tiny_en_14.tflite"
    private const val VOCAB_PATH = "filters_vocab_en.bin"
    private const val GEMMA_MODEL_PATH = "/data/local/tmp/llm/gemma-3n-E2B-it-int4.litertlm"
    private const val RECORDING_FILE_WAV = "recording.wav"
}
```

- `GEMMA_MODEL_PATH` — Change this if you move the model or swap to a different variant (e.g., E4B)
- `WHISPER_MODEL_PATH` — Points to assets. Change if using a different Whisper model
- To load from assets instead of device storage, change `fromAssets = false` to `true` in `initializeGemmaModel()` in the ViewModel

#### 4. LiteRT-LM Backend — `GemmaModelHelper.kt`

```kotlin
val engineConfig = EngineConfig(
    modelPath = resolvedPath,
    backend = Backend.CPU,           // Main LLM backend
    visionBackend = Backend.GPU,     // Image processing backend
    maxNumTokens = DEFAULT_MAX_TOKENS,
    cacheDir = cacheDir
)
```

- `backend` — Use `Backend.CPU` for maximum compatibility. `Backend.GPU` is faster on supported devices but may crash on some. Try GPU if your device supports it.
- `visionBackend` — Must be `Backend.GPU` for Gemma 3n image processing per Google's docs. Change to `Backend.CPU` only if GPU isn't available (image features won't work well).
- If you don't need image support, you can remove `visionBackend` entirely to save memory.

---

## Inference Stats

Below each model response, the app shows:

- **TTFT** — Time To First Token: milliseconds from when inference started to when the first token was generated. Lower is better. Typical: 500ms–3000ms depending on device and prompt length.
- **Total** — Total wall-clock time for the entire response generation.
- **Tokens (t/s)** — Number of tokens generated and throughput in tokens per second. On CPU, expect 4–10 t/s. On GPU, 20–50 t/s.

---

## Model Setup

### Gemma 3n E2B

1. Download `gemma-3n-E2B-it-int4.litertlm` from [HuggingFace](https://huggingface.co/google/gemma-3n-E2B-it-litert-lm)
    - **Important**: Do NOT use the `-Web` variant. That's for browser/WebGPU only.
2. Push to device:
   ```bash
   adb shell mkdir -p /data/local/tmp/llm/
   adb push gemma-3n-E2B-it-int4.litertlm /data/local/tmp/llm/
   ```
3. Verify:
   ```bash
   adb shell ls -la /data/local/tmp/llm/
   ```
   The file should be ~1.5–2 GB.

### Whisper STT

The Whisper model (`whisper_tiny_en_14.tflite`) and vocab file (`filters_vocab_en.bin`) are bundled in the `assets/` folder. No setup needed.

---

## Dependencies

```kotlin
// LiteRT-LM for Gemma 3n
implementation("com.google.ai.edge.litertlm:litertlm-android:0.9.0-alpha02")

// TensorFlow Lite for Whisper STT
implementation(libs.tensorflow.lite)
implementation(libs.tensorflow.lite.support)

// CameraX for image capture
implementation(libs.camerax.core)
implementation(libs.camerax.camera2)
implementation(libs.camerax.lifecycle)
implementation(libs.camerax.view)

// Hilt for dependency injection
implementation(libs.hilt.android)
ksp(libs.hilt.compiler)
```

---