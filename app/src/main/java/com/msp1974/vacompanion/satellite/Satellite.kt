package com.msp1974.vacompanion.satellite

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.core.net.toUri
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.audio.AudioOutputRouter
import com.msp1974.vacompanion.audio.DetectionBuffer
import com.msp1974.vacompanion.audio.BluetoothKeepAlive
import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.MicrophoneAudioStream
import com.msp1974.vacompanion.audio.SoundTest
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.broadcasts.VacaUdpBroadcast
import com.msp1974.vacompanion.data.AvailableAlarms
import com.msp1974.vacompanion.data.AvailableWakeSounds
import com.msp1974.vacompanion.device.camera.CameraAvailability
import com.msp1974.vacompanion.device.camera.MotionDetector
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.VolumeObserver
import com.msp1974.vacompanion.ui.DiagnosticInfo
import com.msp1974.vacompanion.audio.AudioInRouter
import com.msp1974.vacompanion.audio.WebRtcMicProcessor
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Helpers
import com.msp1974.vacompanion.utils.LogcatReader
import com.msp1974.vacompanion.wakeword.AvailableWakeWords
import com.msp1974.vacompanion.utils.EventListener
import com.msp1974.vacompanion.utils.CustomFileDownloader
import com.msp1974.vacompanion.utils.Helpers.Companion.capitalizeWords
import com.msp1974.vacompanion.utils.SoundControl.Companion.isDoNotDisturbEnabled
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import com.msp1974.vacompanion.wyoming.EVENT_TYPE
import com.msp1974.vacompanion.wyoming.SatelliteState
import com.msp1974.vacompanion.wyoming.WyomingCapabilitiesBuilder
import com.msp1974.vacompanion.wyoming.WyomingCustomEventType
import com.msp1974.vacompanion.wyoming.WyomingEvent
import com.msp1974.vacompanion.wyoming.WyomingInfoBuilder
import com.msp1974.vacompanion.wyoming.WyomingPacket
import io.github.z4kn4fein.semver.toVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.text.ifEmpty
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

interface ISatelliteEvent {
    fun onEvent(event: String, data: JsonObject)
    fun sendSatelliteMessage(clientId: String, type: String, data: JsonObject, payload: ByteArray = ByteArray(0))
}

enum class AudioRouteOption { NONE, DETECT, STREAM}


abstract class Satellite(var context: Context, val deviceManager: DeviceManager, val scope: CoroutineScope, clientIdString: String): ISatelliteEvent, EventListener {

    val config = deviceManager.config
    val deviceInfo = deviceManager.deviceInfo

    var clientId = clientIdString
    val mediaManager: SatelliteMediaManager = SatelliteMediaManager(context, config)

    var sensorJob: Job? = null
    var motionTask: MotionDetector? = null

    private val customFilesHandler = SatelliteCustomFilesHandler(context, deviceManager)

    private val eventHandler = SatelliteCustomEventHandler(context, deviceManager, scope, this)

    private val firebase = FirebaseManager.getInstance(context)

    private var wakeWordHandler: SatelliteWakeWorkHandler? = null
    private var audioPipeline: SatelliteAudioPipeline? = null
    private var audioPipelineLastStateChange = System.currentTimeMillis()

    // Consecutive automatic restarts attempted after the wake word engine failed on its own
    // (see onEngineFailure below). Reset once the engine reports RUNNING again, so a transient
    // fault gets a fresh budget next time rather than exhausting it permanently.
    private var wakeWordEngineRestartAttempts = 0
    // Start/stop/restart of wake word detection must not overlap: a settings push can change several
    // wake word settings at once, each asking for a restart, and overlapping restarts leave an
    // orphaned engine running that reports every wake word a second time.
    private val wakeWordLock = Mutex()

    // The only owner of the microphone. The wake word engine and any listening audio pipeline
    // subscribe to it; it is open only while at least one of them is.
    private val microphone = MicrophoneAudioStream(context, deviceManager, scope)

    // Room recording for wake word training, started by HA (capture_ambient / capture_stop).
    private val ambientCapture by lazy {
        AmbientCapture(
            scope, microphone.audio, config.sampleRate,
            beep = { playWakeWordDetectionSound() },
            info = {
                buildJsonObject {
                    put("music_playing", config.musicPlaying)
                    put("audio_output", AudioOutputRouter.activeOutputId(context, config))
                }
            },
            send = { data, wav -> sendCustomEvent("ambient_chunk", data, wav) },
        )
    }

    // Audio around each wake word detection, sent to HA with its outcome (wake_word_clips).
    private val wakeClips = WakeClipRecorder(scope, config.sampleRate) { meta, wav ->
        sendCustomEvent(WAKE_WORD_CLIP_EVENT_TYPE, meta, wav)
    }.also { clips ->
        // microWakeWord comparison (casa fork, MwwObserver): every clip says what mWW did around
        // its detection, and a wake word only mWW heard gets a clip of its own ("mww_so").
        val mww = com.msp1974.vacompanion.wakeword.microwakeword.MwwObserver
        clips.decorate = { eventId, detection ->
            mww.summary(eventId)?.let { summary ->
                kotlinx.serialization.json.JsonObject(detection + ("mww" to summary))
            } ?: detection
        }
        mww.onWordFired = { time ->
            if (config.wakeWordClipsEnabled) {
                clips.onDetected(time, buildJsonObject {
                    put("event_id", time)
                    put("timestamp", isoNow())
                    put("wake_word", "microWakeWord")
                    put("wake_word_id", "mww")
                    put("music_playing", config.musicPlaying)
                })
            }
        }
        mww.onWordJudged = { time, peak, alone ->
            if (alone && mwwSoloWakes(time, peak)) {
                // mww_sozinho (casa fork): it wakes as a detection of its own, which keeps its own clip.
                Timber.i("Wake word heard only by microWakeWord (peak $peak): waking (mww_sozinho)")
                clips.drop(time)
                scope.launch { handleMwwSoloWake(time, peak) }
            } else if (alone) {
                Timber.i("Wake word heard only by microWakeWord (peak $peak)")
                clips.finish(time, "mww_so")
            } else {
                clips.drop(time)
            }
        }
    }

    private var soundEffectFinishTime: Long = 0
    private var currentWakeWordSoundUri: android.net.Uri? = null

    private var _satelliteState = MutableStateFlow(SatelliteState.STOPPED)
    val satelliteState: StateFlow<SatelliteState> = _satelliteState.asStateFlow()

    // WyomingServerStatus.satelliteRunning (derived from this via WyomingTCPServer.updateStatus)
    // is the single source of truth for "is the satellite running" app-wide - see VAViewModel.State.satelliteRunning.
    var state: SatelliteState = SatelliteState.STOPPED
        set(value) {
            field = value
            _satelliteState.value = value
        }
    private var volumeObserver: VolumeObserver? = null

    private var lastAudioLevel = 0f
    private var lastDetectionLevel = 0f

    private val audioLogManager: SatelliteAudioLog = SatelliteAudioLog(config).apply {
        onPlaybackStatusChanged = { playing ->
            muteMicrophone(playing)
            sendDiagnostics(lastAudioLevel, lastDetectionLevel)
        }
    }

