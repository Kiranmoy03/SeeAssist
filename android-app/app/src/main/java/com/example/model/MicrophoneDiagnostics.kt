package com.example.model

/**
 * Real-time diagnostic telemetry for Hands-Free microphone capture and Sherpa ONNX decoder.
 *
 * All metrics are calculated purely in-memory from incoming PCM buffers for live health
 * monitoring, earbud input diagnostics, and real-device source comparisons.
 * No raw audio is recorded or persisted.
 */
data class MicrophoneDiagnostics(
    /** Product name and type of currently routed hardware microphone device. */
    val activeDeviceName: String = "None",

    /** AudioDeviceInfo type constant (e.g. TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET, TYPE_BUILTIN_MIC). */
    val activeDeviceType: Int = 0,

    /** Whether AudioRecord is currently in RECORDSTATE_RECORDING. */
    val isRecording: Boolean = false,

    /** Root-mean-square amplitude of the latest PCM 16-bit buffer (0 to 32767). */
    val inputLevelRms: Int = 0,

    /** Decibels full scale: 20 * log10(rms / 32768.0). Typically -70 dBFS (quiet) to -10 dBFS (loud). */
    val inputLevelDb: Float = -100f,

    /** Peak absolute amplitude in latest buffer (0 to 32767). */
    val peakLevel: Int = 0,

    /** Normalized level for UI progress meter (0.0f to 1.0f). */
    val normalizedLevel: Float = 0f,

    /** Seconds elapsed since the last positive (>0 bytes) PCM audio buffer was received. */
    val secondsSinceLastRead: Float = 0f,

    /** Whether the Sherpa ONNX OnlineStream and KeywordSpotter are active and processing frames. */
    val isDecoderActive: Boolean = false,

    /** Human-readable string or timestamp of the most recent wake-word detection. */
    val lastWakeWordDetectedText: String = "None yet",

    /** Epoch timestamp of the most recent wake-word detection (0 if none). */
    val lastWakeWordTimestamp: Long = 0L,

    /** Whether a capture stall has been detected (>2.5s without positive audio reads). */
    val isStalled: Boolean = false,

    /** Whether bounded automatic recovery is currently in progress. */
    val isRecovering: Boolean = false,

    /** Number of automatic recovery attempts executed in the current session. */
    val recoveryCount: Int = 0,

    /** Diagnostic description of why recovery was initiated, if any. */
    val recoveryReason: String? = null,

    /** Most recent audio recording or decoder error message, if any. */
    val lastError: String? = null,

    /** Configured AudioSource label (e.g. "VOICE_COMMUNICATION" or "VOICE_RECOGNITION"). */
    val audioSourceLabel: String = "VOICE_COMMUNICATION",

    /** Active AudioSourceMode enum instance. */
    val audioSourceMode: AudioSourceMode = AudioSourceMode.VOICE_COMMUNICATION,

    /** Actual hardware or resampled input sample rate in Hz (expected 16000 Hz). */
    val actualSampleRate: Int = 16000,

    /** Unique monotonic identifier of the active AudioRecord recording session. */
    val currentSessionId: Long = 0L,

    /** Specific error from the Sherpa ONNX decoder, if any. */
    val lastDecoderError: String? = null,

    /** Total count of non-positive / error read returns from AudioRecord. */
    val totalAudioErrors: Long = 0L,

    /** Whether human speech activity is detected in the current buffer (RMS >= 180). */
    val isSpeechDetected: Boolean = false,

    /** Total count of positive PCM buffers processed in this session. */
    val totalBufferReads: Long = 0L,

    /** Total wake-word test attempts entered in the controlled test area. */
    val testAttemptsCount: Int = 0,

    /** Total wake-word test successes registered in the controlled test area. */
    val testSuccessCount: Int = 0,

    /** Wake-word detection success rate percentage (0.0f to 100.0f). */
    val testDetectionRate: Float = 0f
)
