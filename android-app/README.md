# SeeAssist Android app

Experimental wearable-camera assistance prototype. The Android client uses Kotlin, Jetpack Compose, ESP32-CAM capture over local Wi-Fi, and spoken feedback.

## Latest implementation

- **Ask mode:** voice or typed question, selection of one of five fresh camera frames, on-device multimodal inference through llama.cpp / JNI with the imported fine-tuned LFM2.5-VL-3B GGUF and matching vision projector. The development Gradio backend remains an alternative.
- **Navigation mode:** separately imports YOLO26n LiteRT/TFLite for camera-relative object observations (left, centre, right).
- **Hands-free:** local sherpa-onnx wake-word detection, microphone diagnostics, Bluetooth audio routing and Android text-to-speech.

Private Android CI successfully built the debug APK and ran unit tests for the source update. A fresh build of this public export and full physical-phone testing have not been independently verified. This is **not** a safety-certified navigation aid.

## Build and model setup

See [on-device AI setup](docs/ON_DEVICE_AI.md) for the pinned native runtime, SDK, dependencies and model imports. The source-only public repository intentionally omits private configuration, model weights, wake-word model binaries and downloaded libraries.

Use your own ESP32-CAM and development backend addresses. Keep API keys, camera images and signing credentials out of Git. Speech recognition and TTS availability depend on device configuration; complete offline hands-free operation needs real-device validation.

See [project status](../docs/PROJECT_STATUS.md) and [architecture](../docs/ARCHITECTURE.md).