    suspend fun start() {
        // Add config change listeners
        Timber.d("Satellite starting...")
        val startTime = System.currentTimeMillis()

        state = SatelliteState.STARTING
        config.eventBroadcaster.addListener(this)

        // Right after HA (re)starts or reloads, its settings can take a minute to come. Giving up
        // early left the satellite stopped - deaf - until the app was restarted, so ask again a
        // few times, waiting longer each time.
        var loadedSettings = waitForSettings()
        var attempt = 1
        while (!loadedSettings && attempt < SATELLITE_START_ATTEMPTS) {
            attempt++
            Timber.w("Satellite start: no settings yet, asking again ($attempt/$SATELLITE_START_ATTEMPTS)")
            sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
                put(EVENT_TYPE, WyomingCustomEventType.SETTINGS)
            })
            loadedSettings = waitForSettings(SETTINGS_WAIT_MS)
        }
        if (!loadedSettings) {
            state = SatelliteState.ERROR
            return
        }

        // Verify app version
        if (!validateAppVersion()) {
            BroadcastSender.sendBroadcast(context, BroadcastSender.VERSION_MISMATCH)
            state = SatelliteState.STOPPED
            return
        }

        customFilesLoader()

        // Before the observer is registered so it cannot read half-applied volumes back into config
        eventHandler.applyVolumes()

        volumeObserver =VolumeObserver(context) { musicVolume, notificationVolume, alarmVolume ->
            // A test sound on a chosen volume step (play_test "step") changes it only for a moment:
            // HA isn't told, so its volume mixer doesn't follow a step that is about to be undone.
            if (volumeReportPaused) return@VolumeObserver
            if (config.musicVolume != musicVolume) {
                config.musicVolume = musicVolume
                sendSetting("music_volume", musicVolume)
            }

            if (config.notificationVolume != notificationVolume) {
                config.notificationVolume = notificationVolume
                sendSetting("notification_volume", notificationVolume)
            }

            if (config.alarmVolume != alarmVolume) {
                config.alarmVolume = alarmVolume
                sendSetting("alarm_volume", alarmVolume)
            }
        }
        volumeObserver?.register()

        scope.launch {
            warmUpAudioResources()
            startSensorMonitor()
            startWakeWordDetection()
            eventHandler.run()
        }

        sendDeviceStates()

        Timber.d("Satellite started in ${System.currentTimeMillis() - startTime}ms")

        state = SatelliteState.RUNNING
        sendPendingSettings()

        // Silent updates report to HA through this satellite; send what is owed (an update
        // finished by this very start, or a result kept while HA was away).
        com.msp1974.vacompanion.device.UpdateReport.sender = { data ->
            if (state == SatelliteState.RUNNING && clientId.isNotEmpty()) {
                sendStatus(buildJsonObject { put("install_update", data) })
                true
            } else false
        }
        com.msp1974.vacompanion.device.UpdateReport.flush(context)
        BroadcastSender.sendBroadcast(context, BroadcastSender.SATELLITE_STARTED)

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
        AudioInRouter.addActiveMicInputListener(activeMicInputListener)
    }

    // HA lists the audio inputs and outputs from the capabilities, so tell it when they change.
    // Device events arrive in bursts (and once on registration for everything already present),
    // so they are debounced and only a real change in the lists is sent.
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioDeviceHandler = Handler(Looper.getMainLooper())
    private val audioDevicesChanged = Runnable {
        scope.launch {
            if (state == SatelliteState.RUNNING) {
                if (deviceInfo.refreshAudioDevices()) {
                    Timber.d("Audio devices changed - sending capabilities")
                    sendCapabilities()
                }
                applyOutputAec()
                // Connecting or removing a device can move the active input/output. Players that
                // are already playing keep their route until told: re-route them (output_auto_switch).
                config.eventBroadcaster.notifyEvent(Event(EVENT_AUDIO_ROUTE_CHANGED, "", ""))
                sendAudioSettingsIfChanged()
                // Android keeps a volume per output: report the new output's, so HA shows (and
                // doesn't overwrite) the volume this output was last left at.
                delay(500.milliseconds)
                reportOutputVolumes()
            }
        }
    }

    // The ids of the input and output in use (AudioDeviceInfo ids, as listed in the
    // capabilities), so HA can match them to that list. -1 means none could be determined.
    private fun buildAudioSettings() = buildJsonObject {
        put("audio_input", AudioInRouter.activeMicInputId)
        put("audio_output", AudioOutputRouter.activeOutputId(context, config))
    }

    private var lastAudioSettings: JsonObject? = null

    private fun sendAudioSettingsIfChanged(force: Boolean = false) {
        val audio = buildAudioSettings()
        if (!force && audio == lastAudioSettings) return
        lastAudioSettings = audio
        sendCustomEvent(WyomingCustomEventType.SETTINGS, buildJsonObject {
            put("timestamp", isoNow())
            put("settings", audio)
        })
    }

    private val activeMicInputListener: () -> Unit = {
        if (state == SatelliteState.RUNNING) sendAudioSettingsIfChanged()
    }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = scheduleAudioDeviceCheck()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = scheduleAudioDeviceCheck()
    }

    private fun reportOutputVolumes() {
        val music = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val notification = audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
        if (music != config.musicVolume) {
            Timber.i("Output volume: music $music (was ${config.musicVolume})")
            config.musicVolume = music
            sendSetting("music_volume", music)
        }
        if (notification != config.notificationVolume) {
            Timber.i("Output volume: voice/notification $notification (was ${config.notificationVolume})")
            config.notificationVolume = notification
            sendSetting("notification_volume", notification)
        }
    }

    private fun scheduleAudioDeviceCheck() {
        audioDeviceHandler.removeCallbacks(audioDevicesChanged)
        audioDeviceHandler.postDelayed(audioDevicesChanged, AUDIO_DEVICE_DEBOUNCE_MS)
    }


    suspend fun waitForSettings(waitTime: Long = 10000): Boolean {
        try {
            withTimeout(waitTime.milliseconds) {
                // Wait for settings to be processed
                while (!config.initSettings) {
                    delay(100.milliseconds)
                }
                Timber.d("Initial settings downloaded")
            }
            return true
        } catch (e: Exception) {
            Timber.e("Error waiting for settings: ${e.message.toString()}")
            return false
        }
    }

    suspend fun customFilesLoader() {
        // Refresh available sounds and alarms first so they are available for preloading
        config.availableWakeSounds = AvailableWakeSounds(context, deviceManager).get()
        config.availableAlarms = AvailableAlarms(context, deviceManager).get()

        // Look for custom files
        if (config.customFiles.toString() != "") {
            val result = customFilesHandler.downloadAllCustomFiles()
            if (result) {
                config.availableWakeWords = AvailableWakeWords(context).get()
                // Refresh again after download to include new files
                config.availableWakeSounds = AvailableWakeSounds(context, deviceManager).get()
                config.availableAlarms = AvailableAlarms(context, deviceManager).get()

                val infoBuilder = WyomingInfoBuilder(deviceManager)
                sendEvent(WyomingEvent.INFO, infoBuilder.buildInfo())

                sendCapabilities()
            }
        }
    }

    fun sendDeviceStates() {
        // TODO: Do not put screen state in here as conflicts with update in MainActivity on satellite start
        sendStatus(
            buildJsonObject {
                putJsonObject("sensors") {
                    put("do_not_disturb", isDoNotDisturbEnabled(context))
                    put("motion_detected", false)
                }
                putJsonObject("media_player") {
                    put("playing", false)
                }
            }
        )
        sendAudioSettingsIfChanged(force = true)
    }

    fun prepareSatelliteTakeover(clientId: String) {
        // This must run before WyomingTCPServer resumes reading the new connection.
        // Otherwise its settings event can arrive before initSettings is reset.
        this.clientId = clientId
        config.initSettings = false
    }

    suspend fun handleSatelliteTakeover(clientId: String) {
        if (this.clientId != clientId) return

        val loadedSettings = waitForSettings(5000)
        if (!loadedSettings) {
            if (this.clientId != clientId) return

            // Explicitly request settings from the reconnected client
            sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
                put(EVENT_TYPE, WyomingCustomEventType.SETTINGS)
            })
            if (!waitForSettings(5000)) {
                if (this.clientId != clientId) return

                // Connection is live; continue with cached settings rather than
                // wedging the satellite into ERROR just because the refresh was slow.
                Timber.w("Settings not received after reconnect; continuing with cached settings")
            }
        }

        if (this.clientId != clientId) return

        // Verify app version
        if (!validateAppVersion()) {
            stop()
            start()
        } else {
            BroadcastSender.sendBroadcast(context, BroadcastSender.SATELLITE_CLIENT_UPDATED)
        }
    }

    suspend fun stop() {
        state = SatelliteState.STOPPING
        stopMeasureMode("stopped")
        com.msp1974.vacompanion.device.UpdateReport.sender = null
        config.initSettings = false
        config.eventBroadcaster.removeListener(this)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        AudioInRouter.removeActiveMicInputListener(activeMicInputListener)
        audioDeviceHandler.removeCallbacks(audioDevicesChanged)

        stopAudioPipeline()
        ambientCapture.stop()
        wakeClips.clear()
        indicate(AssistIndicator.State.IDLE)

        mediaManager.stopAll()

        volumeObserver?.unregister()

        scope.launch {
            eventHandler.stop()
            wakeWordHandler?.stop()
            stopMotionDetection()
        }.join()

        stopSensors()
        state = SatelliteState.STOPPED
        BroadcastSender.sendBroadcast(context, BroadcastSender.SATELLITE_STOPPED)
    }

    fun validateAppVersion(): Boolean {
        // Verify app version
        if (deviceInfo.software.appVersion.toVersion() < config.minRequiredApkVersion.toVersion() ) {
            Timber.w("Does not meet min app version requirement. Version: ${deviceInfo.software.appVersion}, Min: ${config.minRequiredApkVersion} ")
            return false
        }
        return true
    }

    suspend fun processMessage(packet: WyomingPacket) {
        when (packet.type) {
            WyomingEvent.CUSTOM_EVENT -> customEventHandler(clientId, packet)
            else -> {
                try {
                    if (audioPipeline != null && audioPipeline?.pipelineStage != PipelineStage.ENDED) {
                        audioPipeline?.processAudioPipelineMessage(packet)
                    } else if (packet.type == "audio-start") {
                        handleAudioStart(packet)
                    } else if (packet.type == "transcribe") {
                        handleTranscribe(packet)
                    }
                } catch (e: Exception) {
                    Timber.e("Error processing message: ${e.message.toString()}")
                }
            }
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    suspend fun startWakeWordDetection() = wakeWordLock.withLock { startWakeWordDetectionLocked() }

    private suspend fun startWakeWordDetectionLocked() {
        if (wakeWordHandler != null) {
            wakeWordHandler?.stop()
            wakeWordHandler = null
        }

        Timber.i(
            "Experimental settings: wake word arbitration=${config.wakeWordArbitrationEnabled}, " +
                "ducking scope=${config.duckScope}, " +
                "suppress wake sound=${config.suppressWakeSound}, minimum mic level=${config.micMinLevel} dB, level calibration=${"%+.1f".format(config.wakeLevelOffsetDb)} dB"
        )
        Timber.d("Starting Wake Word Detection")
        sendDiagnostics(0f, 0f)
        withContext(Dispatchers.Default) {
            wakeWordHandler = object : SatelliteWakeWorkHandler(context, deviceManager, scope, microphone) {
                override fun onStateChange(state: WakeWordHandlerState) {
                    Timber.d("Wake word handler state: $state")
                    if (state == WakeWordHandlerState.RUNNING) {
                        wakeWordEngineRestartAttempts = 0
                    }
                }

                override fun onEngineFailure(error: Throwable) {
                    scope.launch { handleWakeWordEngineFailure(error) }
                }

                override suspend fun onAudio(audio: WakeWordEngineProvider.AudioResult.Audio) {
                    audioLogManager.onAudio(audio.audio)
                    if (config.wakeWordClipsEnabled) wakeClips.onAudio(audio.audio)
                }

                override suspend fun onWakeWordDetected(detection: WakeWordEngineProvider.WakeWordDetection) {
                    Timber.d("Wake word detected: $detection")
                    if (isResponding()) {
                        if (System.currentTimeMillis() < noBargeInUntil) {
                            // HA asked not to be interrupted (e.g. a calibration step being
                            // explained): the reply goes on, and the detection only counts as a
                            // near miss.
                            Timber.i("Wake word heard while responding, not interrupting (no_barge_in)")
                            handleNearMiss(detection)
                        } else if (!verifierAllowsInterrupt(detection)) {
                            Timber.i("Interruption blocked by the verifier (score ${detection.verifier?.score})")
                        } else {
                            interruptResponse(detection)
                        }
                    } else if (mediaManager.alarmPlayer.isSounding()) {
                        onStopWordDetected(detection)
                    } else {
                        handleWakeWordDetection(detection)
                    }
                }

                override suspend fun onStopWordDetected(detection: WakeWordEngineProvider.WakeWordDetection) {
                    Timber.d("Stop word detected: $detection")
                    handleStopWord()
                }

                override fun onDiagnostics(level: Float, lastDetectionLevel: Float) {
                    sendDiagnostics(level, lastDetectionLevel)
                }

                override fun onNearMiss(detection: WakeWordEngineProvider.WakeWordDetection) {
                    handleNearMiss(detection)
                }

            }.also {
                Timber.d("Starting Wake Word Detection")
                it.run()
            }
        }
    }

    suspend fun stopWakeWordDetection() = wakeWordLock.withLock { stopWakeWordDetectionLocked() }

    private suspend fun stopWakeWordDetectionLocked() {
        wakeWordHandler?.stop()
        wakeWordHandler = null
    }


    suspend fun restartWakeWordDetection() = wakeWordLock.withLock {
        stopWakeWordDetectionLocked()
        warmUpAudioResources()
        startWakeWordDetectionLocked()
    }

    // Reacts to SatelliteWakeWorkHandler.onEngineFailure - the wake word engine's audio/
    // detection loop ending on its own rather than via a deliberate stop(). Previously nothing
    // restarted it in this case, leaving wake-word capture permanently dead until the app was
    // restarted (see issue #65). Bounded with a short backoff so a persistently broken engine
    // (e.g. a corrupt custom model) doesn't spin in a tight restart loop.
    private suspend fun handleWakeWordEngineFailure(error: Throwable) {
        if (wakeWordEngineRestartAttempts >= MAX_WAKE_WORD_ENGINE_RESTART_ATTEMPTS) {
            Timber.e("Wake word engine failed $wakeWordEngineRestartAttempts times in a row, giving up automatic restart: ${error.message}")
            firebase.logEvent(FirebaseManager.WAKE_WORD_ENGINE_RESTART_GIVEN_UP, mapOf("engine" to config.wakeWordEngine))
            return
        }
        wakeWordEngineRestartAttempts++
        Timber.w("Restarting wake word engine after unexpected failure (attempt $wakeWordEngineRestartAttempts/$MAX_WAKE_WORD_ENGINE_RESTART_ATTEMPTS): ${error.message}")
        firebase.logEvent(
            FirebaseManager.WAKE_WORD_ENGINE_RESTART,
            mapOf("engine" to config.wakeWordEngine, "attempt" to wakeWordEngineRestartAttempts.toString())
        )
        delay(WAKE_WORD_ENGINE_RESTART_DELAY_MS.milliseconds)
        restartWakeWordDetection()
    }

    @Volatile private var arbitratingWakeWord = false

    // Audio kept from the moment a wake word was heard until this device knows whether it answers.
    @Volatile private var detectionBuffer: DetectionBuffer? = null

    private fun cancelDetectionBuffer() {
        detectionBuffer?.cancel()
        detectionBuffer = null
    }

    // Until when a wake word heard while responding must not interrupt (no_barge_in action).
    @Volatile private var noBargeInUntil = 0L

    // A continued conversation closed by HA audio before any speech is reopened only once in a row.
    @Volatile private var reopenedAfterHaAudio = false

    /** True while a pipeline is genuinely in progress: started, and neither ended nor stuck. */
    fun isResponding(): Boolean {
        val pipeline = audioPipeline ?: return false
        if (pipeline.pipelineStage == PipelineStage.ENDED) return false
        // One that has sat in a stage far too long is stuck, not responding, so a new wake word
        // may replace it.
        val stage = pipeline.pipelineStage.ordinal
        val ageSeconds = ((System.currentTimeMillis() - audioPipelineLastStateChange) / 1000).toInt()
        if (stage <= PipelineStage.AWAITING_RESPONSE.ordinal && ageSeconds > 15) return false
        if (stage <= PipelineStage.STREAMING_TTS.ordinal && ageSeconds > 30) return false
        return true
    }

    /**
     * A wake word heard while responding is an interruption: stop, and nothing more. The other
     * devices that heard it are told (they decide among themselves and this one always wins, so none
     * of them answers), but this device doesn't wait to be told.
     */
    private suspend fun interruptResponse(detection: WakeWordEngineProvider.WakeWordDetection) {
        Timber.i("Wake word heard while responding, interrupting")
        val level = MicLevelMonitor.calibrated(
            microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb + config.levelOffsetDb
        )
        VacaUdpBroadcast.instance?.reportInterruption(detection.score, level)
        cancelDetectionBuffer()
        audioPipeline?.stop()
        audioPipeline = null
        if (mediaManager.alarmPlayer.isSounding()) {
            handleAlarmAction(false)
        }
    }

    suspend fun handleWakeWordDetection(detection: WakeWordEngineProvider.WakeWordDetection) {
        if (clientId.isEmpty()) {
            Timber.e("Unable to run audio pipeline. Satellite not connected to HA")
            val toastMessage = "No connection to Home Assistant.  Unable to respond to voice command."
            BroadcastSender.sendBroadcast(context, BroadcastSender.TOAST_MESSAGE, toastMessage)
            return
        }
        soundEffectFinishTime = 0L

        // Recording the room for training: a wake word heard now is a confirmed false one. It is
        // noted in the recording and reported, but starts nothing and plays no sound.
        if (ambientCapture.active && detection.wakeWordId != "manual_wake") {
            ambientCapture.onDetection(detection.score)
            runCatching {
                sendStatus(buildJsonObject {
                    put("wake_word_detection", buildJsonObject {
                        detectionJson(detection, null).forEach { (k, v) -> put(k, v) }
                        put("answered", false)
                        put("capture_session", ambientCapture.sessionId.orEmpty())
                    })
                })
            }
            return
        }

        // A spoken wake word never gets here while responding (it interrupts instead, see
        // onWakeWordDetected); a manual wake is simply ignored.
        if (isResponding()) return

        if (arbitratingWakeWord) return

        // The audio before the wake word, at once (casa fork), so HA can vote before the wake sound.
        if (config.prerollSend && detection.wakeWordId != "manual_wake") sendPreroll(detection)

        // The verifier turned it down: no sound, no listening, and no arbitration, so a false wake
        // here can't win over a real one elsewhere. HA is told, and the clip kept for training.
        // In vote mode, microWakeWord may still rescue it within mww_espera_ms (casa fork).
        var decision = verifierDecision(detection)
        if (decision == "blocked" && config.mwwMode == "vote" && config.mwwWaitMs > 0) {
            arbitratingWakeWord = true
            val until = System.currentTimeMillis() + config.mwwWaitMs
            while (decision == "blocked" && System.currentTimeMillis() < until) {
                delay(MWW_VOTE_POLL_MS)
                decision = verifierDecision(detection)
            }
            arbitratingWakeWord = false
        }
        // preroll_resgate (casa fork): HA may still approve what the verifier turned down.
        if (decision == "blocked" && config.prerollRescue && config.prerollWait) {
            val pending = prerollVerdicts[detection.timestamp]
            if (pending != null) {
                arbitratingWakeWord = true
                val approved = withTimeoutOrNull(config.prerollMaxWaitMs.toLong()) { pending.await() }
                arbitratingWakeWord = false
                prerollVerdicts.remove(detection.timestamp)
                if (approved == true) {
                    Timber.i("Wake word turned down by the verifier, rescued by HA's verdict")
                    rescuedByHa.add(detection.timestamp)
                    while (rescuedByHa.size > 20) rescuedByHa.remove(rescuedByHa.first())
                    decision = "rescued_ha"
                }
            }
        }
        if (decision == "blocked") {
            prerollVerdicts.remove(detection.timestamp)
            reportBlockedWakeWord(detection)
            return
        }
        // HA's vote on the preroll (casa fork): no verdict in time = answer; refused = blocked.
        if (config.prerollWait && detection.wakeWordId != "manual_wake") {
            val pending = prerollVerdicts[detection.timestamp]
            if (pending != null) {
                arbitratingWakeWord = true
                val approved = withTimeoutOrNull(config.prerollMaxWaitMs.toLong()) { pending.await() }
                arbitratingWakeWord = false
                prerollVerdicts.remove(detection.timestamp)
                if (approved == false) {
                    reportBlockedWakeWord(detection, by = "ha")
                    return
                }
            }
        }
        arbitratingWakeWord = true

        var buffer: DetectionBuffer? = null
        try {
            // Measured before the sound plays, so the device's own chime can't count towards it.
            val level = MicLevelMonitor.calibrated(
                microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb + config.levelOffsetDb
            )

            // Every device that heard the wake word reacts at once: the sound tells the user it was
            // heard, and the audio from now on is kept, so nothing said while the devices agree
            // who answers is lost. Only the winner uses the audio; the others drop it.
            // Turn this device's music down at once, so the rest of the request is heard over it;
            // the voice player's audio focus keeps it down once the pipeline starts.
            config.eventBroadcaster.notifyEvent(Event(EVENT_LOCAL_WAKE_WORD_DETECTED, "", ""))
            indicate(AssistIndicator.State.LISTENING)
            if (config.wakeWordClipsEnabled && detection.wakeWordId != "manual_wake") {
                wakeClips.onDetected(detection.timestamp, detectionJson(detection, level))
            }
            com.msp1974.vacompanion.audio.RequestAudio.start(detection.timestamp, requestAudioInfo())
            buffer = DetectionBuffer(microphone.audio, scope).also { detectionBuffer = it }
            if (playWakeWordDetectionSound()) wakeClips.onBeep(detection.timestamp, System.currentTimeMillis() - detection.timestamp)

            val won = VacaUdpBroadcast.instance?.arbitrateWakeWord(
                detection.score,
                level,
                contest = detection.wakeWordId != "manual_wake",
            ) ?: true
            if (!won) {
                Timber.i("Another device is nearer to the speaker, not starting audio pipeline")
                sendWakeWordDetectionStatus(detection, level, answered = false)
                wakeClips.finish(detection.timestamp, "other_device")
                finishRequestAudio(detection.timestamp, send = false)
                config.eventBroadcaster.notifyEvent(Event(EVENT_LOCAL_WAKE_WORD_DISMISSED, "", ""))
                indicate(AssistIndicator.State.IDLE)
                return
            }
            sendWakeWordDetectionStatus(detection, level, answered = true)

            if (audioPipeline != null) {
                audioPipeline?.stop()
                audioPipeline = null
            }

            // if wake up on ww, send event
            if (config.screenOnWakeWord) {
                config.screenOn = true
                config.screenSaver = false
            }
            audioLogManager.onWakeWordDetected(detection.timestamp, detection.wakeWord, detection.score, level)
            startAudioPipeline(PipelineStartMode.WAKE_WORD_DETECTED, detection.timestamp, buffer)
            buffer = null // the pipeline owns it now
        } finally {
            arbitratingWakeWord = false
            buffer?.let {
                it.cancel()
                if (detectionBuffer === it) detectionBuffer = null
            }
        }
    }

    /** Plays the wake sound; true when it was started (casa fork: the clip notes it). */
    suspend fun playWakeWordDetectionSound(): Boolean {
        var played = false
        if (config.wakeWordSound != "none") {
            try {
                val soundUri = currentWakeWordSoundUri ?: resolveWakeSoundUri(config.wakeWordSound)

                if (soundUri != null) {
                    if (config.suppressWakeSound) {
                        // Undispatched, so the microphone is already turned down by the time the
                        // sound plays; it comes back up when the player reports the sound ended.
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            microphone.suppressor.suppressWhilePlaying(
                                mediaManager.soundPlayer.state.map { it != Player.STATE_ENDED }
                            )
                        }
                    }
                    mediaManager.soundPlayer.play(soundUri)
                    played = true
                }

                Timber.i("Started wake word sound")
                scope.launch {
                    // The player may already be sitting at STATE_ENDED from a previous play of
                    // this same (cached) sound, so wait for it to actually leave ENDED first -
                    // confirming this playback has genuinely (re)started - before waiting for it
                    // to end again.
                    mediaManager.soundPlayer.state.first { it != Player.STATE_ENDED }
                    mediaManager.soundPlayer.state.first { it == Player.STATE_ENDED }
                    Timber.i("Ended wake word sound")
                }
            } catch (e: Exception) {
                Timber.e("Error playing wake word sound: ${e.message.toString()}")
            }
        }
        return played
    }

    private fun resolveWakeSoundUri(id: String): android.net.Uri? {
        if (id == "none") return null
        
        val sound = config.availableWakeSounds.find { it.id == id }
        if (sound != null) {
            return if (sound.custom) {
                java.io.File("${context.filesDir}/${CustomFileDownloader.CUSTOM_DIR}/${CustomFileDownloader.SOUNDS_DIR}", sound.filename).toUri()
            } else {
                "asset:///wakeSounds/${sound.filename}".toUri()
            }
        }
        return null
    }

    fun playErrorSound() {
        try {
            scope.launch {
                mediaManager.soundPlayer.play("asset:///other/error.mp3".toUri())
            }
        } catch (e: Exception) {
            Timber.e("Error playing error sound: ${e.message.toString()}")
        }
    }


    // Loop the thinking sound while the assistant works out its answer: from the transcript
    // until the reply starts or the pipeline ends.
    private fun updateThinkingSound(state: PipelineStage) {
        if (state == PipelineStage.AWAITING_RESPONSE) {
            val uri = if (config.thinkingSound != "none") resolveWakeSoundUri(config.thinkingSound) else null
            val intro = if (config.thinkingIntroSound != "none") resolveWakeSoundUri(config.thinkingIntroSound) else null
            if (uri != null) {
                mediaManager.thinkingPlayer.start(uri, intro, (config.thinkingDelay * 1000).toLong())
            }
        } else if (state.ordinal > PipelineStage.AWAITING_RESPONSE.ordinal) {
            mediaManager.thinkingPlayer.stop()
        }
    }

    // Tell Home Assistant about every wake word this device heard (also when another device
    // answers), with the score and calibrated level, so detections can be tracked and tuned.
    private fun sendWakeWordDetectionStatus(
        detection: WakeWordEngineProvider.WakeWordDetection,
        level: Float?,
        answered: Boolean,
    ) {
        if (detection.wakeWordId == "manual_wake") return
        runCatching {
            sendStatus(buildJsonObject {
                put("wake_word_detection", buildJsonObject {
                    detectionJson(detection, level).forEach { (k, v) -> put(k, v) }
                    put("answered", answered)
                    // Why the arbitration went this way (on winners and losers).
                    VacaUdpBroadcast.instance?.lastResult?.let { (won, reason, margin) ->
                        putJsonObject("arbitration") {
                            put("won", won)
                            put("reason", reason)
                            put("margin_db", margin)
                        }
                    }
                })
            })
        }.onFailure { Timber.e(it, "Unable to send wake word detection status") }
    }

    /**
     * pass | blocked | off | no_model, or near_miss for a score under the wake word threshold (only
     * reported). Only "blocked" stops a detection, and only in block mode.
     */
    private fun verifierDecision(detection: WakeWordEngineProvider.WakeWordDetection): String {
        if (detection.wakeWordId == MWW_SOLO_ID) return "mww_sozinho"
        if (detection.timestamp in rescuedByHa) return "rescued_ha"
        val mode = config.verifierMode
        if (mode == "off") return "off"
        val score = detection.verifier?.score ?: return "no_model"
        if (detection.score < config.effectiveWakeWordThreshold) return "near_miss"
        if (mode != "block" || score >= config.verifierThresholdNow) return "pass"
        // Vote: the verifier says no; microWakeWord can still rescue it (both must say no).
        if (config.mwwMode == "vote") {
            val peak = mwwPeakBefore(detection)
            if (peak != null && peak >= config.mwwRescue) return "rescued"
        }
        return "blocked"
    }

    /** Peak of the microWakeWord word model in the 2 s up to the detection (vote mode). */
    private fun mwwPeakBefore(detection: WakeWordEngineProvider.WakeWordDetection): Float? =
        com.msp1974.vacompanion.wakeword.microwakeword.MwwObserver.wordPeak(
            detection.timestamp - MWW_VOTE_WINDOW_MS, detection.timestamp + config.mwwWaitMs)

    // Detections the verifier turned down and HA's verdict approved (preroll_resgate), by timestamp.
    private val rescuedByHa = java.util.Collections.synchronizedSet(LinkedHashSet<Long>())

    /** mww_sozinho: whether a firing only microWakeWord heard wakes on its own. */
    private fun mwwSoloWakes(time: Long, peak: Float): Boolean {
        if (!config.mwwSolo || peak < config.mwwSoloCutoff) return false
        // Busy (responding, an alarm sounding, recording the room): it stays an "mww_so" clip.
        if (isResponding() || mediaManager.alarmPlayer.isSounding() || ambientCapture.active) return false
        if (config.mwwSoloVerifier) {
            val mww = com.msp1974.vacompanion.wakeword.microwakeword.MwwObserver
            if (mww.verifierFired(time - MWW_SOLO_VERIFIER_BEFORE_MS, time + MWW_SOLO_VERIFIER_AFTER_MS) != true) return false
        }
        return true
    }

    // A firing only microWakeWord heard, as a detection of its own (mww_sozinho).
    private suspend fun handleMwwSoloWake(time: Long, peak: Float) {
        val detection = WakeWordEngineProvider.WakeWordDetection(
            MWW_SOLO_ID, "microWakeWord", true, peak, timestamp = time)
        if (isResponding()) return
        handleWakeWordDetection(detection)
    }

    // HA's verdicts on prerolls, by detection timestamp (preroll_wait).
    private val prerollVerdicts = java.util.concurrent.ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()

    private fun sendPreroll(detection: WakeWordEngineProvider.WakeWordDetection) {
        val wav = wakeClips.preroll() ?: return
        if (config.prerollWait) {
            // Old verdicts that never came are dropped, so the map stays small.
            val stale = System.currentTimeMillis() - 60_000
            prerollVerdicts.keys.removeAll { it < stale }
            prerollVerdicts[detection.timestamp] = CompletableDeferred()
        }
        runCatching {
            sendCustomEvent(WAKE_WORD_PREROLL_EVENT_TYPE, buildJsonObject {
                detectionJson(detection, null).forEach { (k, v) -> put(k, v) }
                put("sample_rate", config.sampleRate)
            }, wav)
        }.onFailure { Timber.e(it, "Unable to send the wake word preroll") }
    }

    private fun verifierJson(detection: WakeWordEngineProvider.WakeWordDetection) = buildJsonObject {
        put("score", detection.verifier?.score)
        put("threshold", config.verifierThresholdNow)
        put("mode", config.verifierMode)
        put("decision", verifierDecision(detection))
        put("ms", detection.verifier?.ms?.let { Math.round(it * 10) / 10.0 })
        put("model", detection.verifier?.model)
        if (config.mwwMode == "vote") put("mww_peak", mwwPeakBefore(detection)?.let { Math.round(it * 1000) / 1000.0 })
    }

    /**
     * A wake word heard while responding: reported to HA with the verifier's score (status
     * wake_word_interrupt), and turned down only in block mode with verifier_interrupt on.
     */
    private fun verifierAllowsInterrupt(detection: WakeWordEngineProvider.WakeWordDetection): Boolean {
        val decision = verifierDecision(detection)
        val blocked = decision == "blocked" && config.verifierInterrupt
        runCatching {
            sendStatus(buildJsonObject {
                put("wake_word_interrupt", buildJsonObject {
                    detectionJson(detection, null).forEach { (k, v) -> put(k, v) }
                    put("interrupted", !blocked)
                    put("verifier_interrupt", config.verifierInterrupt)
                })
            })
        }.onFailure { Timber.e(it, "Unable to send wake word interrupt status") }
        return !blocked
    }

    private fun reportBlockedWakeWord(detection: WakeWordEngineProvider.WakeWordDetection, by: String = "verifier") {
        val level = MicLevelMonitor.calibrated(
            microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb + config.levelOffsetDb
        )
        Timber.i("Wake word ${detection.wakeWord} (score ${detection.score}) blocked by the verifier: ${detection.verifier?.score} < ${config.verifierThresholdNow}")
        runCatching {
            sendStatus(buildJsonObject {
                put("wake_word_blocked", buildJsonObject {
                    put("event_id", detection.timestamp)
                    put("timestamp", isoNow())
                    put("wake_word", detection.wakeWord)
                    put("wake_word_id", detection.wakeWordId)
                    put("wake_score", detection.score)
                    put("verifier_score", detection.verifier?.score)
                    put("threshold", config.verifierThresholdNow)
                    put("ms", detection.verifier?.ms?.let { Math.round(it * 10) / 10.0 })
                    put("model", detection.verifier?.model)
                    put("music_playing", config.musicPlaying)
                    level?.let { put("level", it) }
                    put("blocked_by", by)
                    if (config.mwwMode == "vote") put("mww_peak", mwwPeakBefore(detection)?.let { Math.round(it * 1000) / 1000.0 })
                })
            })
        }.onFailure { Timber.e(it, "Unable to send blocked wake word status") }
        if (config.wakeWordClipsEnabled) {
            wakeClips.onDetected(detection.timestamp, detectionJson(detection, level))
            wakeClips.finish(detection.timestamp, if (by == "ha") "ha_blocked" else "verifier_blocked")
        }
    }

    private fun detectionJson(detection: WakeWordEngineProvider.WakeWordDetection, level: Float?) =
        buildJsonObject {
            put("event_id", detection.timestamp)
            put("timestamp", isoNow())
            put("wake_word", detection.wakeWord)
            put("wake_word_id", detection.wakeWordId)
            put("score", detection.score)
            put("threshold", config.effectiveWakeWordThreshold)
            put("music_playing", config.musicPlaying)
            put("audio_output", AudioOutputRouter.activeOutputId(context, config))
            level?.let { put("level", it) }
            // Background noise before the detection: raw microphone, and as the engine got it.
            microphone.level.floorDbfs()?.let { put("noise_floor_dbfs", it) }
            microphone.processedLevel.floorDbfs()?.let { put("noise_floor_proc_dbfs", it) }
            // The verifier's opinion, on frames that reached the threshold, and on near misses it
            // scored (not on manual wakes).
            if (detection.wakeWordId != "manual_wake" &&
                (detection.score >= config.effectiveWakeWordThreshold || detection.verifier != null)) {
                put("verifier", verifierJson(detection))
            }
        }

    // A wake word that rose but stayed under the threshold: report it (score, music, output) so
    // HA can tune the thresholds, and keep its audio as a "near_miss" clip for retraining.
    private fun handleNearMiss(detection: WakeWordEngineProvider.WakeWordDetection) {
        val level = MicLevelMonitor.calibrated(
            microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb + config.levelOffsetDb
        )
        Timber.i("Wake word near miss: ${detection.wakeWord} peaked at ${detection.score}, threshold ${config.effectiveWakeWordThreshold}${if (config.musicPlaying) " (music playing)" else ""}")
        // Over music, a near miss lowers it for a moment so the second try is heard.
        val ducked = config.nearMissDuckEnabled && config.sendspinStreaming && detection.score >= NEAR_MISS_DUCK_MIN_SCORE &&
            audioPipeline == null && !isResponding() && !ambientCapture.active
        if (ducked) {
            Timber.i("Near miss over music: lowering it for $NEAR_MISS_DUCK_MS ms")
            config.eventBroadcaster.notifyEvent(Event("nearMissDuck", "", NEAR_MISS_DUCK_MS))
        }
        val data = buildJsonObject {
            detectionJson(detection, level).forEach { (k, v) -> put(k, v) }
            put("ducked", ducked)
        }
        runCatching {
            sendStatus(buildJsonObject { put("wake_word_near_miss", data) })
        }.onFailure { Timber.e(it, "Unable to send wake word near miss") }
        if (config.wakeWordClipsEnabled && detection.score >= NEAR_MISS_CLIP_MIN_SCORE) {
            wakeClips.onDetected(detection.timestamp, data)
            wakeClips.finish(detection.timestamp, "near_miss")
        }
        // A strong near miss may still be this device's to answer, if the arbiter finds it was heard
        // far louder here than wherever the wake word was detected.
        if (audioPipeline == null && !isResponding()) {
            lastNearMiss = detection to level
            VacaUdpBroadcast.instance?.reportNearMiss(detection.score, level)
        }
    }

    private var lastNearMiss: Pair<WakeWordEngineProvider.WakeWordDetection, Float?>? = null

    // The arbiter gave this device a wake word it only near-missed: answer as if detected.
    private suspend fun answerNearMiss() {
        val (detection, level) = lastNearMiss ?: return
        lastNearMiss = null
        if (clientId.isEmpty() || audioPipeline != null || isResponding()) return
        Timber.i("Answering a near miss the arbiter gave this device (score ${detection.score})")
        sendWakeWordDetectionStatus(detection, level, answered = true)
        config.eventBroadcaster.notifyEvent(Event(EVENT_LOCAL_WAKE_WORD_DETECTED, "", ""))
        indicate(AssistIndicator.State.LISTENING)
        if (playWakeWordDetectionSound()) wakeClips.onBeep(detection.timestamp, System.currentTimeMillis() - detection.timestamp)
        if (config.screenOnWakeWord) {
            config.screenOn = true
            config.screenSaver = false
        }
        audioLogManager.onWakeWordDetected(detection.timestamp, detection.wakeWord, detection.score, level)
        startAudioPipeline(PipelineStartMode.WAKE_WORD_DETECTED, detection.timestamp)
    }

    // The on-screen indicator follows the assistant only when assist_indicator is on.
    private fun indicate(state: AssistIndicator.State) {
        AssistIndicator.set(if (config.assistIndicatorEnabled) state else AssistIndicator.State.IDLE)
    }

    /** Listen now, as if the wake word was heard (HA's "wake" action, the client app's talk button). */
    fun manualWake() {
        scope.launch {
            handleWakeWordDetection(WakeWordEngineProvider.WakeWordDetection(
                wakeWordId = "manual_wake",
                wakeWord = "Manual Wake",
                detected = true,
                score = 1.0f,
                timestamp = System.currentTimeMillis(),
            ))
        }
    }

    fun muteMicrophone(muted: Boolean) {
        runCatching {
            wakeWordHandler?.engine?.setMuted(muted)
        }.onFailure { e ->
            Timber.e(e, "Error setting wake word engine muted=$muted")
        }
    }


    suspend fun handleAudioStart(packet: WyomingPacket) {
        startAudioPipeline(PipelineStartMode.START_STREAM_TTS)
        audioPipeline?.processAudioPipelineMessage(packet)
    }

    suspend fun handleTranscribe(packet: WyomingPacket) {
        startAudioPipeline(PipelineStartMode.REQUESTED_BY_SERVER)
        audioPipeline?.processAudioPipelineMessage(packet)
    }

    @OptIn(ExperimentalAtomicApi::class)
    fun startAudioPipeline(
        startStage: PipelineStartMode,
        eventId: Long = System.currentTimeMillis(),
        // Audio kept since the wake word was heard; the pipeline streams it, then live audio.
        buffer: DetectionBuffer? = null,
    ) {
        if (audioPipeline != null) {
            audioPipeline?.stop()
            audioPipeline = null
        }
        // From the wake word already when there was one; a continued conversation starts here.
        if (startStage != PipelineStartMode.START_STREAM_TTS) {
            com.msp1974.vacompanion.audio.RequestAudio.start(eventId, requestAudioInfo())
        }
        audioPipeline = object: SatelliteAudioPipeline(context, scope, config, eventId, mediaManager, buffer?.frames ?: microphone.audio) {
            override fun sendMessage(packet: WyomingPacket) {
                sendSatelliteMessage(clientId, packet.type, packet.data, packet.payload)
            }

            override fun onStateChange(state: PipelineStage) {
                Timber.d("Audio pipeline state: $state")
                audioPipelineLastStateChange = System.currentTimeMillis()
                updateThinkingSound(state)
                indicate(AssistIndicator.forStage(state))
                // Past listening the kept audio is of no use any more.
                if (state.ordinal > PipelineStage.VOICE_STARTED.ordinal) {
                    cancelDetectionBuffer()
                    com.msp1974.vacompanion.audio.RequestAudio.endSpeech(pipelineId)
                }
                // Refresh the diagnostics mode (detect/stream). Without a wake word engine there
                // are no level updates to piggyback on, and the level drops to zero once the
                // pipeline stops listening.
                if (config.diagnosticsEnabled) {
                    val stoppedListening = state.ordinal > PipelineStage.VOICE_STARTED.ordinal
                    val noEngine = wakeWordHandler?.engine == null
                    sendDiagnostics(if (noEngine && stoppedListening) 0f else lastAudioLevel, lastDetectionLevel)
                }
            }

            override fun onAudioLevel(level: Float) {
                if (config.assistIndicatorEnabled) AssistIndicator.setLevel(level)
                // With a wake word engine running its own level updates already cover this.
                if (config.diagnosticsEnabled && wakeWordHandler?.engine == null) sendDiagnostics(level, lastDetectionLevel)
            }

            override fun onRequestTranscript(pipelineId: Long, text: String) {
                audioLogManager.onRequest(pipelineId, text)
                wakeClips.onTranscript(pipelineId, text)
            }

            override fun onResponseTranscript(pipelineId: Long, text: String) {
                audioLogManager.onResponse(pipelineId, text)
                wakeClips.onResponse(pipelineId, text)
            }

            override fun onErrorMessage(pipelineId: Long, text: String) {
                audioLogManager.onErrorResponse(pipelineId, text)
                wakeClips.onError(pipelineId, text)
            }

            override fun onFinish(reason: PipelineEndReason, continueConversation: Boolean) {
                Timber.i("Pipeline ended.  Restarting: $continueConversation")
                if (!closedBeforeSpeech) reopenedAfterHaAudio = false
                cancelDetectionBuffer()
                mediaManager.thinkingPlayer.stop()
                wakeClips.finish(pipelineId, wakeClips.outcomeFor(reason, pipelineId))
                finishRequestAudio(pipelineId, send = true)
                indicate(
                    if (reason == PipelineEndReason.ERRORED) AssistIndicator.State.ERROR else AssistIndicator.State.IDLE
                )
                // A continuing conversation keeps other devices ducked until it really finishes.
                // This device ducked the others when it won arbitration, so it always unducks them.
                if (!(reason == PipelineEndReason.END_OF_PIPELINE && continueConversation)) {
                    config.eventBroadcaster.notifyEvent(Event(VacaUdpBroadcast.EVENT_PIPELINE_COMPLETED, "", ""))
                }
                if (reason == PipelineEndReason.END_OF_PIPELINE) {
                    if (continueConversation) {
                        scope.launch {
                            while (mediaManager.voicePlayer.isRunning()) {
                                delay(10.milliseconds)
                            }
                            // A Bluetooth speaker is still playing the end of the reply when the
                            // player here finishes; opening the mic now would record it.
                            if (AudioOutputRouter.isBluetoothOutput(context, config)) {
                                delay(BLUETOOTH_TAIL_MS.milliseconds)
                            }
                            startAudioPipeline(PipelineStartMode.CONTINUE_CONVERSATION)
                        }
                        return
                    } else if (closedBeforeSpeech && !reopenedAfterHaAudio) {
                        // Audio from HA ended a continued conversation before the person could
                        // answer: listen again, once, unless HA (or a wake word) has meanwhile
                        // started another pipeline.
                        reopenedAfterHaAudio = true
                        val ended = this
                        scope.launch {
                            while (mediaManager.voicePlayer.isRunning()) {
                                delay(10.milliseconds)
                            }
                            if (AudioOutputRouter.isBluetoothOutput(context, config)) {
                                delay(BLUETOOTH_TAIL_MS.milliseconds)
                            }
                            delay(REOPEN_GRACE_MS.milliseconds)
                            if (audioPipeline === ended) {
                                Timber.i("Listening again: HA audio closed the conversation before any speech")
                                startAudioPipeline(PipelineStartMode.CONTINUE_CONVERSATION)
                            }
                        }
                        return
                    } else {
                        audioPipeline = null
                    }
                } else {
                    audioPipeline = null

                }
                if (reason == PipelineEndReason.ERRORED && config.wakeWordSound != "none") {
                    playErrorSound()
                }
            }

        }.also {
            it.run(startStage)
        }
    }

    private suspend fun handleStopWord() {
        if (audioPipeline != null && audioPipeline?.pipelineStage == PipelineStage.STREAMING_TTS) {
            audioPipeline?.stop()
            audioPipeline = null
        }

        if (mediaManager.alarmPlayer.isSounding()) {
            handleAlarmAction(false)
        }
    }

    fun stopAudioPipeline() {
        audioPipeline?.stop()
        audioPipeline = null
    }

    // *************************************************************************
    // Custom Events
    // *************************************************************************
    private suspend fun customEventHandler(clientId: String, packet: WyomingPacket) {
        val eventType = packet.getProp("event_type")

        when (eventType) {
            WyomingCustomEventType.ACTION -> handleAction(packet.getProp("action"), packet)
            WyomingCustomEventType.SETTINGS -> handleSettings(packet.getProp("settings"))
            WyomingCustomEventType.CAPABILITIES -> handleCapabilities(clientId)
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    private suspend fun handleAction(action: String, packet: WyomingPacket) {
        Timber.d("Action received: $action")
        runCatching {
            val payloadStr = packet.getProp("payload")
            when (action) {
                "play-media", "play", "pause", "stop", "set-volume" -> { handleMediaPlayerAction(action, payloadStr) }
                "toast-message" -> if (payloadStr.isNotEmpty()) {
                    val msg = Json.parseToJsonElement(payloadStr).jsonObject["message"]?.jsonPrimitive?.content ?: ""
                    BroadcastSender.sendBroadcast(context, BroadcastSender.TOAST_MESSAGE, msg)
                }
                "interrupt" -> {
                    Timber.d("Interrupt received - treating as stop word")
                    handleStopWord()
                    BroadcastSender.sendBroadcast(context, BroadcastSender.STOP_WORD_DETECTED)
                }
                "refresh" -> config.eventBroadcaster.notifyEvent(Event("refresh", "", ""))
                "capture_ambient" -> if (payloadStr.isNotEmpty()) {
                    val p = Json.parseToJsonElement(payloadStr).jsonObject
                    val session = p["session_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (session.isNotEmpty()) ambientCapture.start(
                        session,
                        p["minutes"]?.jsonPrimitive?.intOrNull ?: 10,
                        p["mode"]?.jsonPrimitive?.contentOrNull ?: "ambient",
                        p["count"]?.jsonPrimitive?.intOrNull ?: 10,
                    )
                }
                // HA drives the on-screen indicator outside interactions, e.g. during calibration:
                // {"state": "prompt", "seconds": N} shows "speak now" until cleared or N s pass,
                // {"state": "ack"} flashes "got it", {"state": "idle"} clears the prompt.
                "indicator" -> if (config.assistIndicatorEnabled && payloadStr.isNotEmpty()) {
                    val p = Json.parseToJsonElement(payloadStr).jsonObject
                    when (p["state"]?.jsonPrimitive?.contentOrNull) {
                        "prompt" -> AssistIndicator.prompt(p["seconds"]?.jsonPrimitive?.intOrNull ?: 60)
                        "ack" -> AssistIndicator.set(AssistIndicator.State.ACK)
                        "idle" -> {
                            AssistIndicator.prompt(0)
                            AssistIndicator.set(AssistIndicator.State.IDLE)
                        }
                    }
                }
                // {"seconds": N}: for the next N s (at most NO_BARGE_IN_MAX_SECONDS; 0 ends it now)
                // a wake word heard while the assistant speaks doesn't cut the reply.
                // {"event_id": N, "approved": bool}: HA's verdict on a preroll (preroll_wait, casa fork).
                "wake_word_verdict" -> {
                    val obj = if (payloadStr.isNotEmpty()) Json.parseToJsonElement(payloadStr).jsonObject else null
                    val id = obj?.get("event_id")?.jsonPrimitive?.longOrNull
                    val approved = obj?.get("approved")?.jsonPrimitive?.booleanOrNull
                    if (id != null && approved != null) prerollVerdicts[id]?.complete(approved)
                    Timber.i("Wake word verdict from HA: $id approved=$approved")
                }
                "no_barge_in" -> {
                    val seconds = if (payloadStr.isNotEmpty())
                        Json.parseToJsonElement(payloadStr).jsonObject["seconds"]?.jsonPrimitive?.intOrNull ?: 0
                    else 0
                    val s = seconds.coerceIn(0, NO_BARGE_IN_MAX_SECONDS)
                    noBargeInUntil = if (s > 0) System.currentTimeMillis() + s * 1000L else 0L
                    Timber.i("No barge-in for $s s")
                }
                // {"seconds": N} (1-120; 0 ends it): raw microphone, no effects nor ducking, fast
                // output_level; always ends by itself (see startMeasureMode).
                "measure_mode" -> {
                    val seconds = if (payloadStr.isNotEmpty())
                        Json.parseToJsonElement(payloadStr).jsonObject["seconds"]?.jsonPrimitive?.intOrNull ?: 0
                    else 0
                    if (seconds > 0) startMeasureMode(seconds.coerceAtMost(MEASURE_MODE_MAX_SECONDS))
                    else stopMeasureMode("stopped")
                }
                // {"kind": click|chirp|noise|pink|sweep, "stream": tts|music|alarm|notification,
                //  "level", "seconds", "id", "aec", "aec_delay_ms"} -> status test_result (see handlePlayTest)
                "play_test" -> scope.launch { handlePlayTest(payloadStr) }
                "capture_stop" -> {
                    val session = if (payloadStr.isNotEmpty())
                        Json.parseToJsonElement(payloadStr).jsonObject["session_id"]?.jsonPrimitive?.contentOrNull
                    else null
                    if (session.isNullOrEmpty() || session == ambientCapture.sessionId) ambientCapture.stop()
                }
                "get-logs" -> scope.launch { handleGetLogs(payloadStr) }
                // Managed (device owner) satellites: silent update from a URL, and giving the
                // ownership up so the phone is an ordinary phone again.
                "install_update" -> if (payloadStr.isNotEmpty()) {
                    val p = Json.parseToJsonElement(payloadStr).jsonObject
                    val url = p["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val sha = p["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val base = if (config.homeAssistantURL.isNotEmpty()) config.homeAssistantURL
                        else "http://${config.homeAssistantConnectedIP}:${config.homeAssistantHTTPPort}"
                    scope.launch { com.msp1974.vacompanion.device.ManagedDevice.installUpdate(context, url, sha, base) }
                }
                "release_device_owner" -> com.msp1974.vacompanion.device.ManagedDevice.release(context)
                // Managed satellites carry no personal accounts (removed, and new ones blocked).
                "remove_accounts" -> scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    com.msp1974.vacompanion.device.ManagedDevice.removeAccounts(context)
                }
                "wake" -> manualWake()
                // HA found the music player page out of service (e.g. Spotify: device not found).
                "reload-player" -> com.msp1974.vacompanion.utils.PlayerHost.reloadNow("asked by HA")
                "alarm" -> if (payloadStr.isNotEmpty()) {
                    val payload = Json.parseToJsonElement(payloadStr).jsonObject
                    handleAlarmAction(payload["activate"]?.jsonPrimitive?.booleanOrNull ?: false)
                }
                // HA added or changed custom files (sounds, alarms, wake words): fetch them now,
                // instead of only when the satellite starts. The list comes with the settings.
                "update-custom-files" -> scope.launch { customFilesLoader() }
                // A sound test from HA: the sound in use, played the way it plays for real.
                "play-sound" -> {
                    val test = SoundTest.parse(payloadStr)
                    if (test == null) Timber.w("Unknown sound test: $payloadStr")
                    else scope.launch { playSoundTest(test) }
                }
                "navigate" -> if (payloadStr.isNotEmpty()) {
                    // "url" (a full URL or a path in HA), or "path" as some callers send it.
                    val p = Json.parseToJsonElement(payloadStr).jsonObject
                    val url = (p["url"] ?: p["path"])?.jsonPrimitive?.content ?: ""
                    if (url.isNotEmpty()) config.eventBroadcaster.notifyEvent(Event("navigate", "", url))
                }
            }
        }.onFailure { Timber.e("Failed to handle custom action $action: $it") }
    }

    // Action "get-logs", optional payload: {"lines": 500, "level": "V|D|I|W|E|F", "request_id": "..."}.
    // Replies with a custom event of type "logs": data {timestamp, request_id, lines, level, error?}
    // and the log text (UTF-8) as the binary payload.
    private suspend fun handleGetLogs(payloadStr: String) {
        val req = if (payloadStr.isNotEmpty()) Json.parseToJsonElement(payloadStr).jsonObject else null
        val requestId = req?.get("request_id")?.jsonPrimitive?.contentOrNull ?: ""
        val lines = req?.get("lines")?.jsonPrimitive?.intOrNull ?: LogcatReader.DEFAULT_LINES
        val level = req?.get("level")?.jsonPrimitive?.contentOrNull ?: "V"

        try {
            val result = LogcatReader.read(lines, level)
            sendCustomEvent(WyomingCustomEventType.LOGS, buildJsonObject {
                put("timestamp", isoNow())
                put("request_id", requestId)
                put("lines", result.lines)
                put("level", result.level)
            }, result.text.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            sendCustomEvent(WyomingCustomEventType.LOGS, buildJsonObject {
                put("timestamp", isoNow())
                put("request_id", requestId)
                put("lines", 0)
                put("error", e.message ?: e.toString())
            })
        }
    }

    private suspend fun handleMediaPlayerAction(action: String, payloadStr: String) {
        withContext(Dispatchers.Main) {
            when (action) {
                "play-media" -> if (payloadStr.isNotEmpty()) {
                    val payload = Json.parseToJsonElement(payloadStr).jsonObject
                    val url = payload["url"]?.jsonPrimitive?.contentOrNull ?: ""
                    val volume = payload["volume"]?.jsonPrimitive?.floatOrNull ?: 90f
                    mediaManager.musicPlayer.play(url, volume)
                }
                "play" -> mediaManager.musicPlayer.resume()
                "pause" -> mediaManager.musicPlayer.pause()
                "stop" ->  mediaManager.musicPlayer.stop()
                "set-volume" -> if (payloadStr.isNotEmpty()) {
                    val volume = Json.parseToJsonElement(payloadStr).jsonObject["volume"]?.jsonPrimitive?.floatOrNull ?: 90f
                    if (config.sendspinPlaying) {
                        // Sendspin audio is what is playing, so it is the volume that is meant.
                        config.eventBroadcaster.notifyEvent(Event("sendspinSetVolume", "", volume))
                    } else {
                        mediaManager.musicPlayer.setVolume(volume)
                    }
                }
            }
        }
    }

    /** The alarm sound in use: a downloaded custom file, an asset, or the default. */
    private fun alarmUri(): String {
        val alarm = config.availableAlarms.find { it.id == config.alarmSound } ?: return "asset:///alarm/default.mp3"
        return if (alarm.custom) {
            java.io.File("${context.filesDir}/${CustomFileDownloader.CUSTOM_DIR}/${CustomFileDownloader.ALARMS_DIR}", alarm.filename).toUri().toString()
        } else {
            "asset:///alarm/${alarm.filename}"
        }
    }

    /**
     * Plays [test] (custom action "play-sound") and reports to HA (status "sound_test"):
     * "played", "none" (that sound is set to none) or "busy" (an interaction or a real alarm is
     * on - a test never plays over them). The looping sounds stop after the test's seconds.
     */
    private suspend fun playSoundTest(test: SoundTest) {
        val result = if (audioPipeline != null || isResponding() || mediaManager.alarmPlayer.isSounding()) {
            "busy"
        } else when (test.kind) {
            SoundTest.Kind.WAKE -> if (config.wakeWordSound == "none") "none" else {
                playWakeWordDetectionSound()
                "played"
            }
            SoundTest.Kind.THINKING -> {
                val loop = if (config.thinkingSound != "none") resolveWakeSoundUri(config.thinkingSound) else null
                val intro = if (config.thinkingIntroSound != "none") resolveWakeSoundUri(config.thinkingIntroSound) else null
                if (loop == null) "none" else {
                    mediaManager.thinkingPlayer.start(loop, intro, 0)
                    delay(test.seconds * 1000L)
                    mediaManager.thinkingPlayer.stop()
                    "played"
                }
            }
            // The alarm player only: no alarm setting is changed and the screen is left alone.
            SoundTest.Kind.ALARM -> {
                withContext(Dispatchers.Main) { mediaManager.alarmPlayer.start(alarmUri()) }
                delay(test.seconds * 1000L)
                withContext(Dispatchers.Main) { mediaManager.alarmPlayer.stop() }
                "played"
            }
        }
        val sound = when (test.kind) {
            SoundTest.Kind.WAKE -> config.wakeWordSound
            SoundTest.Kind.THINKING -> config.thinkingSound
            SoundTest.Kind.ALARM -> config.alarmSound
        }
        Timber.i("Sound test ${test.kind.id} ($sound): $result")
        runCatching {
            sendStatus(buildJsonObject {
                putJsonObject("sound_test") {
                    put("kind", test.kind.id)
                    put("sound", sound)
                    put("result", result)
                }
            })
        }
    }

    private suspend fun handleAlarmAction(enable: Boolean) {
        withContext(Dispatchers.Main) {
            if (enable) {
                mediaManager.alarmPlayer.start(alarmUri())
                config.eventBroadcaster.notifyEvent(Event("screenWake", "", ""))
            } else {
                mediaManager.alarmPlayer.stop()
            }
            sendSetting("alarm", enable)
        }
    }

    private fun handleSettings(settings: String) {
        config.processSettings(settings)
        config.initSettings = true
    }

    fun sendCapabilities() {
        handleCapabilities(clientId)
    }

    private fun handleCapabilities(clientId: String) {
        val capabilitiesBuilder = WyomingCapabilitiesBuilder(deviceManager)
        sendSatelliteMessage(clientId,"capabilities", capabilitiesBuilder.buildInfo())
        // HA asks for capabilities every ~30 s and after it reconnects: the player's state goes
        // with them, so HA never acts on a stale "player off" (e.g. after an HA restart).
        if (com.msp1974.vacompanion.utils.PlayerHost.state != com.msp1974.vacompanion.utils.PlayerHost.State.OFF) {
            sendPlayerStatus()
        }
        sendBtBattery()
        sendOutputStatus()
    }

    @Volatile private var lastPlayerPlayingSent: Boolean? = null

    // Echo cancellation per output: the output in use ("type:name", stable across reconnects).
    @Volatile private var currentOutputKey: String? = null

    private fun outputKey(): String? {
        val id = AudioOutputRouter.activeOutputId(context, config)
        val device = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == id } ?: return null
        return "${device.type}:${device.productName}"
    }

    /**
     * On an output change, applies what was last chosen for that output: echo cancellation (if
     * any was), and the calibration's echo reference delay and voice EQ (neutral if none).
     */
    private fun applyOutputAec() {
        val key = outputKey()
        WebRtcMicProcessor.renderDelayMs = config.aecDelayMs
        com.msp1974.vacompanion.audio.LayerVolume.voiceDigital = config.layerVolumeMode == "digital"
        com.msp1974.vacompanion.audio.LayerVolume.alarmDigital = config.alarmVolumeMode == "digital"
        com.msp1974.vacompanion.audio.LayerVolume.dbPerStep = config.layerDbPerStep
        if (key == null || key == currentOutputKey) return
        currentOutputKey = key
        config.outputAec(key)?.let { saved ->
            if (saved != config.echoCancellationEnabled) {
                Timber.i("Echo cancellation ${if (saved) "on" else "off"} for output $key (as last chosen there)")
                config.echoCancellationEnabled = saved
                sendSetting("echo_cancellation", saved)
            }
        }
        val delayMs = config.outputAecDelay(key) ?: 0
        if (delayMs != config.aecDelayMs) {
            Timber.i("Echo reference delay $delayMs ms for output $key")
            config.aecDelayMs = delayMs
        }
        sendSetting("aec_delay_ms", config.aecDelayMs)
        WebRtcMicProcessor.renderDelayMs = config.aecDelayMs
        val eq = config.outputVoiceEq(key) ?: ""
        if (eq != config.voiceEq) {
            Timber.i("Voice EQ '${eq}' for output $key")
            config.voiceEq = eq
        }
        sendSetting("voice_eq", config.voiceEq)
        val mode = config.outputLayerMode(key) ?: "step"
        if (mode != config.layerVolumeMode) {
            Timber.i("Layer volume mode '$mode' for output $key")
            config.layerVolumeMode = mode
        }
        com.msp1974.vacompanion.audio.LayerVolume.voiceDigital = config.layerVolumeMode == "digital"
        sendSetting("layer_volume_mode", config.layerVolumeMode)
        val alarmMode = config.outputAlarmMode(key) ?: "step"
        if (alarmMode != config.alarmVolumeMode) {
            Timber.i("Alarm volume mode '$alarmMode' for output $key")
            config.alarmVolumeMode = alarmMode
        }
        com.msp1974.vacompanion.audio.LayerVolume.alarmDigital = config.alarmVolumeMode == "digital"
        sendSetting("alarm_volume_mode", config.alarmVolumeMode)
        // HA keeps the calibration per speaker: it hears which output this is, and what it has,
        // on every change (and at each capabilities), even when nothing was saved for it.
        sendOutputStatus()
    }

    @Volatile private var volumeReportPaused = false
    @Volatile private var testRunning = false

    /**
     * status "output": the output in use ("type:name", as the app keeps settings by) and its
     * calibration. Sent on each output change and with every capabilities HA asks for (~30 s,
     * from WyomingTCPServer), so HA has it again after it restarts.
     */
    fun sendOutputStatus() {
        val key = currentOutputKey ?: outputKey() ?: return
        runCatching {
            sendStatus(buildJsonObject {
                putJsonObject("output") {
                    put("output_key", key)
                    put("output", AudioOutputRouter.activeOutputId(context, config))
                    put("output_type", if (AudioOutputRouter.isBluetoothOutput(context, config)) "bluetooth" else "other")
                    put("aec_delay_ms", config.aecDelayMs)
                    put("voice_eq", config.voiceEq)
                    put("layer_volume_mode", config.layerVolumeMode)
                    put("alarm_volume_mode", config.alarmVolumeMode)
                    put("layer_db_per_step", config.layerDbPerStep)
                }
            })
        }.onFailure { Timber.w(it, "Unable to send output status") }
    }

    // Battery of the connected Bluetooth speaker as Android knows it (often unknown for speakers).
    private val btBattery by lazy { com.msp1974.vacompanion.audio.BluetoothBattery(context) { sendBtBattery() } }

    private fun sendBtBattery() {
        runCatching {
            val reading = btBattery.read()
            sendStatus(buildJsonObject {
                if (reading == null) {
                    put("bt_battery", kotlinx.serialization.json.JsonNull)
                } else {
                    putJsonObject("bt_battery") {
                        put("nome", reading.name)
                        reading.level?.let { put("nivel", it) }
                    }
                }
            })
        }.onFailure { Timber.w("Unable to send Bluetooth battery: ${it.message}") }
    }

    private fun sendPlayerStatus() {
        runCatching {
            val playing = config.playerPlaying
            sendStatus(buildJsonObject {
                putJsonObject("player") {
                    put("state", com.msp1974.vacompanion.utils.PlayerHost.state.name.lowercase())
                    com.msp1974.vacompanion.utils.PlayerHost.lastError?.let { put("error", it) }
                    put("playing", playing)
                }
            })
            lastPlayerPlayingSent = playing
        }
    }

    // *************************************************************************
    // Send messages
    // *************************************************************************
    fun sendStatus(data: JsonObject) {
        sendCustomEvent(WyomingCustomEventType.STATUS, data)
    }

    // Sends every setting changed on the device that HA has not been told about. Anything that
    // cannot be sent yet (satellite not running) stays queued for the next time this is called.
    private fun sendPendingSettings() {
        if (state != SatelliteState.RUNNING) {
            if (config.pendingHaSettings.isNotEmpty()) {
                Timber.w("Settings not sent to HA yet (satellite $state): ${config.pendingHaSettings.keys}")
            }
            return
        }
        for (key in config.pendingHaSettings.keys.toList()) {
            val value = config.pendingHaSettings[key] ?: continue
            try {
                sendSetting(key, value)
                Timber.i("Sent setting to HA: $key=$value")
                // Only drop it if a newer value has not been queued in the meantime.
                config.pendingHaSettings.remove(key, value)
            } catch (e: Exception) {
                Timber.e("Failed to send setting $key to HA: $e")
            }
        }
    }

    fun sendSetting(name: String, value: Any) {
        sendCustomEvent(WyomingCustomEventType.SETTINGS, buildJsonObject {
            put("timestamp", isoNow())
            putJsonObject("settings") {
                when (value) {
                    is String -> put(name, value)
                    is Boolean -> put(name, value)
                    is Number -> put(name, value)
                    is JsonElement -> put(name, value)
                }
            }
        })
    }

    fun sendEvent(type: String, data: JsonObject, payload: ByteArray = ByteArray(0)) {
        sendSatelliteMessage(clientId, type, data, payload)
    }

    fun sendCustomEvent(type: String, data: JsonObject, payload: ByteArray = ByteArray(0)) {
        sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
            put(EVENT_TYPE, type)
            put("data", data)
        }, payload)
    }



    // *************************************************************************
    // ****
    // *************************************************************************
    @SuppressLint("DiscouragedApi")
    private suspend fun warmUpAudioResources() {
        withContext(Dispatchers.Main) {
            mediaManager.soundPlayer.preload("asset:///other/error.mp3".toUri())

            if (config.wakeWordSound != "none") {
                val newUri = resolveWakeSoundUri(config.wakeWordSound)

                if (newUri != null && newUri != currentWakeWordSoundUri) {
                    currentWakeWordSoundUri?.let { oldUri ->
                        mediaManager.soundPlayer.unload(oldUri)
                    }
                    mediaManager.soundPlayer.preload(newUri)
                    currentWakeWordSoundUri = newUri
                }
            } else {
                currentWakeWordSoundUri?.let { oldUri ->
                    mediaManager.soundPlayer.unload(oldUri)
                    currentWakeWordSoundUri = null
                }
            }
        }
    }

    // Every ~10 s of idle, the room's background noise (ambient_noise), so HA can follow it.
    // A window with listening, thinking, speaking or a room capture in it is skipped.
    private var ambientNoiseJob: Job? = null

    // Measure mode (measure_mode action): see audio.MeasureMode. Ends by itself after the time
    // asked, on measure_mode 0, when HA disconnects or when the satellite stops.
    private var measureJob: Job? = null

    private fun startMeasureMode(seconds: Int) {
        measureJob?.cancel()
        noBargeInUntil = 0L
        com.msp1974.vacompanion.audio.MeasureMode.set(true)
        val source = com.msp1974.vacompanion.audio.MeasureMode.sourceName(context)
        Timber.i("Measure mode for $seconds s ($source)")
        sendMeasureModeStatus(true, "started")
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val end = System.currentTimeMillis() + seconds * 1000L
        // K-weighted loudness of the raw microphone: over each report, and over everything since
        // what plays last changed (mic_loudness_int_db), so a whole song or answer can be compared.
        val loudLock = Any()
        val window = com.msp1974.vacompanion.audio.Measure.Loudness(16000)
        val integrated = com.msp1974.vacompanion.audio.Measure.Loudness(16000)
        val loudTap = com.msp1974.vacompanion.audio.RawMic.Tap { frame, _ ->
            synchronized(loudLock) { window.add(frame); integrated.add(frame) }
        }
        com.msp1974.vacompanion.audio.RawMic.addTap(loudTap)
        var lastPlaying: String? = null
        measureJob = scope.launch {
            try {
                while (System.currentTimeMillis() < end) {
                    delay(MEASURE_REPORT_MS)
                    if (clientId.isEmpty()) {
                        stopMeasureMode("disconnected", fromJob = true)
                        return@launch
                    }
                    val mic = microphone.level.medianDbfs(MEASURE_REPORT_MS) ?: continue
                    val playing = currentlyPlaying()
                    val (winDb, winS, intDb, intS) = synchronized(loudLock) {
                        if (playing != lastPlaying) { integrated.reset(); lastPlaying = playing }
                        val r = LoudnessReport(window.loudness, window.seconds, integrated.loudness, integrated.seconds)
                        window.reset()
                        r
                    }
                    val stream = com.msp1974.vacompanion.audio.TestTone.streamTypeFor(if (playing == "player" || playing == "none") "music" else playing)
                    runCatching {
                        sendStatus(buildJsonObject {
                            putJsonObject("output_level") {
                                put("measure_mode", true)
                                put("mic_source", source)
                                put("playing", playing)
                                put("mic_dbfs", Math.round(mic * 10) / 10f)
                                winDb?.let { put("mic_loudness_db", Math.round(it * 10) / 10f) }
                                put("loudness_s", Math.round(winS * 100) / 100f)
                                intDb?.let { put("mic_loudness_int_db", Math.round(it * 10) / 10f) }
                                put("loudness_int_s", Math.round(intS * 10) / 10f)
                                put("mic_peak_dbfs", Math.round((microphone.level.peakDbfs(MEASURE_REPORT_MS) ?: mic) * 10) / 10f)
                                com.msp1974.vacompanion.audio.RawMic.takeClipPct()?.let { put("mic_clip_pct", it) }
                                put("stream_volume", audio.getStreamVolume(stream))
                                put("stream_max", audio.getStreamMaxVolume(stream))
                                put("output", AudioOutputRouter.activeOutputId(context, config))
                                outputKey()?.let { put("output_key", it) }
                            }
                        })
                    }
                }
                stopMeasureMode("timeout", fromJob = true)
            } finally {
                com.msp1974.vacompanion.audio.RawMic.removeTap(loudTap)
                // Never left on, whatever ends this job.
                if (com.msp1974.vacompanion.audio.MeasureMode.active && measureJob === coroutineContext[Job]) {
                    com.msp1974.vacompanion.audio.MeasureMode.set(false)
                }
            }
        }
    }

    private data class LoudnessReport(val windowDb: Float?, val windowS: Float, val intDb: Float?, val intS: Float)

    private fun stopMeasureMode(reason: String, fromJob: Boolean = false) {
        val wasActive = com.msp1974.vacompanion.audio.MeasureMode.active
        com.msp1974.vacompanion.audio.MeasureMode.set(false)
        val job = measureJob
        measureJob = null
        if (!fromJob) job?.cancel()
        if (wasActive) {
            Timber.i("Measure mode ended ($reason)")
            sendMeasureModeStatus(false, reason)
        }
    }

    private fun sendMeasureModeStatus(active: Boolean, reason: String) {
        runCatching {
            sendStatus(buildJsonObject {
                putJsonObject("measure_mode") {
                    put("active", active)
                    put("mic_source", if (active) com.msp1974.vacompanion.audio.MeasureMode.sourceName(context) else "normal")
                    put("reason", reason)
                }
            })
        }
    }

    private fun currentlyPlaying(): String = when {
        mediaManager.voicePlayer.isPlaying() -> "tts"
        mediaManager.alarmPlayer.isSounding() -> "alarm"
        config.sendspinStreaming || config.musicPlayerPlaying -> "music"
        config.playerPlaying -> "player"
        else -> "none"
    }

    /**
     * play_test: a test sound (audio.TestTone), answered with status test_result carrying the
     * same "id" HA sent. "sweep" and "aec" need measure mode on (raw microphone); "aec" is for the
     * music layer only. A refusal is a test_result too, with "error", so HA never waits for it.
     */
    private suspend fun handlePlayTest(payloadStr: String) {
        val p = runCatching { if (payloadStr.isNotEmpty()) Json.parseToJsonElement(payloadStr).jsonObject else null }.getOrNull()
        val kind = p?.get("kind")?.jsonPrimitive?.contentOrNull?.takeIf { it in listOf("click", "chirp", "noise", "pink", "sweep") } ?: "click"
        val stream = p?.get("stream")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it in listOf("tts", "music", "alarm", "notification") } ?: "tts"
        val level = (p?.get("level")?.jsonPrimitive?.floatOrNull ?: 0.1f).coerceIn(0f, 1f)
        val seconds = (p?.get("seconds")?.jsonPrimitive?.floatOrNull ?: 2f).coerceIn(0.5f, 10f)
        val id = p?.get("id")?.jsonPrimitive?.contentOrNull?.take(64)
        val aec = p?.get("aec")?.jsonPrimitive?.booleanOrNull ?: false
        val aecDelay = (p?.get("aec_delay_ms")?.jsonPrimitive?.floatOrNull?.toInt() ?: config.aecDelayMs).coerceIn(0, 1000)
        // "step": the layer's Android volume step for this test only (restored after it).
        val step = p?.get("step")?.jsonPrimitive?.floatOrNull?.toInt()
        // "apply_player_gain": the music test also gets the player's current digital volume.
        val playerGain = if (p?.get("apply_player_gain")?.jsonPrimitive?.booleanOrNull == true && stream == "music")
            com.msp1974.vacompanion.sendspin.SendspinAudioOutput.lastGain else null
        val busy = when {
            testRunning -> "test in progress"
            audioPipeline != null && isResponding() -> "conversation in progress"
            currentlyPlaying() != "none" -> "already playing ${currentlyPlaying()}"
            (kind == "sweep" || aec) && !com.msp1974.vacompanion.audio.MeasureMode.active -> "measure_mode_off"
            aec && stream != "music" -> "aec_needs_music"
            aec && kind !in listOf("noise", "pink", "sweep") -> "aec_needs_noise_pink_or_sweep"
            else -> null
        }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val type = com.msp1974.vacompanion.audio.TestTone.streamTypeFor(stream)
        val outputId = AudioOutputRouter.activeOutputId(context, config)
        var usedStep = audio.getStreamVolume(type)
        val result = if (busy != null) {
            buildJsonObject { put("kind", kind); put("stream", stream); if (aec) put("aec", true); put("error", busy) }
        } else {
            val previous = audio.getStreamVolume(type)
            val wanted = step?.coerceIn(0, audio.getStreamMaxVolume(type))
            testRunning = true
            try {
                if (wanted != null && wanted != previous) {
                    volumeReportPaused = true
                    runCatching { audio.setStreamVolume(type, wanted, 0) }
                }
                usedStep = audio.getStreamVolume(type)
                com.msp1974.vacompanion.audio.TestTone.play(
                    context, config, kind, stream, (level * (playerGain ?: 1f)).coerceIn(0f, 1f), seconds, aec, aecDelay, config.voiceEq,
                )
            } finally {
                // Always back to the step before, however the test ends (error, cancelled, measure
                // mode over): a test never leaves the device louder.
                if (wanted != null && wanted != previous) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { audio.setStreamVolume(type, previous, 0) }
                        // The observer hears about it on the main thread a moment later: wait for that.
                        delay(VOLUME_REPORT_SETTLE_MS)
                        volumeReportPaused = false
                    }
                }
                testRunning = false
            }
        }
        runCatching {
            sendStatus(buildJsonObject {
                putJsonObject("test_result") {
                    id?.let { put("id", it) }
                    result.forEach { (k, v) -> put(k, v) }
                    put("output", outputId)
                    put("output_type", if (AudioOutputRouter.isBluetoothOutput(context, config)) "bluetooth" else "other")
                    outputKey()?.let { put("output_key", it) }
                    playerGain?.let { put("player_gain", Math.round(it * 1000) / 1000f) }
                    put("stream_volume", usedStep)
                    put("stream_max", audio.getStreamMaxVolume(type))
                }
            })
        }.onFailure { Timber.w(it, "Unable to send test result") }
    }

    // Volume diagnostics (volume_diagnostics on): every second while something plays, what is
    // playing, its digital level when the app writes it, the Android volume step, the output, and
    // the RAW microphone level (before noise gate, WebRTC and mic gain) - i.e. how loud the device
    // really sounds in the room; plus a summary at the end of each spoken reply.
    private var outputLevelJob: Job? = null

    private fun startOutputLevel() {
        outputLevelJob?.cancel()
        outputLevelJob = scope.launch {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            var ttsSeconds = 0
            var ttsMicSum = 0.0
            var ttsMicPeak = -100f
            var ttsOutSum = 0.0
            var ttsOutSeconds = 0
            var ttsOutPeak = -100f
            while (true) {
                delay(1_000)
                val on = config.volumeDiagnostics
                com.msp1974.vacompanion.audio.OutputLevel.enabled = on
                if (!on || clientId.isEmpty() || com.msp1974.vacompanion.audio.MeasureMode.active) { ttsSeconds = 0; continue }
                val playing = when {
                    mediaManager.voicePlayer.isPlaying() -> "tts"
                    mediaManager.alarmPlayer.isSounding() -> "alarm"
                    config.sendspinStreaming || config.musicPlayerPlaying -> "music"
                    config.playerPlaying -> "player"
                    else -> "none"
                }
                if (playing != "tts" && ttsSeconds > 0) {
                    runCatching {
                        sendStatus(buildJsonObject {
                            putJsonObject("output_level") {
                                put("summary", true)
                                put("playing", "tts")
                                put("duration_s", ttsSeconds)
                                put("mic_dbfs_mean", Math.round(ttsMicSum / ttsSeconds * 10) / 10f)
                                put("mic_dbfs_peak", Math.round(ttsMicPeak * 10) / 10f)
                                if (ttsOutSeconds > 0) {
                                    put("out_dbfs_mean", Math.round(ttsOutSum / ttsOutSeconds * 10) / 10f)
                                    put("out_dbfs_peak", Math.round(ttsOutPeak * 10) / 10f)
                                }
                            }
                        })
                    }.onFailure { Timber.w(it, "Unable to send output level summary") }
                    ttsSeconds = 0; ttsMicSum = 0.0; ttsMicPeak = -100f
                    ttsOutSum = 0.0; ttsOutSeconds = 0; ttsOutPeak = -100f
                }
                val out = when (playing) {
                    "tts" -> com.msp1974.vacompanion.audio.OutputLevel.take("tts")
                    "music" -> com.msp1974.vacompanion.audio.OutputLevel.take("music")
                    else -> null
                }
                if (playing == "none") continue
                val mic = microphone.level.medianDbfs(1_000) ?: continue
                val micPeak = microphone.level.peakDbfs(1_000) ?: mic
                val stream = when (playing) {
                    "tts" -> AudioManager.STREAM_NOTIFICATION
                    "alarm" -> AudioManager.STREAM_ALARM
                    else -> AudioManager.STREAM_MUSIC
                }
                val outputId = AudioOutputRouter.activeOutputId(context, config)
                val outputType = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.id == outputId }?.type.let { t ->
                        when (t) {
                            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_SPEAKER,
                            AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth"
                            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "speaker"
                            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                            AudioDeviceInfo.TYPE_LINE_ANALOG -> "wired"
                            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
                            else -> "other"
                        }
                    }
                if (playing == "tts") {
                    ttsSeconds++
                    ttsMicSum += mic
                    ttsMicPeak = maxOf(ttsMicPeak, micPeak)
                    out?.let { ttsOutSum += it.first; ttsOutSeconds++; ttsOutPeak = maxOf(ttsOutPeak, it.second) }
                }
                runCatching {
                    sendStatus(buildJsonObject {
                        putJsonObject("output_level") {
                            put("playing", playing)
                            put("mic_dbfs", Math.round(mic * 10) / 10f)
                            put("mic_peak_dbfs", Math.round(micPeak * 10) / 10f)
                            com.msp1974.vacompanion.audio.RawMic.takeClipPct()?.let { put("mic_clip_pct", it) }
                            out?.let {
                                put("out_dbfs", Math.round(it.first * 10) / 10f)
                                put("out_peak_dbfs", Math.round(it.second * 10) / 10f)
                            }
                            put("stream_volume", audio.getStreamVolume(stream))
                            put("stream_max", audio.getStreamMaxVolume(stream))
                            put("output", outputId)
                            put("output_type", outputType)
                            outputKey()?.let { put("output_key", it) }
                        }
                    })
                }.onFailure { Timber.w(it, "Unable to send output level") }
            }
        }
    }

    private fun startAmbientNoise() {
        ambientNoiseJob?.cancel()
        ambientNoiseJob = scope.launch {
            var idleS = 0
            var own = false
            while (true) {
                delay(1_000)
                val idle = clientId.isNotEmpty() && audioPipeline == null && !arbitratingWakeWord &&
                    !ambientCapture.active
                if (!idle) { idleS = 0; own = false; continue }
                idleS++
                own = own || config.musicPlaying || mediaManager.voicePlayer.isPlaying() ||
                    mediaManager.alarmPlayer.isSounding() || System.currentTimeMillis() < soundEffectFinishTime
                if (idleS * 1000L < MicLevelMonitor.AMBIENT_WINDOW_MS) continue
                val raw = microphone.level.medianDbfs(MicLevelMonitor.AMBIENT_WINDOW_MS)
                val proc = microphone.processedLevel.medianDbfs(MicLevelMonitor.AMBIENT_WINDOW_MS)
                if (raw != null) {
                    runCatching {
                        sendStatus(buildJsonObject {
                            putJsonObject("ambient_noise") {
                                put("dbfs", Math.round(raw * 10) / 10f)
                                proc?.let { put("proc_dbfs", Math.round(it * 10) / 10f) }
                                put("music_playing", config.musicPlaying)
                                put("own_playback", own)
                            }
                        })
                    }.onFailure { Timber.w(it, "Unable to send ambient noise") }
                }
                idleS = 0
                own = false
            }
        }
    }

    private val btKeepAlive by lazy { BluetoothKeepAlive(context, config, scope) }

    // Request audio variants (audio.RequestAudio): what each request carries, and where it goes.
    private fun requestAudioInfo() = buildJsonObject {
        currentOutputKey?.let { put("output_key", it) }
        put("echo_cancellation", config.echoCancellationEnabled)
        put("mic_source", config.micSource)
    }

    private fun setUpRequestAudio() {
        com.msp1974.vacompanion.audio.RequestAudio.withReference = config.requestAudioReference
        com.msp1974.vacompanion.audio.RequestAudio.enabled = config.requestAudioVariants
        com.msp1974.vacompanion.audio.RequestAudio.deliver = { meta, wav ->
            sendCustomEvent(REQUEST_AUDIO_EVENT_TYPE, meta, wav)
        }
    }

    private fun finishRequestAudio(eventId: Long, send: Boolean) {
        scope.launch(Dispatchers.IO) { com.msp1974.vacompanion.audio.RequestAudio.finish(eventId, send) }
    }

    suspend fun startSensorMonitor() {
        setUpRequestAudio()
        // A crash before this start (the app restarted itself): tell HA once (status app_crash).
        scope.launch {
            delay(APP_CRASH_REPORT_DELAY_MS)
            com.msp1974.vacompanion.utils.CrashRecord.take(context)?.let { crash ->
                Timber.w("Reporting the last crash to HA: $crash")
                runCatching { sendStatus(buildJsonObject { put("app_crash", crash) }) }
            }
        }
        startAmbientNoise()
        startOutputLevel()
        applyOutputAec()
        btKeepAlive.start()
        btBattery.start()
        sensorJob = scope.launch {
            deviceManager.sensors.collect { data ->
                val data = buildJsonObject {
                    put("timestamp", Date().toString())
                    putJsonObject("sensors") {
                        // TODO: Use a formalized sensor mapping schema instead of manual type checking and casting.
                        data.forEach { (key, value) ->
                            when (value) {
                                is Boolean -> put(key, value)
                                is Number -> put(key, value.toFloat())
                                else -> {
                                    if (Helpers.isNumber(value.toString())) {
                                        put(key, value.toString().toFloat())
                                    } else {
                                        put(key, value.toString())
                                    }
                                }
                            }
                        }
                    }
                }
                sendStatus(data)
            }
        }
        scope.launch {
            deviceManager.sensorsManager.requestSensorUpdates()
            startMotionDetection(delay=2)
        }


    }

    suspend fun startMotionDetection(delay: Int = 0) {
        // Start motion sensor
        if (deviceInfo.hardware.hasFrontCamera) {
            if (config.motionDetectionMode != "none") {
                if (deviceManager.camera.currentAvailability() == CameraAvailability.NO_PERMISSION) {
                    Timber.w("Motion detection enabled but camera permission not granted, requesting")
                    BroadcastSender.sendBroadcast(context, BroadcastSender.OPEN_PERMISSION_SCREEN, Manifest.permission.CAMERA)
                    return
                }
                delay(delay.seconds)  // Add delay to camera start to let app start up
                // Reuse the existing detector rather than leaking it - this can be called again
                // (e.g. on screenOn) while one is already running.
                if (motionTask == null) {
                    motionTask = MotionDetector(deviceManager.camera, config)
                }
                motionTask?.start()
            }
        }
    }

    suspend fun stopMotionDetection() {
        motionTask?.stop()
        motionTask?.release()
        motionTask = null
    }

    suspend fun stopSensors() {
        sensorJob?.cancel()
        outputLevelJob?.cancel()
        ambientNoiseJob?.cancel()
        btKeepAlive.stop()
        btBattery.stop()
        stopMotionDetection()
    }

    fun sendDiagnostics(audioLevel: Float, detectionLevel: Float) {
        lastAudioLevel = audioLevel
        lastDetectionLevel = detectionLevel
        val wakeWordName = if (config.wakeWord == "") "None" else config.wakeWord.replace("_", " ").capitalizeWords()
        if (config.diagnosticsEnabled) {
            val data = DiagnosticInfo(
                show = config.diagnosticsEnabled,
                engine = config.wakeWordEngine,
                audioLevel = AudioDSP().linearToDbfs(audioLevel),
                detectionLevel = detectionLevel * 10,
                detectionThreshold = config.wakeWordThreshold * 10,
                wakeWord = wakeWordName,
                muted = config.isMuted,
                // Detecting only applies while a wake word engine is actually running - with no
                // wake word set the mic is only open to stream, so otherwise nothing is shown.
                mode = if (audioPipeline?.isListening == true) {
                    AudioRouteOption.STREAM
                } else if (wakeWordHandler?.state == WakeWordHandlerState.RUNNING && wakeWordHandler?.engine != null) {
                    AudioRouteOption.DETECT
                } else {
                    AudioRouteOption.NONE
                },
                motionDetectionMode = config.motionDetectionMode,
                activeMic = AudioInRouter.activeMicInput,
                recordingWakewordEnabled = config.recordingWakewordEnabled,
                audioLog = audioLogManager.getLog()
            )
            val event = Event("diagnosticStats", "", data)
            config.eventBroadcaster.notifyEvent(event)
        }
    }

    override fun onEventTriggered(event: Event) {
        when (event.eventName) {
            VacaUdpBroadcast.EVENT_NEAR_MISS_WON -> scope.launch { answerNearMiss() }
            // The hosted music player (player_url) is lowered like Sendspin while the assistant
            // listens or speaks, and restored when the conversation ends.
            EVENT_LOCAL_WAKE_WORD_DETECTED ->
                com.msp1974.vacompanion.utils.PlayerHost.duck(true, (config.duckingVolume / 50f).coerceIn(0f, 1f))
            EVENT_LOCAL_WAKE_WORD_DISMISSED, VacaUdpBroadcast.EVENT_PIPELINE_COMPLETED ->
                com.msp1974.vacompanion.utils.PlayerHost.duck(false, 1f)
            "playerState" -> sendPlayerStatus()
            // A line from the music player page (or why the app reloaded it), kept by HA.
            "playerLog" -> runCatching {
                sendStatus(buildJsonObject {
                    putJsonObject("player_log") {
                        put("timestamp", isoNow())
                        put("message", event.newValue as? String ?: "")
                        put("state", com.msp1974.vacompanion.utils.PlayerHost.state.name.lowercase())
                    }
                })
            }
            // Echo cancellation changed (HA, the settings screen or an output change): remember it
            // for the output in use, and reopen the microphone (idle only) so it applies now.
            "echoCancellationEnabled" -> {
                currentOutputKey?.let { config.setOutputAec(it, config.echoCancellationEnabled) }
                scope.launch {
                    if (audioPipeline == null && !isResponding()) restartWakeWordDetection()
                }
            }
            // Calibration results for the output in use: remember them there; the delay applies now.
            "aecDelayMs" -> {
                currentOutputKey?.let { config.setOutputAecDelay(it, config.aecDelayMs) }
                WebRtcMicProcessor.renderDelayMs = config.aecDelayMs
                Timber.i("Echo reference delay set to ${config.aecDelayMs} ms (output $currentOutputKey)")
                sendOutputStatus()
            }
            "voiceEq" -> {
                currentOutputKey?.let { config.setOutputVoiceEq(it, config.voiceEq) }
                Timber.i("Voice EQ set to '${config.voiceEq}' (output $currentOutputKey)")
                sendOutputStatus()
            }
            "layerVolumeMode" -> {
                currentOutputKey?.let { config.setOutputLayerMode(it, config.layerVolumeMode) }
                com.msp1974.vacompanion.audio.LayerVolume.voiceDigital = config.layerVolumeMode == "digital"
                Timber.i("Voice layer volume mode set to ${config.layerVolumeMode} (output $currentOutputKey)")
                sendOutputStatus()
            }
            "alarmVolumeMode" -> {
                currentOutputKey?.let { config.setOutputAlarmMode(it, config.alarmVolumeMode) }
                com.msp1974.vacompanion.audio.LayerVolume.alarmDigital = config.alarmVolumeMode == "digital"
                Timber.i("Alarm volume mode set to ${config.alarmVolumeMode} (output $currentOutputKey)")
                sendOutputStatus()
            }
            // Playing started or stopped: tell HA at once, not only at the next capabilities.
            "playerNowPlaying" -> if (config.playerPlaying != lastPlayerPlayingSent) sendPlayerStatus()
            // Another device heard the user much louder and answers instead: stop this one.
            VacaUdpBroadcast.EVENT_TAKEN_OVER -> scope.launch {
                audioPipeline?.stop()
                audioPipeline = null
                indicate(AssistIndicator.State.IDLE)
            }
            // A setting changed on the device (Configuration screen): tell HA, under its settings key.
            "sendSettingToHA" -> sendPendingSettings()
            "requestSettings" -> {
                scope.launch {
                    if (clientId != "") {
                        sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
                            put(EVENT_TYPE, WyomingCustomEventType.SETTINGS)
                        })
                    }
                }
            }
            // The selected audio devices (-1 = automatic), whoever changed them - HA or the
            // on-device settings.
            "audioInputId", "audioOutputId" -> sendAudioSettingsIfChanged()
            // Granted after the satellite started (it is not requested outside onboarding), so
            // the wake word engine was skipped at startup - start it now.
            // Camera granted after startup - motion detection was skipped without it.
            "hasCameraPermission" -> {
                if (event.newValue == true) scope.launch { startMotionDetection() }
            }
            "recordAudioPermissionGranted" -> {
                if (wakeWordHandler?.state != WakeWordHandlerState.RUNNING) {
                    scope.launch { restartWakeWordDetection() }
                }
            }
            "playRecording" -> {
                (event.newValue as? Long)?.let { eventId ->
                    audioLogManager.playRecording(eventId)
                }
                sendDiagnostics(0f, 0f)
            }
            "toggleRecording" -> {
                config.recordingWakewordEnabled = !config.recordingWakewordEnabled
                sendDiagnostics(0f, 0f)
            }
        }
    }

    companion object {
        const val WAKE_WORD_CLIP_EVENT_TYPE = "wake_word_clip"
        const val WAKE_WORD_PREROLL_EVENT_TYPE = "wake_word_preroll"
        // Vote mode: how far back the microWakeWord peak may be to rescue a detection.
        const val MWW_VOTE_WINDOW_MS = 2_000L
        const val MWW_VOTE_POLL_MS = 50L
        // mww_sozinho (casa fork): id of a wake only microWakeWord heard, and the window its verifier must fire in.
        const val MWW_SOLO_ID = "mww"
        const val MWW_SOLO_VERIFIER_BEFORE_MS = 300L
        const val MWW_SOLO_VERIFIER_AFTER_MS = 500L
        const val REQUEST_AUDIO_EVENT_TYPE = "request_audio"
        // How late a Bluetooth speaker plays (A2DP buffering): wait this long after the reply
        // ends before listening again in a continued conversation.
        const val BLUETOOTH_TAIL_MS = 400L
        // Settings from HA right after connecting: waits before giving up, and start attempts.
        const val SETTINGS_WAIT_MS = 30_000L
        const val SATELLITE_START_ATTEMPTS = 3
        // Longest window HA can ask for in which the assistant's speech isn't interrupted.
        const val NO_BARGE_IN_MAX_SECONDS = 120
        // Measure mode: longest time HA can ask for, and how often it reports.
        const val MEASURE_MODE_MAX_SECONDS = 120
        const val MEASURE_REPORT_MS = 250L
        const val VOLUME_REPORT_SETTLE_MS = 600L
        const val APP_CRASH_REPORT_DELAY_MS = 5000L
        // Pause before listening again after HA audio closed a conversation, so that HA, if it is
        // itself asking to listen, goes first.
        const val REOPEN_GRACE_MS = 700L
        // Near misses at or above this score also send their audio (when wake_word_clips is on).
        const val NEAR_MISS_CLIP_MIN_SCORE = 0.3f
        const val NEAR_MISS_DUCK_MIN_SCORE = 0.25f
        const val NEAR_MISS_DUCK_MS = 3_000L
        const val EVENT_LOCAL_WAKE_WORD_DETECTED = "localWakeWordDetected"
        // An output was connected or removed: players re-resolve their preferred output.
        const val EVENT_AUDIO_ROUTE_CHANGED = "audioRouteChanged"
        const val EVENT_LOCAL_WAKE_WORD_DISMISSED = "localWakeWordDismissed"
        fun isoNow(): String = DateTimeFormatter.ISO_INSTANT.format(Instant.now())

        private const val AUDIO_DEVICE_DEBOUNCE_MS = 1000L

        // Bounds on automatic recovery after the wake word engine fails on its own - see
        // handleWakeWordEngineFailure().
        private const val MAX_WAKE_WORD_ENGINE_RESTART_ATTEMPTS = 3
        private const val WAKE_WORD_ENGINE_RESTART_DELAY_MS = 2000L
    }
}
