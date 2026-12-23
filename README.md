# SeeAssist

**An ESP32-CAM and Android-based visual assistance prototype**

SeeAssist is a student project exploring how a small camera, an Android phone and AI models can work together to answer spoken questions about nearby objects, printed text and surroundings.

The goal is a hands-free, low-cost prototype. It is still in development and is **not a replacement for a mobility aid or other safety equipment**.

## How it works

```text
ESP32-CAM (OV2640)
       |
       | Wi-Fi image capture
       v
Android phone
  - clears two buffered frames
  - captures five fresh frames and selects one
  - collects a question (voice or text)
       |
       | image + question
       v
Local Android inference (imported models)
  - Ask mode: fine-tuned LFM2.5-VL-3B via llama.cpp
  - Navigation mode: YOLO26n / LiteRT object observations
  - Optional development backend: Colab / Gradio
       |
       | response
       v
Android TextToSpeech -> phone speaker or Bluetooth earbud
```

The Colab service currently uses:
- **LFM2.5-VL-3B** for visual question answering and scene understanding
- **YOLO26n** for object detection
- **PaddleOCR PP-OCRv6 Small** for reading text

The Android application uses Kotlin and Android speech/audio APIs. The hardware camera is an AI-Thinker ESP32-CAM with an OV2640 sensor.

## Progress

**Verified in earlier prototype tests:** ESP32-CAM image capture, Android-to-camera communication, multi-frame image selection, spoken/typed questions, AI responses and spoken playback. See [prototype test notes](docs/PROTOTYPE_TESTS.md).

**Latest Android update:** hands-free and wake-word code, native on-device question answering, a separate local YOLO navigation mode, model import and audio handling. Private Android CI passed the debug build and unit tests. Comprehensive real-device reliability testing remains pending.

**Not yet validated as an assistive feature:** navigation and obstacle alerts, extended wearable battery operation, and real-world reliability testing.

For a more current breakdown, see [Project status](docs/PROJECT_STATUS.md), [Architecture](docs/ARCHITECTURE.md), and [VQA evaluation results and confusion-matrix explanation](docs/EVALUATION.md).

## Repository layout

```text
android-app/   Kotlin Android app source, tests and Gradle configuration
esp32-cam/     ESP32-CAM firmware notes; sketch upload pending
receiver/      Desktop receiver notes; script upload pending
colab/         Model/backend notes; notebook upload pending
docs/          Test notes, architecture and project status
```

**Android source:** The Kotlin app now lives in [`android-app/`](android-app/). Development continues in the private `seeassist-app` repository; this source-only snapshot includes the latest reviewed Android update. The ESP32 sketch, Python receiver and Colab notebook still need to be added. A fresh build of this public export remains unverified. See the [native runtime and model setup guide](android-app/docs/ON_DEVICE_AI.md). The Gradle launcher scripts are present; the wrapper JAR and sherpa-onnx AAR can be downloaded using the [checksum-verified Windows setup script](android-app/scripts/setup-android-deps.ps1).

## Next steps

1. Run the verified Android dependency setup, then confirm a clean build from a fresh clone.
2. Add the ESP32-CAM sketch, receiver script and runnable Colab notebook.
3. Improve and test wake-word detection, hands-free audio and phone background behavior.
4. Test on the actual hardware, then document results, limitations and setup steps.
5. Add a short demonstration and photos of the assembled prototype when ready.

## Privacy and safety

- Never commit Wi-Fi credentials, API keys, access tokens, keystores or personal camera captures.
- The development backend may send images to a temporary Colab runtime; avoid capturing sensitive information.
- Answers can be inaccurate or delayed. Do not rely on this prototype for road crossing, obstacle avoidance or other safety-critical decisions.

This project is being built and tested incrementally. Unfinished parts are noted instead of being presented as completed features.
