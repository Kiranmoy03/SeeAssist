package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.audio.SpeechRecognitionManager
import com.example.audio.TextToSpeechManager
import com.example.model.AskState
import com.example.model.AudioSourceMode
import com.example.model.HandsFreePhase
import com.example.model.HandsFreeState
import com.example.model.MicrophoneDiagnostics
import com.example.model.WakeMicRouteType
import com.example.model.WakeMicStatus
import com.example.model.WakeWordState
import com.example.processor.SeeAssistQuestionProcessor
import com.example.offline.OfflineModelStore
import com.example.offline.OfflineVqaEngine
import com.example.settings.SettingsRepository
import com.example.wakeword.SherpaWakeWordDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Dedicated Foreground Service for Hands-Free background microphone listening.
 *
 * Implements reliable Bluetooth communication microphone routing:
 * - Single serialized owner (audioLifecycleMutex) for AudioRecord lifecycle
 * - Explicit monotonic recording-session identifiers to eliminate stale callbacks
 * - Clean teardown of read loops before releasing AudioRecord (preventing ERROR_INVALID_OPERATION -3)
 * - Diagnostic-selectable audio sources: VOICE_COMMUNICATION vs VOICE_RECOGNITION
 * - Re-asserts MODE_IN_COMMUNICATION and setCommunicationDevice on start, resume, and reconnect
 * - Verifies AudioRecord.routedDevice and exposes actual WakeMicStatus
 * - Retains Bluetooth route during Android SpeechRecognizer execution
 * - Dynamically recovers from device connection changes via AudioDeviceCallback
 * - Real-time PCM audio diagnostics, speech presence detection, and controlled test counters
 * - Watchdog stall detection with bounded backoff recovery
 */
