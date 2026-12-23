# Project status

Updated: 23 December 2026

## Tested in the initial prototype
Earlier prototype testing recorded:
- ESP32-CAM camera capture and Android communication
- Discarding two stale frames, collecting five new frames and selecting a better image
- Voice/typed question input, backend routing to VQA/OCR/detection and spoken answers
- Bluetooth earbud audio path during initial tests

These are development observations, not formal performance or accessibility validation.

## Latest Android implementation
- Local multimodal question answering through an imported GGUF model and vision projector (llama.cpp/JNI)
- Separate local YOLO26n/TFLite camera-relative object observations
- Hands-free service, model import, wake-word detection, microphone diagnostics and Bluetooth audio
- Private Android CI passed the debug build and unit tests; a clean public build and reliable end-to-end real-device operation remain unverified.

## Not completed / not verified
- End-to-end testing of the latest Android build on a real phone
- Reliable wake word and screen-off/background behavior
- Navigation / obstacle warning accuracy and safety
- Final portable power system and glasses mounting
- Full offline operation on the target phone, including speech services
- Reproducible builds from this GitHub repository

## Current repository gap
The Kotlin Android source is included in [`android-app/`](../android-app/). The ESP32 firmware sketch, Python receiver and Colab notebook still need to be exported and added. The wrapper launchers and checksum-verified dependency setup script are present, but the wrapper JAR and sherpa-onnx AAR are downloaded locally. A clean build of the public repository remains unverified; see [setup guide](../android-app/docs/ON_DEVICE_AI.md). Test those files and remove credentials before committing.

## Next checkpoint
Restore Android build dependencies, provide reproducible setup instructions, then reproduce the test on a phone connected to the ESP32-CAM. Record pass/fail results and known limitations.
