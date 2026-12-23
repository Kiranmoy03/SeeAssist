# SeeAssist — Fully offline Android target

**Target device:** Realme 12+ 5G, 8 GB physical RAM, 256 GB storage; the optional 8 GB virtual RAM is not extra physical memory.

## Both models must run on the phone

1. **Assistant Mode:** the user's **fine-tuned** `LiquidAI/LFM2.5-VL-3B` (base + SeeAssist LoRA), answering camera questions and describing scenes.
2. **Navigation Mode:** separately deploy YOLO object detection to monitor repeated ESP32-CAM frames and speak conservative camera-relative observations. YOLO is **not** the VQA model.
3. OCR, speech recognition and speech synthesis should ultimately work offline too. The glasses and phone still communicate over **local Wi-Fi**, without internet.

The Android implementation now includes native on-device VQA and separate local YOLO detection; the development Gradio backend is an alternative. Do not silently fall back to cloud in a mode labeled Offline.

## Build Android

Use Java 21, Gradle 9.3.1, Android SDK 36 with the project-required minor API level, Android NDK 27.2.12479018, and CMake 3.22.1. Run these commands from `android-app/`:

```bash
git clone --filter=blob:none https://github.com/ggml-org/llama.cpp.git app/src/main/cpp/llama.cpp
git -C app/src/main/cpp/llama.cpp checkout 08c00f2becc85024ef5cb4d705e402bf9a65b0a0
```

On Windows run `powershell -ExecutionPolicy Bypass -File .\scripts\setup-android-deps.ps1` to fetch and verify the Gradle wrapper and sherpa-onnx AAR. On other platforms, install Gradle 9.3.1 and obtain the official sherpa-onnx 1.13.8 AAR at [the release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.8), placing it at `app/libs/sherpa-onnx-1.13.8.aar`. Expected SHA-256: `633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96`.

Create a local, empty `.env.example` if the secrets plugin requires it. Do not include credentials. Use `gradle --no-daemon :app:assembleDebug :app:testDebugUnitTest` (or the equivalent Gradle wrapper command). Private CI passed these debug build/unit test steps; the public source-only export has not been separately built.

## Model setup

- Use the fine-tuned adapter with the matching base model; [export script](../scripts/export-finetuned-vqa.py) merges the adapter. Conversion to GGUF and a matching vision projector is a separate step.
- The project generated Q4_K_M language weights (about 1.67 GB) and F16 vision projector (about 854 MB). Import `SeeAssist-LFM25-Q4_K_M.gguf` and `SeeAssist-mmproj-F16.gguf` through the app.
- Export a compatible 320x320 YOLO26n TFLite model as `yolo26n.tflite` and import through Navigation mode.
- Restore the full-precision encoder, decoder and joiner ONNX files for the sherpa-onnx Zipformer GigaSpeech 3.3M model in `app/src/main/assets/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/`. The [model attribution and configuration](../app/src/main/assets/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/README.md) are included, but the model binaries are not.

The original Kaggle conversion passed a one-image multimodal smoke test. On-phone speed, RAM, thermal behavior, offline speech and accessibility require independent real-device testing.

## Safety

Object observations are camera-relative, not guaranteed safe walking directions. Do not rely on this prototype for obstacle avoidance, road crossing or safety-critical decisions.
