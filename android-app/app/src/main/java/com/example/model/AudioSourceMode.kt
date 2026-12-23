package com.example.model

import android.media.MediaRecorder

/**
 * Diagnostic-selectable audio recording sources for Bluetooth wake-word evaluation.
 *
 * VOICE_COMMUNICATION: Includes hardware Acoustic Echo Cancellation (AEC),
 * Noise Suppression (NS), and AGC. On Bluetooth SCO, this profile can sometimes
 * apply aggressive low-pass filtering or noise gates.
 *
 * VOICE_RECOGNITION: Configures the microphone for speech recognition capture.
 * Often provides cleaner, full-frequency voice harmonics for on-device ASR/KWS
 * without aggressive telephony speech compression.
 */
enum class AudioSourceMode(
    val sourceInt: Int,
    val label: String,
    val shortName: String,
    val description: String
) {
    VOICE_COMMUNICATION(
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        "VOICE_COMMUNICATION",
        "Communication",
        "Standard telephony with AEC/NS"
    ),
    VOICE_RECOGNITION(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        "VOICE_RECOGNITION",
        "Recognition",
        "Tuned for ASR & voice harmonics"
    );

    companion object {
        fun fromLabel(label: String?): AudioSourceMode {
            return values().firstOrNull { it.label.equals(label, ignoreCase = true) }
                ?: VOICE_COMMUNICATION
        }
    }
}
