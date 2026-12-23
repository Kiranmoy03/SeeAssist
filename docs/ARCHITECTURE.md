# Architecture

```text
ESP32-CAM -- local Wi-Fi --> Android app
                              |
                  ┌───────────┴──────────────┐
                  |                          |
                 Ask mode             Navigation mode
          Voice or typed question      Repeated frames
          Best of five frames          YOLO26n / LiteRT
          Local LFM2.5-VL-3B           Camera-relative objects
          (or development backend)
                  |                          |
                  └───────────┬──────────────┘
                              |
                   Android TTS / Bluetooth
```

The ESP32-CAM supplies images; the phone handles frame selection, microphone/voice input, model inference and spoken responses. Local multimodal inference uses the native llama.cpp runtime with an imported GGUF and vision projector. Separate YOLO object detection supplies left, centre and right observations. The optional development backend supports question answering, OCR and object detection; local OCR is not verified.

The source implementation has passed private debug build and unit tests, but standalone public build, complete offline operation and safety/reliability on a physical phone remain to be validated. Camera-relative detections do not establish safe routes or distances.

See [Android setup](../android-app/docs/ON_DEVICE_AI.md).