class HandsFreeService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.Default + Job())
    private var recordingJob: Job? = null
    private var processingJob: Job? = null
    private var commandRestartJob: Job? = null
    private var commandRecognitionGeneration = 0L
    private var consecutiveCommandErrors = 0
    private var watchdogJob: Job? = null

    // Single serialized owner for all AudioRecord lifecycle operations
    private val audioLifecycleMutex = Mutex()

    // Explicit monotonic session tracking to invalidate stale read/recovery callbacks
    private val sessionCounter = AtomicLong(0L)
    @Volatile
    private var activeSessionId: Long = 0L

    private var audioRecord: AudioRecord? = null
    @Volatile
    private var isRecording = false
    @Volatile
    private var isHandsFreeActive = false
    @Volatile
    private var lastSuccessfulReadTimestamp: Long = 0L
    @Volatile
    private var recoveryAttemptCount: Int = 0
    @Volatile
    private var isRecovering: Boolean = false

    private var lastWakeWordDetectedText: String = "None yet"
    private var lastWakeWordTimestamp: Long = 0L
    private var totalBufferReads: Long = 0L
    private var totalAudioErrorsCount: Long = 0L
    private var lastDiagnosticsEmissionTime: Long = 0L
    private var configuredAudioSourceLabel: String = "VOICE_COMMUNICATION"

    private val wakeWordDetector = SherpaWakeWordDetector()
    private var speechRecognitionManager: SpeechRecognitionManager? = null
    private var textToSpeechManager: TextToSpeechManager? = null
    private lateinit var settingsRepository: SettingsRepository
    // Initialize models only when a hands-free question is actually asked.
    private val questionProcessor by lazy {
        SeeAssistQuestionProcessor(
            offlineModelStore = OfflineModelStore(applicationContext),
            offlineVqaEngine = OfflineVqaEngine()
        )
    }

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val hasBt = addedDevices?.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            } == true
            if (hasBt) {
                Log.i(TAG, "Bluetooth headset connected while Hands-Free is active! Re-routing audio...")
                serviceScope.launch(Dispatchers.Main) {
                    handleBluetoothDeviceConnected()
                }
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val hadBt = removedDevices?.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            } == true
            if (hadBt) {
                Log.i(TAG, "Bluetooth headset disconnected while Hands-Free is active! Falling back to phone mic...")
                serviceScope.launch(Dispatchers.Main) {
                    handleBluetoothDeviceDisconnected()
                }
            }
        }
    }

    companion object {
        private const val TAG = "HandsFreeService"
        const val ACTION_START = "com.example.service.action.START"
        const val ACTION_STOP = "com.example.service.action.STOP"
        const val ACTION_SET_AUDIO_SOURCE = "com.example.service.action.SET_AUDIO_SOURCE"
        const val EXTRA_AUDIO_SOURCE = "com.example.service.extra.AUDIO_SOURCE"

        private const val NOTIFICATION_CHANNEL_ID = "seeassist_hands_free_channel"
        private const val NOTIFICATION_ID = 1001

        // Audio specifications for wake-word compatibility
        const val SAMPLE_RATE_HZ = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        private val _handsFreeState = MutableStateFlow(HandsFreeState.OFF)
        val handsFreeState: StateFlow<HandsFreeState> = _handsFreeState.asStateFlow()

        private val _handsFreePhase = MutableStateFlow(HandsFreePhase.LISTENING_FOR_WAKE_WORD)
        val handsFreePhase: StateFlow<HandsFreePhase> = _handsFreePhase.asStateFlow()

        private val _errorMessage = MutableStateFlow<String?>(null)
        val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

        private val _wakeWordState = MutableStateFlow(WakeWordState.NONE)
        val wakeWordState: StateFlow<WakeWordState> = _wakeWordState.asStateFlow()

        private val _wakeWordDetectedPhrase = MutableStateFlow<String?>(null)
        val wakeWordDetectedPhrase: StateFlow<String?> = _wakeWordDetectedPhrase.asStateFlow()

        private val _latestAskState = MutableStateFlow<AskState?>(null)
        val latestAskState: StateFlow<AskState?> = _latestAskState.asStateFlow()

        private val _wakeMicStatus = MutableStateFlow(WakeMicStatus())
        val wakeMicStatus: StateFlow<WakeMicStatus> = _wakeMicStatus.asStateFlow()

        private val _diagnostics = MutableStateFlow(MicrophoneDiagnostics())
        val diagnostics: StateFlow<MicrophoneDiagnostics> = _diagnostics.asStateFlow()

        private val _selectedAudioSourceMode = MutableStateFlow(AudioSourceMode.VOICE_COMMUNICATION)
        val selectedAudioSourceMode: StateFlow<AudioSourceMode> = _selectedAudioSourceMode.asStateFlow()

        private val _testAttempts = MutableStateFlow(0)
        val testAttempts: StateFlow<Int> = _testAttempts.asStateFlow()

        private val _testSuccesses = MutableStateFlow(0)
        val testSuccesses: StateFlow<Int> = _testSuccesses.asStateFlow()

        const val MAX_RECOVERY_ATTEMPTS = 3
        const val STALL_THRESHOLD_MS = 2500L

        fun start(context: Context) {
            val intent = Intent(context, HandsFreeService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, HandsFreeService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setAudioSourceMode(context: Context, mode: AudioSourceMode) {
            _selectedAudioSourceMode.value = mode
            val intent = Intent(context, HandsFreeService::class.java).apply {
                action = ACTION_SET_AUDIO_SOURCE
                putExtra(EXTRA_AUDIO_SOURCE, mode.label)
            }
            context.startService(intent)
        }

        fun recordTestAttempt(increment: Boolean = true) {
            if (increment) {
                _testAttempts.value++
            } else {
                if (_testAttempts.value > 0) _testAttempts.value--
            }
            syncTestStatsToDiagnostics()
        }

        fun resetTestStats() {
            _testAttempts.value = 0
            _testSuccesses.value = 0
            syncTestStatsToDiagnostics()
        }

        private fun syncTestStatsToDiagnostics() {
            val attempts = _testAttempts.value
            val successes = _testSuccesses.value
            val rate = if (attempts > 0) (successes.toFloat() / attempts * 100f).coerceIn(0f, 100f) else 0f
            _diagnostics.update { current ->
                current.copy(
                    testAttemptsCount = attempts,
                    testSuccessCount = successes,
                    testDetectionRate = rate
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        previousAudioMode = audioManager.mode
        settingsRepository = SettingsRepository(applicationContext)
        textToSpeechManager = TextToSpeechManager(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Stop action received in onStartCommand")
                stopHandsFreeListening()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                Log.i(TAG, "Start action received in onStartCommand")
                startHandsFreeListening()
            }
            ACTION_SET_AUDIO_SOURCE -> {
                val label = intent.getStringExtra(EXTRA_AUDIO_SOURCE)
                val mode = AudioSourceMode.fromLabel(label)
                handleSetAudioSourceMode(mode)
            }
            else -> {
                if (_handsFreeState.value == HandsFreeState.OFF) {
                    startHandsFreeListening()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleSetAudioSourceMode(mode: AudioSourceMode) {
        Log.i(TAG, "Setting audio source mode to ${mode.label}")
        _selectedAudioSourceMode.value = mode
        _diagnostics.update { current ->
            current.copy(
                audioSourceMode = mode,
                audioSourceLabel = mode.label
            )
        }

        if (isHandsFreeActive && _handsFreePhase.value == HandsFreePhase.LISTENING_FOR_WAKE_WORD) {
            serviceScope.launch {
                audioLifecycleMutex.withLock {
                    if (!isHandsFreeActive) return@withLock
                    Log.i(TAG, "Recreating AudioRecord session for requested source mode: ${mode.label}")
                    val recordReady = createAndStartAudioSessionInternal(isResume = true)
                    if (recordReady) {
                        wakeWordDetector.resetStream()
                        lastSuccessfulReadTimestamp = System.currentTimeMillis()
                        isRecording = true
                        startAudioReadLoop(activeSessionId)
                        startWatchdog(activeSessionId)
                    }
                }
            }
        }
    }

    private fun startHandsFreeListening() {
        // No Sherpa wake-word check, no second user action and no competing AudioRecord.
        // Android's on-device SpeechRecognizer owns the microphone until a question ends.
        if (isHandsFreeActive || _handsFreeState.value == HandsFreeState.STARTING) return
        _handsFreeState.value = HandsFreeState.STARTING
        _errorMessage.value = null

        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED) {
            _errorMessage.value = "Microphone permission is required."
            _handsFreeState.value = HandsFreeState.ERROR
            stopSelf()
            return
        }

        try {
            val notification = buildForegroundNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: Exception) {
            _errorMessage.value = "Cannot start microphone foreground service: ${error.message}"
            _handsFreeState.value = HandsFreeState.ERROR
            stopSelf()
            return
        }

        try {
            audioManager.registerAudioDeviceCallback(
                audioDeviceCallback, Handler(Looper.getMainLooper())
            )
        } catch (error: Exception) {
            Log.w(TAG, "Cannot register Bluetooth callback: ${error.message}")
        }

        isHandsFreeActive = true
        isRecording = false
        consecutiveCommandErrors = 0
        _latestAskState.value = AskState.Idle
        _wakeWordState.value = WakeWordState.NONE
        _wakeWordDetectedPhrase.value = null
        _handsFreeState.value = HandsFreeState.LISTENING
        _handsFreePhase.value = HandsFreePhase.LISTENING_FOR_COMMAND
        _diagnostics.value = MicrophoneDiagnostics()

        // Prepare the offline LFM2.5 engine while the user is speaking, not after
        // the ESP32 has already captured five images. Do not block the microphone.
        serviceScope.launch(Dispatchers.Default) {
            val store = OfflineModelStore(applicationContext)
            if (store.isInstalled(OfflineModelStore.Component.LANGUAGE) &&
                store.isInstalled(OfflineModelStore.Component.VISION)) {
                OfflineVqaEngine().prewarm(
                    store.installedFile(OfflineModelStore.Component.LANGUAGE).absolutePath,
                    store.installedFile(OfflineModelStore.Component.VISION).absolutePath
                )
            }
        }

        // startListening()/destroy() must run on Android's main thread.
        serviceScope.launch(Dispatchers.Main) {
            if (!isHandsFreeActive) return@launch
            setupCommunicationAudioRoute()
            startCommandRecognition()
        }
    }

    /**
     * Inspects available communication devices and requests Bluetooth communication routing.
     * Does NOT treat TYPE_BLUETOOTH_A2DP as a communication microphone.
     */
    private fun setupCommunicationAudioRoute(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val commDevices = audioManager.availableCommunicationDevices
                val btCommDevice = commDevices.firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }

                if (btCommDevice != null) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    val success = audioManager.setCommunicationDevice(btCommDevice)
                    Log.i(
                        TAG,
                        "Bluetooth communication route requested: ${btCommDevice.productName} (type: ${btCommDevice.type})\nsetCommunicationDevice result: $success"
                    )
                    return if (success) btCommDevice else null
                } else {
                    Log.i(TAG, "No Bluetooth communication device found in availableCommunicationDevices (total: ${commDevices.size})")
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error asserting setCommunicationDevice: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (audioManager.isBluetoothScoAvailableOffCall) {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    Log.i(TAG, "Legacy Bluetooth SCO started. isBluetoothScoOn: ${audioManager.isBluetoothScoOn}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error starting legacy Bluetooth SCO: ${e.message}")
            }
        }
        return null
    }

    /**
     * Finds an actual Bluetooth microphone input device from GET_DEVICES_INPUTS.
     */
    private fun findBluetoothInputDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                return inputDevices.firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error querying GET_DEVICES_INPUTS: ${e.message}")
            }
        }
        return null
    }

    /**
     * Safely stops the active AudioRecord and waits for its read loop to finish
     * before releasing the native AudioRecord object.
     * Must be called under audioLifecycleMutex.
     */
    private suspend fun stopAudioSessionInternal() {
        isRecording = false
        val job = recordingJob
        recordingJob = null
        job?.cancel()

        // Wait up to 450ms for the background AudioRecord.read() to unblock and exit
        try {
            withTimeoutOrNull(450) {
                job?.join()
            }
        } catch (_: Throwable) {}

        try {
            if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                audioRecord?.stop()
            }
            audioRecord?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping/releasing AudioRecord: ${t.message}")
        }
        audioRecord = null
    }

    /**
     * Creates and starts AudioRecord, preferring the selected AudioSourceMode and Bluetooth device.
     * Must be called under audioLifecycleMutex.
     */
    private suspend fun createAndStartAudioSessionInternal(isResume: Boolean): Boolean {
        Log.i(TAG, "Configuring AudioRecord session (isResume=$isResume, Source=${_selectedAudioSourceMode.value.label})")

        // 1. Assert communication routing
        setupCommunicationAudioRoute()
        val btInput = findBluetoothInputDevice()

        // 2. Buffer size calculation
        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBufferSize <= 0) {
            val err = "Invalid AudioRecord minBufferSize for 16kHz Mono PCM 16-bit: $minBufferSize"
            Log.e(TAG, err)
            _errorMessage.value = err
            _handsFreeState.value = HandsFreeState.ERROR
            return false
        }
        val bufferSize = max(minBufferSize * 2, SAMPLE_RATE_HZ * 2 / 5)

        // 3. Make sure any previous session is completely stopped and exited
        stopAudioSessionInternal()

        // 4. Increment session counter
        val sessionId = sessionCounter.incrementAndGet()
        activeSessionId = sessionId

        val targetSourceMode = _selectedAudioSourceMode.value

        val (record, sourceLabel) = try {
            AudioRecord(
                targetSourceMode.sourceInt,
                SAMPLE_RATE_HZ,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            ) to targetSourceMode.label
        } catch (e: Exception) {
            Log.w(TAG, "${targetSourceMode.label} initialization failed: ${e.message}. Trying alternate source...")
            val altSource = if (targetSourceMode == AudioSourceMode.VOICE_COMMUNICATION) {
                AudioSourceMode.VOICE_RECOGNITION
            } else {
                AudioSourceMode.VOICE_COMMUNICATION
            }
            try {
                AudioRecord(
                    altSource.sourceInt,
                    SAMPLE_RATE_HZ,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
                ) to altSource.label
            } catch (e2: Exception) {
                Log.w(TAG, "Alternate source failed: ${e2.message}. Falling back to standard MIC...")
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE_HZ,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
                ) to "MIC"
            }
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            val fallback = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE_HZ,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
            if (fallback.state != AudioRecord.STATE_INITIALIZED) {
                fallback.release()
                val err = "AudioRecord failed to initialize at 16000 Hz Mono PCM 16-bit (Session #$sessionId)"
                Log.e(TAG, err)
                _errorMessage.value = err
                _handsFreeState.value = HandsFreeState.ERROR
                return false
            }
            audioRecord = fallback
            configuredAudioSourceLabel = "MIC (fallback)"
        } else {
            audioRecord = record
            configuredAudioSourceLabel = sourceLabel
        }

        val activeRecord = audioRecord!!

        // 5. Apply setPreferredDevice if Bluetooth input device is available
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && btInput != null) {
            val prefResult = activeRecord.setPreferredDevice(btInput)
            Log.i(
                TAG,
                "Preferred wake microphone (Session #$sessionId):\nname=${btInput.productName}\ntype=${btInput.type}\nsetPreferredDevice=$prefResult"
            )
        } else {
            Log.i(TAG, "No Bluetooth input device found for setPreferredDevice; using system communication default")
        }

        // 6. Attach routing changed listener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            activeRecord.addOnRoutingChangedListener({ rec ->
                if (activeSessionId == sessionId) {
                    updateActualWakeMicrophone(rec.routedDevice)
                }
            }, Handler(Looper.getMainLooper()))
        }

        // 7. Start recording
        activeRecord.startRecording()

        if (activeRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            val err = "AudioRecord failed to enter RECORDSTATE_RECORDING (state: ${activeRecord.recordingState}, Session #$sessionId)"
            Log.e(TAG, err)
            _errorMessage.value = err
            _handsFreeState.value = HandsFreeState.ERROR
            stopAudioSessionInternal()
            return false
        }

        // 8. Verify routedDevice
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            updateActualWakeMicrophone(activeRecord.routedDevice)
        }

        val actualRate = activeRecord.sampleRate.takeIf { it > 0 } ?: SAMPLE_RATE_HZ
        Log.i(
            TAG,
            "AudioRecord started successfully! Session #$sessionId, SampleRate: ${actualRate}Hz, Source: $configuredAudioSourceLabel"
        )

        _diagnostics.update { current ->
            current.copy(
                isRecording = true,
                audioSourceLabel = configuredAudioSourceLabel,
                audioSourceMode = targetSourceMode,
                actualSampleRate = actualRate,
                currentSessionId = sessionId
            )
        }

        return true
    }

    /**
     * Inspects the ACTUAL routed device on AudioRecord and updates WakeMicStatus.
     */
    private fun updateActualWakeMicrophone(device: AudioDeviceInfo?) {
        if (device == null) {
            Log.d(TAG, "AudioRecord routedDevice is pending HAL allocation.")
            return
        }

        Log.i(TAG, "ACTUAL WAKE MICROPHONE:\n${device.productName}\ntype=${device.type}")

        val isBt = (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || device.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

        val newStatus = if (isBt) {
            WakeMicStatus(
                routeType = WakeMicRouteType.BLUETOOTH,
                deviceName = device.productName.toString(),
                deviceType = device.type,
                isBluetooth = true,
                description = "${device.productName} (Bluetooth)"
            )
        } else {
            val hasBtDevice = findBluetoothInputDevice() != null
            if (hasBtDevice) {
                Log.w(TAG, "Bluetooth microphone routing failed - using phone microphone.")
                WakeMicStatus(
                    routeType = WakeMicRouteType.PHONE_MIC,
                    deviceName = device.productName.toString(),
                    deviceType = device.type,
                    isBluetooth = false,
                    description = "Phone microphone (fallback)"
                )
            } else {
                WakeMicStatus(
                    routeType = WakeMicRouteType.PHONE_MIC,
                    deviceName = device.productName.toString(),
                    deviceType = device.type,
                    isBluetooth = false,
                    description = "Phone microphone"
                )
            }
        }
        _wakeMicStatus.value = newStatus
        _diagnostics.update { current ->
            current.copy(
                activeDeviceName = newStatus.description,
                activeDeviceType = device.type,
                audioSourceLabel = configuredAudioSourceLabel
            )
        }
    }

    private fun handleBluetoothDeviceConnected() {
        if (!isHandsFreeActive) return
        Log.i(TAG, "Handling Bluetooth device connection in active Hands-Free session")
        setupCommunicationAudioRoute()
        if (_handsFreePhase.value == HandsFreePhase.LISTENING_FOR_WAKE_WORD) {
            resumeContinuousListening()
        }
    }

    private fun handleBluetoothDeviceDisconnected() {
        if (!isHandsFreeActive) return
        Log.i(TAG, "Handling Bluetooth device disconnection in active Hands-Free session")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (e: Exception) {
                // Ignore
            }
        }
        _wakeMicStatus.value = WakeMicStatus(
            routeType = WakeMicRouteType.PHONE_MIC,
            deviceName = "Phone microphone",
            deviceType = AudioDeviceInfo.TYPE_BUILTIN_MIC,
            isBluetooth = false,
            description = "Phone microphone (Bluetooth disconnected)"
        )
        if (_handsFreePhase.value == HandsFreePhase.LISTENING_FOR_WAKE_WORD) {
            resumeContinuousListening()
        }
    }

    private fun startWatchdog(sessionId: Long) {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch(Dispatchers.Default) {
            while (isHandsFreeActive && activeSessionId == sessionId && isActive) {
                delay(350)
                if (_handsFreePhase.value == HandsFreePhase.LISTENING_FOR_WAKE_WORD && isRecording && !isRecovering && activeSessionId == sessionId) {
                    val now = System.currentTimeMillis()
                    val lastRead = lastSuccessfulReadTimestamp
                    val elapsed = if (lastRead > 0L) (now - lastRead) else 0L
                    val seconds = elapsed / 1000f

                    // Silence generates valid positive reads with low RMS; genuine stalls have no reads for > STALL_THRESHOLD_MS
                    val isStalledNow = elapsed > STALL_THRESHOLD_MS && lastRead > 0L

                    // Update live diagnostics with elapsed time since last audio read
                    _diagnostics.update { current ->
                        current.copy(
                            secondsSinceLastRead = seconds,
                            isStalled = isStalledNow,
                            isDecoderActive = wakeWordDetector.isDecoderActive
                        )
                    }

                    if (isStalledNow && !isRecovering && isHandsFreeActive && activeSessionId == sessionId) {
                        Log.w(TAG, "Watchdog detected confirmed audio stall on Session #$sessionId: ${elapsed}ms without PCM read")
                        triggerStallRecovery("No PCM audio buffers received for ${String.format(Locale.US, "%.1f", seconds)}s (HAL stall)", sessionId)
                    }
                }
            }
        }
    }

    private fun startAudioReadLoop(sessionId: Long) {
        recordingJob?.cancel()
        recordingJob = serviceScope.launch(Dispatchers.IO) {
            val record = audioRecord ?: return@launch
            val actualRate = record.sampleRate.takeIf { it > 0 } ?: SAMPLE_RATE_HZ
            val buffer = ShortArray(1024)
            var consecutiveErrors = 0
            var consecutiveValidReads = 0
            var lastAudioLevelLogTime = 0L

            Log.d(TAG, "Audio read loop started for Session #$sessionId (SampleRate: ${actualRate}Hz, Source: $configuredAudioSourceLabel)")

            while (isRecording && activeSessionId == sessionId && isActive) {
                val readCount = try {
                    record.read(buffer, 0, buffer.size)
                } catch (t: Throwable) {
                    Log.w(TAG, "Exception during AudioRecord.read (Session #$sessionId): ${t.message}")
                    -1
                }

                // Check session validity immediately after read unblocks
                if (!isRecording || activeSessionId != sessionId || !isActive) {
                    Log.d(TAG, "Read loop exiting: session changed or recording stopped (Session #$sessionId, Active #$activeSessionId)")
                    break
                }

                if (readCount > 0) {
                    val now = System.currentTimeMillis()
                    lastSuccessfulReadTimestamp = now
                    consecutiveErrors = 0
                    consecutiveValidReads++
                    totalBufferReads++

                    if (consecutiveValidReads > 25 && recoveryAttemptCount > 0) {
                        // Reset recovery count after sustained healthy audio flow (> 1.5s)
                        recoveryAttemptCount = 0
                    }

                    // Calculate RMS, peak, and dBFS for diagnostics and visual level meter
                    var sumSquares = 0.0
                    var peak = 0
                    for (i in 0 until readCount) {
                        val sample = buffer[i].toInt()
                        val absVal = abs(sample)
                        if (absVal > peak) peak = absVal
                        sumSquares += (sample.toDouble() * sample.toDouble())
                    }
                    val rms = sqrt(sumSquares / readCount).toInt()
                    val db = if (rms > 0) (20 * log10(rms.toDouble() / 32768.0)).toFloat() else -100f
                    val normalized = (rms.toFloat() / 4500f).coerceIn(0f, 1f)
                    val speechDetected = rms >= 180

                    // Throttle UI diagnostics update to ~80ms
                    if (now - lastDiagnosticsEmissionTime >= 80L) {
                        lastDiagnosticsEmissionTime = now
                        _diagnostics.update { current ->
                            current.copy(
                                isRecording = true,
                                inputLevelRms = rms,
                                inputLevelDb = db,
                                peakLevel = peak,
                                normalizedLevel = normalized,
                                isSpeechDetected = speechDetected,
                                secondsSinceLastRead = 0f,
                                isDecoderActive = wakeWordDetector.isDecoderActive,
                                isStalled = false,
                                isRecovering = false,
                                totalBufferReads = totalBufferReads,
                                audioSourceLabel = configuredAudioSourceLabel,
                                audioSourceMode = _selectedAudioSourceMode.value,
                                actualSampleRate = actualRate,
                                currentSessionId = sessionId,
                                lastDecoderError = wakeWordDetector.lastError
                            )
                        }
                    }

                    // Diagnostic audio level logging every ~2 seconds
                    if (now - lastAudioLevelLogTime >= 2000L) {
                        lastAudioLevelLogTime = now
                        val currentRoute = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            record.routedDevice?.let { "${it.productName} (type: ${it.type})" } ?: "Unresolved"
                        } else "Default"
                        Log.d(
                            TAG,
                            "Wake audio (Session #$sessionId, $configuredAudioSourceLabel): $rms RMS (Peak: $peak, ${String.format(Locale.US, "%.1f", db)} dBFS, speech=$speechDetected) | Route: $currentRoute | Reads: $totalBufferReads"
                        )
                    }

                    // Feed to Sherpa-ONNX KeywordSpotter
                    val detected = wakeWordDetector.processAudioSamples(buffer, readCount, actualRate)
                    if (detected != null) {
                        Log.i(TAG, "Wake word detected: HEY SEE ASSIST ($detected) in Session #$sessionId")
                        val detectTime = System.currentTimeMillis()
                        lastWakeWordTimestamp = detectTime
                        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(detectTime))
                        lastWakeWordDetectedText = "$detected at $timeStr"

                        // Auto-increment test success counter in controlled test mode
                        _testSuccesses.value++
                        val attempts = _testAttempts.value
                        val successes = _testSuccesses.value
                        val rate = if (attempts > 0) (successes.toFloat() / attempts * 100f).coerceIn(0f, 100f) else 100f

                        _diagnostics.update { current ->
                            current.copy(
                                lastWakeWordDetectedText = lastWakeWordDetectedText,
                                lastWakeWordTimestamp = detectTime,
                                testSuccessCount = successes,
                                testDetectionRate = rate
                            )
                        }

                        handleWakeWordDetected(detected)
                        break // Break read loop as AudioRecord is surrendered for speech recognition
                    }
                } else {
                    // readCount <= 0: non-positive or error
                    consecutiveErrors++
                    totalAudioErrorsCount++
                    val errorDesc = when (readCount) {
                        0 -> "Zero bytes read (buffer underflow/pause)"
                        AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION (-3)"
                        AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE (-2)"
                        AudioRecord.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT (-6)"
                        else -> "AudioRecord error code ($readCount)"
                    }

                    Log.w(
                        TAG,
                        "AudioRecord read non-positive (Session #$sessionId, Active #$activeSessionId): $errorDesc (consecutive: $consecutiveErrors, state=${record.state}, recordingState=${record.recordingState})"
                    )

                    _diagnostics.update { current ->
                        current.copy(
                            lastError = errorDesc,
                            totalAudioErrors = totalAudioErrorsCount
                        )
                    }

                    // If repeated errors occur, initiate bounded stall recovery only if still matching active session
                    if (consecutiveErrors >= 4 && isRecording && activeSessionId == sessionId && isActive) {
                        Log.w(TAG, "Triggering stall recovery due to repeated AudioRecord errors: $errorDesc (Session #$sessionId)")
                        triggerStallRecovery("Repeated capture error: $errorDesc ($consecutiveErrors consecutive times)", sessionId)
                        break
                    }
                }
            }
            Log.d(TAG, "Audio read loop finished for Session #$sessionId")
        }
    }

    /**
     * Executes bounded, single-instance automatic recovery for confirmed microphone capture stalls.
     */
    private fun triggerStallRecovery(reason: String, failedSessionId: Long) {
        if (!isHandsFreeActive || isRecovering) return
        serviceScope.launch {
            audioLifecycleMutex.withLock {
                if (!isHandsFreeActive || isRecovering) return@withLock
                // Check if this recovery request is for a stale session
                if (failedSessionId != activeSessionId) {
                    Log.d(TAG, "Ignoring stall recovery for stale Session #$failedSessionId (Active is #$activeSessionId)")
                    return@withLock
                }

                isRecovering = true
                recoveryAttemptCount++

                Log.w(
                    TAG,
                    "[RECOVERY] Audio capture stall recovery attempt $recoveryAttemptCount/$MAX_RECOVERY_ATTEMPTS. Reason: $reason (Session #$failedSessionId)"
                )

                _handsFreeState.value = HandsFreeState.RECOVERING
                _diagnostics.update { current ->
                    current.copy(
                        isRecovering = true,
                        isStalled = true,
                        recoveryCount = recoveryAttemptCount,
                        recoveryReason = reason,
                        lastError = reason
                    )
                }

                // Stop current recording safely and wait for its read loop to finish
                stopAudioSessionInternal()

                if (recoveryAttemptCount <= MAX_RECOVERY_ATTEMPTS) {
                    // Backoff delay before reconnecting AudioRecord (exponential backoff: 300ms, 600ms, 1200ms)
                    val backoffMs = 300L * (1 shl (recoveryAttemptCount - 1))
                    Log.d(TAG, "[RECOVERY] Waiting ${backoffMs}ms before recreating AudioRecord...")
                    delay(backoffMs)

                    // Re-assert communication audio route
                    setupCommunicationAudioRoute()

                    val recordReady = createAndStartAudioSessionInternal(isResume = true)
                    if (recordReady) {
                        wakeWordDetector.resetStream()
                        lastSuccessfulReadTimestamp = System.currentTimeMillis()
                        isRecording = true
                        _errorMessage.value = null
                        _handsFreeState.value = HandsFreeState.LISTENING
                        _diagnostics.update { current ->
                            current.copy(
                                isRecovering = false,
                                isStalled = false,
                                lastError = null,
                                lastDecoderError = null
                            )
                        }
                        startAudioReadLoop(activeSessionId)
                        startWatchdog(activeSessionId)
                        Log.i(TAG, "[RECOVERY] Audio capture recovery attempt $recoveryAttemptCount SUCCEEDED! New Session #$activeSessionId")
                    } else {
                        Log.e(TAG, "[RECOVERY] Audio capture recovery attempt $recoveryAttemptCount FAILED to initialize AudioRecord.")
                    }
                } else {
                    Log.e(TAG, "[RECOVERY] Maximum recovery attempts ($MAX_RECOVERY_ATTEMPTS) exceeded. Halting audio capture with error.")
                    _errorMessage.value = "Microphone capture stalled: $reason"
                    _handsFreeState.value = HandsFreeState.ERROR
                    _diagnostics.update { current ->
                        current.copy(
                            isRecovering = false,
                            isStalled = true,
                            lastError = "Max recoveries ($MAX_RECOVERY_ATTEMPTS) exceeded: $reason"
                        )
                    }
                }
                isRecovering = false
            }
        }
    }

    /**
     * Handles wake word detection:
     * 1. Pauses and releases AudioRecord so microphone is free.
     * 2. KEEPS Bluetooth communication route active so SpeechRecognizer uses earbuds!
     * 3. Plays prompt "Yes?" via TTS.
     * 4. Once prompt finishes (via onDone), starts one-shot SpeechRecognizer on Main thread.
     */
    private fun handleWakeWordDetected(keyword: String) {
        Log.i(TAG, "Wake word detected: HEY SEE ASSIST ($keyword). Pausing AudioRecord for SpeechRecognizer.")
        _wakeWordState.value = WakeWordState.DETECTED
        _wakeWordDetectedPhrase.value = "SeeAssist heard you"

        // 1. Immediately pause and release AudioRecord microphone ownership under lifecycle mutex
        serviceScope.launch {
            audioLifecycleMutex.withLock {
                watchdogJob?.cancel()
                watchdogJob = null
                stopAudioSessionInternal()
                _diagnostics.update {
                    it.copy(
                        isRecording = false,
                        normalizedLevel = 0f,
                        inputLevelRms = 0,
                        isSpeechDetected = false
                    )
                }
            }
        }

        // Update phase
        _handsFreePhase.value = HandsFreePhase.LISTENING_FOR_COMMAND

        // Clear transient DETECTED badge after 1.5 seconds
        serviceScope.launch {
            delay(1500)
            _wakeWordState.value = WakeWordState.NONE
            _wakeWordDetectedPhrase.value = null
        }

        // 2. Play short feedback prompt ("Yes?") so user knows to speak.
        // SpeechRecognizer MUST NOT start until this feedback has finished!
        serviceScope.launch(Dispatchers.Main) {
            if (!isHandsFreeActive) return@launch

            textToSpeechManager?.speak("Yes?", onDone = {
                Log.i(TAG, "Prompt 'Yes?' finished speaking. Starting SpeechRecognizer.")
                serviceScope.launch(Dispatchers.Main) {
                    if (!isHandsFreeActive) return@launch
                    startCommandRecognition()
                }
            })
        }
    }

    /**
     * Starts one-shot SpeechRecognizer on Main thread while retaining Bluetooth communication route.
     */
    private fun startCommandRecognition() {
        if (!isHandsFreeActive) return
        _handsFreePhase.value = HandsFreePhase.LISTENING_FOR_COMMAND
        _handsFreeState.value = HandsFreeState.LISTENING

        val generation = ++commandRecognitionGeneration
        // Invalidates callbacks from an earlier recognizer before it is destroyed.
        speechRecognitionManager?.destroy()
        speechRecognitionManager = null

        try {
            val recognizer = SpeechRecognitionManager(applicationContext)
            speechRecognitionManager = recognizer
            recognizer.startListening(
                preferOnDevice = true,
                onStatusChanged = { status ->
                    if (isHandsFreeActive && commandRecognitionGeneration == generation) {
                        Log.d(TAG, "Continuous question listening: $status")
                    }
                },
                onResult = { question ->
                    if (isHandsFreeActive && commandRecognitionGeneration == generation) {
                        commandRecognitionGeneration++
                        speechRecognitionManager?.destroy()
                        speechRecognitionManager = null
                        consecutiveCommandErrors = 0
                        handleRecognizedCommand(question)
                    }
                },
                onError = { errorText ->
                    if (isHandsFreeActive && commandRecognitionGeneration == generation) {
                        commandRecognitionGeneration++
                        speechRecognitionManager?.destroy()
                        speechRecognitionManager = null
                        Log.w(TAG, "Hands-free question recognizer error: $errorText")
                        if (errorText.startsWith("Offline speech recognition") ||
                            errorText.contains("permission", ignoreCase = true) ||
                            errorText.contains("not available on this device", ignoreCase = true)) {
                            // Do not spin forever when the on-device recognizer is missing.
                            stopHandsFreeListening()
                            _errorMessage.value = errorText
                            _handsFreeState.value = HandsFreeState.ERROR
                        } else {
                            consecutiveCommandErrors = (consecutiveCommandErrors + 1).coerceAtMost(6)
                            val retryDelay = if (errorText.contains("No speech", ignoreCase = true) ||
                                errorText.contains("No speech detected", ignoreCase = true)) {
                                450L
                            } else {
                                (500L * consecutiveCommandErrors).coerceAtMost(3_000L)
                            }
                            // Silence/timeouts should automatically reopen listening.
                            resumeContinuousListening(retryDelay)
                        }
                    }
                }
            )
        } catch (error: Exception) {
            Log.e(TAG, "Could not start continuous speech recognition", error)
            if (isHandsFreeActive && commandRecognitionGeneration == generation) {
                commandRecognitionGeneration++
                consecutiveCommandErrors = (consecutiveCommandErrors + 1).coerceAtMost(6)
                resumeContinuousListening((500L * consecutiveCommandErrors).coerceAtMost(3_000L))
            }
        }
    }

    /**
     * Routes recognized voice commands:
     * - Navigation commands: "start navigation" / "stop navigation"
     * - Visual questions: processed through shared SeeAssistQuestionProcessor
     */
    private fun handleRecognizedCommand(command: String) {
        if (!isHandsFreeActive) return

        val cleanCmd = command.trim().lowercase(Locale.getDefault())

        // 1. Navigation Commands (Day 3 stubs)
        if (cleanCmd.contains("start navigation")) {
            speakResponseAndResume("Navigation Mode is available from the home screen.")
            return
        } else if (cleanCmd.contains("stop navigation")) {
            speakResponseAndResume("Navigation mode is not currently active.")
            return
        }

        // 2. Visual Questions
        _handsFreePhase.value = HandsFreePhase.PROCESSING
        processingJob?.cancel()
        processingJob = serviceScope.launch {
            val ip = settingsRepository.esp32IpFlow.first()
            val backend = settingsRepository.backendUrlFlow.first()

            val pipelineResult = questionProcessor.executePipeline(
                question = command,
                esp32Ip = ip,
                backendUrl = backend,
                useOfflineModel = true,
                onProgress = { askState ->
                    _latestAskState.value = askState
                }
            )

            if (!isHandsFreeActive) return@launch

            if (pipelineResult.isFailure) {
                val ex = pipelineResult.exceptionOrNull()
                val spokenError = when {
                    ex?.message?.contains("Camera is not connected") == true -> "Camera is not connected."
                    ex?.message?.contains("Offline AI failed") == true -> "Offline AI couldn't answer. Please try again."
                    else -> "Sorry, could not complete request."
                }
                Log.e(TAG, "Pipeline error: ${ex?.message}. Speaking: \"$spokenError\"")
                speakResponseAndResume(spokenError)
            } else {
                val result = pipelineResult.getOrThrow()
                _latestAskState.value = AskState.Success(
                    question = result.question,
                    selectedAi = result.selectedAi,
                    answer = result.answer,
                    bestFrameBitmap = result.bestBitmap,
                    frameScores = result.allScores,
                    selectedIndex = result.selectedIndex,
                    performanceDetails = result.performanceDetails
                )
                speakResponseAndResume(result.answer)
            }
        }
    }

    /**
     * Speaks the answer/error aloud and, ONLY after TTS has finished speaking (onDone),
     * automatically resumes wake-word listening.
     */
    private fun speakResponseAndResume(speechText: String) {
        if (!isHandsFreeActive) return
        _handsFreePhase.value = HandsFreePhase.SPEAKING
        Log.i(TAG, "Speaking response: \"$speechText\"")

        serviceScope.launch(Dispatchers.Main) {
            textToSpeechManager?.speak(speechText, onDone = {
                Log.i(TAG, "TTS completed; reopening speech recognition for next question.")
                resumeContinuousListening()
            })
        }
    }

    /**
     * Recreates AudioRecord and resets the OnlineStream to resume wake-word listening.
     * Executes the serialized sequence under audioLifecycleMutex.
     */
    private fun resumeContinuousListening(delayMs: Long = 500L) {
        if (!isHandsFreeActive) return
        commandRestartJob?.cancel()
        commandRestartJob = serviceScope.launch(Dispatchers.Main) {
            // Avoid TTS echo triggering the microphone and avoid tight retry loops.
            delay(delayMs)
            if (!isHandsFreeActive) return@launch
            setupCommunicationAudioRoute()
            startCommandRecognition()
        }
    }

    /**
     * Safely stops hands-free listening from ANY active phase and restores audio configuration.
     */
    private fun stopHandsFreeListening() {
        commandRecognitionGeneration++
        commandRestartJob?.cancel()
        commandRestartJob = null
        Log.i(TAG, "Stopping Hands-Free Service during phase: ${_handsFreePhase.value}")
        isHandsFreeActive = false
        isRecording = false

        watchdogJob?.cancel()
        watchdogJob = null
        recoveryAttemptCount = 0
        isRecovering = false

        // Unregister AudioDeviceCallback
        try {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering audioDeviceCallback: ${e.message}")
        }

        // Stop AudioRecord session under lifecycle mutex
        serviceScope.launch {
            audioLifecycleMutex.withLock {
                stopAudioSessionInternal()
            }
        }

        // Clear communication device
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
                Log.i(TAG, "Cleared communication device")
            } catch (e: Exception) {
                Log.w(TAG, "Error clearing communication device: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                if (audioManager.isBluetoothScoOn) {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping legacy Bluetooth SCO: ${e.message}")
            }
        }

        // Restore previous AudioManager mode
        try {
            audioManager.mode = previousAudioMode
            Log.i(TAG, "Restored AudioManager mode to $previousAudioMode")
        } catch (e: Exception) {
            Log.w(TAG, "Error restoring audio mode: ${e.message}")
        }

        processingJob?.cancel()
        processingJob = null

        try {
            speechRecognitionManager?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "Error destroying speech recognizer: ${t.message}")
        }
        speechRecognitionManager = null

        try {
            textToSpeechManager?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping TTS: ${t.message}")
        }

        wakeWordDetector.release()
        _wakeWordState.value = WakeWordState.NONE
        _wakeWordDetectedPhrase.value = null

        _handsFreeState.value = HandsFreeState.OFF
        _handsFreePhase.value = HandsFreePhase.LISTENING_FOR_WAKE_WORD
        _errorMessage.value = null
        _wakeMicStatus.value = WakeMicStatus()
        _diagnostics.value = MicrophoneDiagnostics()

        stopForegroundSafely()
        Log.i(TAG, "Hands-Free Service stopped cleanly. State: OFF, Wake Mic: Inactive")
    }

    private fun stopForegroundSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping foreground notification: ${e.message}")
        }
    }

    private fun buildForegroundNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, HandsFreeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("SeeAssist Hands-Free")
            .setContentText("Listening for questions; no wake word needed")
            .setSubText("Microphone Active")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(contentPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopPendingIntent
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "SeeAssist Hands-Free",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows active status when SeeAssist hands-free microphone listening is enabled"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        stopHandsFreeListening()
        textToSpeechManager?.shutdown()
        textToSpeechManager = null
        serviceScope.cancel()
        super.onDestroy()
    }
}
