package com.msp1974.vacompanion.settings

import com.msp1974.vacompanion.audio.MicGate
import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.WakeLevelCalibration
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Build.UNKNOWN
import android.provider.Settings.Secure
import androidx.preference.PreferenceManager
import androidx.core.content.edit
import com.google.android.gms.common.util.ClientLibraryUtils.getPackageInfo
import com.msp1974.vacompanion.data.AvailableAlarm
import com.msp1974.vacompanion.data.AvailableWakeSound
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventNotifier
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Helpers.Companion.round
import com.msp1974.vacompanion.utils.Logger
import com.msp1974.vacompanion.wakeword.AvailableWakeWordsType
import kotlinx.serialization.json.*
import java.util.UUID
import javax.inject.Inject
import kotlin.properties.Delegates
import kotlin.reflect.KProperty

enum class BackgroundTaskStatus {
    NOT_STARTED,
    STARTING,
    STARTED,
}

enum class PageLoadingStage {
    NOT_STARTED,
    STARTED,
    AUTHORISING,
    AUTHORISED,
    LOADED,
    AUTH_FAILED,
    AUTH_REQUIRED,
    ERROR
}

class APPConfig @Inject constructor(val context: Context) {
    private val sharedPrefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
    private val log = Logger()
    private val firebase = FirebaseManager.getInstance(context)
    var eventBroadcaster: EventNotifier
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        onSharedPreferenceChangedListener(prefs, key)
    }

    init {
        sharedPrefs.registerOnSharedPreferenceChangeListener(prefListener)
        eventBroadcaster = EventNotifier()
    }

    // Constant values
    val name = NAME
    //val version = getPackageInfo(context, context.packageName)?.versionName.toString()
    val serverPort = SERVER_PORT

    // Versions
    var integrationVersion: String = "0.0.0"
    var minRequiredApkVersion: String = getPackageInfo(context, context.packageName)?.versionName.toString()


    // In memory only settings
    var accessToken: String = ""
    var tokenExpiry: Long = 0


    var initSettings: Boolean = false
    var homeAssistantConnectedIP: String = ""
    var homeAssistantHTTPPort: Int = DEFAULT_HA_HTTP_PORT
    var homeAssistantURL: String = ""
    var homeAssistantDashboard: String = ""

    var sampleRate: Int = 16000
    var audioChannels: Int = 1
    var audioWidth: Int = 2

    //var connectionCount: Int = 0
    var currentActivity: String = ""
    var backgroundTaskRunning: Boolean = false
    var backgroundTaskStatus: BackgroundTaskStatus = BackgroundTaskStatus.NOT_STARTED
    var isRunning: Boolean = false
    var cameraStreamActive: Boolean = false

    // True while Sendspin audio is being streamed to this device. Set by SendspinPlayer so other
    // components (e.g. a set-volume action) can tell whether Sendspin is the thing playing.
    @Volatile
    var sendspinPlaying: Boolean = false
    var settingsOpen: Boolean = false

    // Whether each optional service is actually up (as opposed to just enabled in the settings),
    // set by its manager and shown in Device Info.
    var rtspServerRunning: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }
    var sendspinRunning: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Port the Sendspin player is listening on (it takes the first free one from a small range, so
    // it isn't fixed); 0 while the player isn't running. Set by SendspinManager.
    @Volatile
    var sendspinPort: Int = 0

    // Settings changed on the device (Configuration screen) that Home Assistant has not been told
    // about yet, by HA settings key. Latest value wins; the Satellite sends them as soon as it is
    // running, so a change made while HA is disconnected is not lost.
    val pendingHaSettings = java.util.concurrent.ConcurrentHashMap<String, Any>()

    // True while the Bluetooth proxy cannot scan because system Location is off. Set by the scanner.
    var bluetoothProxyLocationOff: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }
    var bluetoothProxyRunning: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var hasRecordAudioPermission: Boolean = false
    var hasPostNotificationPermission: Boolean = false
    var hasWriteExternalStoragePermission: Boolean = false

    // Delegates.observable (unlike its siblings above) so CameraController and the foreground
    // service can react immediately to a permission grant/revoke rather than only on next bind.
    var hasCameraPermission: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var ignoreSSLErrors: Boolean = alwaysIgnoreSSLErrors

    var availableWakeWords: AvailableWakeWordsType? = null
    var availableWakeSounds: List<AvailableWakeSound> = emptyList()
    var availableAlarms: List<AvailableAlarm> = emptyList()

    //In memory settings with change notification
    var useAdvancedGain: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWordEngine: String by Delegates.observable("openwakeword") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWord: String by Delegates.observable(DEFAULT_WAKE_WORD) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWordSound: String by Delegates.observable(DEFAULT_WAKE_WORD_SOUND) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var alarmSound: String by Delegates.observable(DEFAULT_ALARM_SOUND) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rawProximitySensorThreshold: Int by Delegates.observable(DEFAULT_RAW_PROXIMITY_THRESHOLD) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWordThreshold: Float by Delegates.observable(DEFAULT_WAKE_WORD_THRESHOLD) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var continueConversation: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var notificationVolume: Int by Delegates.observable(DEFAULT_NOTIFICATION_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var musicVolume: Int by Delegates.observable(DEFAULT_MUSIC_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var alarmVolume: Int by Delegates.observable(DEFAULT_ALARM_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var duckingVolume: Int by Delegates.observable(DEFAULT_DUCKING_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Home Assistant area this device is in, pushed by HA. Used to scope VACA UDP broadcasts.
    var area: String
        get() = this.sharedPrefs.getString("area", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("area", value.trim()) }

    // Which devices this one ducks with: those in the same HA [DUCK_SCOPE_AREA] (default), those set
    // to the same custom [duckZone], or none at all ([DUCK_SCOPE_DISABLED]). On-device preference
    // that HA can also push.
    var duckScope: String
        get() = this.sharedPrefs.getString("duck_scope", DUCK_SCOPE_AREA)
            ?.takeIf { it == DUCK_SCOPE_ZONE || it == DUCK_SCOPE_DISABLED } ?: DUCK_SCOPE_AREA
        set(value) = this.sharedPrefs.edit { putString("duck_scope", value) }

    /** Whether this device ducks, and is ducked, with others at all: everything but [DUCK_SCOPE_DISABLED]. */
    val groupDuckingEnabled: Boolean
        get() = duckScope != DUCK_SCOPE_DISABLED

    // One of [DUCK_ZONES], used when [duckScope] is [DUCK_SCOPE_ZONE].
    var duckZone: String
        get() = this.sharedPrefs.getString("duck_zone", DUCK_ZONES.first())
            ?.takeIf { it in DUCK_ZONES } ?: DUCK_ZONES.first()
        set(value) = this.sharedPrefs.edit { putString("duck_zone", value.takeIf { it in DUCK_ZONES } ?: DUCK_ZONES.first()) }

    /**
     * Identifies the group of devices this one ducks with; blank when it has none (ducking disabled,
     * or area scope with no area set), so it then never matches another device. The prefix keeps an
     * area and a zone with the same name apart.
     */
    val duckGroupKey: String
        get() = when (duckScope) {
            DUCK_SCOPE_DISABLED -> ""
            DUCK_SCOPE_ZONE -> "zone:${duckZone.lowercase()}"
            else -> area.lowercase().let { if (it.isEmpty()) "" else "area:$it" }
        }

    var isMuted: Boolean by Delegates.observable(DEFAULT_MUTE) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Keep the microphone silent until it hears something over this level, in dBFS (MicGate). The lowest
    // value is off. Stored on the device, so it survives a restart; HA can also push it.
    var micMinLevel: Int
        get() = this.sharedPrefs.getInt("mic_min_level", MicGate.OFF_DBFS).coerceIn(MicGate.OFF_DBFS, MicGate.MAX_DBFS)
        set(value) {
            val old = micMinLevel
            this.sharedPrefs.edit { putInt("mic_min_level", value) }
            if (old != micMinLevel) eventBroadcaster.notifyEvent(Event("micMinLevel", old, micMinLevel))
        }

    // Turn the microphone right down while the wake sound plays, so a spoken one isn't heard as speech.
    // Stored on the device, so it survives a restart; HA can also push it.
    var suppressWakeSound: Boolean
        get() = this.sharedPrefs.getBoolean("suppress_wake_sound", false)
        set(value) {
            val old = suppressWakeSound
            this.sharedPrefs.edit { putBoolean("suppress_wake_sound", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("suppressWakeSound", old, value))
        }

    // Microphone source for the built-in mic: "voice_recognition" (default) or "voice_communication",
    // which turns on the phone's own echo cancellation and voice processing without putting audio
    // in call mode (playback keeps its quality). Applies when the microphone next opens.
    var micSource: String
        get() = this.sharedPrefs.getString("mic_source", "voice_recognition") ?: "voice_recognition"
        set(value) {
            val old = micSource
            this.sharedPrefs.edit { putString("mic_source", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("micSource", old, value))
        }

    // Switch to a USB, Bluetooth or wired microphone when one connects. Off: the built-in microphone
    // is always used unless audio_input selects another explicitly.
    var micAutoSwitch: Boolean
        get() = this.sharedPrefs.getBoolean("mic_auto_switch", false)
        set(value) {
            val old = micAutoSwitch
            this.sharedPrefs.edit { putBoolean("mic_auto_switch", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("micAutoSwitch", old, value))
        }

    // Play through an external output (Bluetooth, USB, wired, HDMI) as soon as one connects, back
    // to the built-in speaker when it goes, whatever audio_output selects. Android keeps a volume
    // per output, so each comes back at the volume last used on it.
    var outputAutoSwitch: Boolean
        get() = this.sharedPrefs.getBoolean("output_auto_switch", true)
        set(value) {
            val old = outputAutoSwitch
            this.sharedPrefs.edit { putBoolean("output_auto_switch", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("outputAutoSwitch", old, value))
        }

    // Added to the level this device reports to the wake word arbiter (dB, -10..+10), on top of
    // the microphone calibration: Home Assistant tunes it to prefer a device. Stored on the device.
    var levelOffsetDb: Float
        get() = this.sharedPrefs.getFloat("level_offset_db", 0f).coerceIn(-10f, 10f)
        set(value) {
            val old = levelOffsetDb
            this.sharedPrefs.edit { putFloat("level_offset_db", value.coerceIn(-10f, 10f)) }
            if (old != levelOffsetDb) eventBroadcaster.notifyEvent(Event("levelOffsetDb", old, levelOffsetDb))
        }

    // Wake word arbitration master priority (0-10): the device with the highest runs the arbitration
    // (lowest id on a tie). Give it to the device with the steadiest Wi-Fi. Stored on the device; HA
    // can push it.
    // Installation key for signed arbitration messages, pushed by HA (never sent back).
    var arbitrationKey: String
        get() = this.sharedPrefs.getString("arbitration_key", "") ?: ""
        set(value) {
            this.sharedPrefs.edit { putString("arbitration_key", value) }
        }

    // Installation keys during and after a rotation ("id:key,..."; the first signs), pushed by HA.
    var arbitrationKeys: String
        get() = this.sharedPrefs.getString("arbitration_keys", "") ?: ""
        set(value) {
            this.sharedPrefs.edit { putString("arbitration_keys", value) }
        }

    var masterPriority: Int
        get() = this.sharedPrefs.getInt("master_priority", 0).coerceIn(0, 10)
        set(value) {
            val old = masterPriority
            this.sharedPrefs.edit { putInt("master_priority", value.coerceIn(0, 10)) }
            if (old != masterPriority) eventBroadcaster.notifyEvent(Event("masterPriority", old, masterPriority))
        }

    // The assistant's chat as the main screen (path on Home Assistant, e.g.
    // "jarvis-chat?sat=vaca_sma205g"), with the dashboard in a drawer; blank = dashboard only.
    var chatPath: String
        get() = this.sharedPrefs.getString("chat_path", "") ?: ""
        set(value) {
            val old = chatPath
            this.sharedPrefs.edit { putString("chat_path", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("chatPath", old, value))
        }

    // Seconds without a touch before the Home Assistant drawer folds back (0 = never).
    var drawerTimeout: Int
        get() = this.sharedPrefs.getInt("drawer_timeout", 120).coerceIn(0, 3600)
        set(value) {
            val old = drawerTimeout
            this.sharedPrefs.edit { putInt("drawer_timeout", value.coerceIn(0, 3600)) }
            if (old != drawerTimeout) eventBroadcaster.notifyEvent(Event("drawerTimeout", old, drawerTimeout))
        }

    // Show what the assistant is doing (listening, thinking, speaking) as a bar along the bottom
    // of the screen; nothing while idle. Off by default. Stored on the device; HA can push it.
    var assistIndicatorEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("assist_indicator", false)
        set(value) {
            val old = assistIndicatorEnabled
            this.sharedPrefs.edit { putBoolean("assist_indicator", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("assistIndicatorEnabled", old, value))
        }

    // Detect the end of speech on the device too, in a continued conversation, so a short reply
    // that HA's voice detection misses ends the listening at once instead of at the timeout.
    // Off by default. Stored on the
    // device; HA can push it.
    var localEndOfSpeech: Boolean
        get() = this.sharedPrefs.getBoolean("local_end_of_speech", false)
        set(value) {
            val old = localEndOfSpeech
            this.sharedPrefs.edit { putBoolean("local_end_of_speech", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("localEndOfSpeech", old, value))
        }

    // Volume diagnostics: while on, the satellite reports what it plays and what its own microphone
    // hears of it (output_level). Off by default; HA switches it on to measure.
    var volumeDiagnostics: Boolean
        get() = this.sharedPrefs.getBoolean("volume_diagnostics", false)
        set(value) {
            this.sharedPrefs.edit { putBoolean("volume_diagnostics", value) }
            com.msp1974.vacompanion.audio.OutputLevel.enabled = value
        }

    // Ramps of the music ducking, in ms (0-2000; 0 = at once): lowering when the assistant listens
    // or speaks (attack) and bringing it back afterwards (release; 0 keeps each player's own pace).
    var duckAttackMs: Int
        get() = this.sharedPrefs.getInt("duck_attack_ms", 0).coerceIn(0, 2000)
        set(value) { this.sharedPrefs.edit { putInt("duck_attack_ms", value.coerceIn(0, 2000)) } }
    var duckReleaseMs: Int
        get() = this.sharedPrefs.getInt("duck_release_ms", 0).coerceIn(0, 2000)
        set(value) { this.sharedPrefs.edit { putInt("duck_release_ms", value.coerceIn(0, 2000)) } }

    // HA's "finished speaking detection" for this satellite (default / relaxed / aggressive):
    // also sets how much silence ends speech in the device's own end-of-speech detection.
    var finishedSpeakingDetection: String
        get() = this.sharedPrefs.getString("finished_speaking_detection", "default") ?: "default"
        set(value) {
            this.sharedPrefs.edit { putString("finished_speaking_detection", value) }
        }

    // Wake word verifier, a second model checked before the wake sound and the arbitration:
    // "off", "observe" (score reported, never blocks) or "block" (a detection scored under
    // verifierThreshold is dropped). verifierModel names the file in the custom "verificador"
    // folder; empty = the newest one there.
    var verifierMode: String
        get() = (this.sharedPrefs.getString("verifier_mode", "observe") ?: "observe").takeIf { it in VERIFIER_MODES } ?: "observe"
        set(value) { this.sharedPrefs.edit { putString("verifier_mode", value) } }
    var verifierThreshold: Float
        get() = this.sharedPrefs.getFloat("verifier_threshold", 0.5f).coerceIn(0f, 1f)
        set(value) { this.sharedPrefs.edit { putFloat("verifier_threshold", value.coerceIn(0f, 1f)) } }
    // Verifier threshold while music plays (casa fork); negative = not set, verifierThreshold is used.
    var verifierThresholdMusic: Float
        get() = this.sharedPrefs.getFloat("verifier_threshold_music", -1f).coerceIn(-1f, 1f)
        set(value) { this.sharedPrefs.edit { putFloat("verifier_threshold_music", value.coerceIn(-1f, 1f)) } }
    /** The verifier threshold in force now: the music one while music plays, when it is set. */
    val verifierThresholdNow: Float
        get() = verifierThresholdMusic.takeIf { musicPlaying && it >= 0f } ?: verifierThreshold
    // Client app only: listen for the wake word also while the app is not on screen (the
    // foreground service notification stays). Off: it listens only while the app is open.
    var listenAlways: Boolean
        get() = this.sharedPrefs.getBoolean("listen_always", false)
        set(value) {
            val old = listenAlways
            this.sharedPrefs.edit { putBoolean("listen_always", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("listenAlways", old, value))
        }

    // Client app only: whether the app is on screen (set by MainActivity).
    @Volatile var appInForeground: Boolean = true
        set(value) {
            val old = field
            field = value
            if (old != value) eventBroadcaster.notifyEvent(Event("appInForeground", old, value))
        }

    /** Whether the wake word engine should be muted now: muted by the user, or a client app in the background. */
    val wakeWordMuted: Boolean
        get() = isMuted || (com.msp1974.vacompanion.BuildConfig.CLIENT_APP && !appInForeground && !listenAlways)

    // Whether block mode also applies to a wake word heard while the assistant responds (an
    // interruption). Off by default: those are only scored and reported until HA decides.
    var verifierInterrupt: Boolean
        get() = this.sharedPrefs.getBoolean("verifier_interrupt", false)
        set(value) { this.sharedPrefs.edit { putBoolean("verifier_interrupt", value) } }

    // Lower the music for a moment on a near miss over it: "on", "off" or "auto" (default: on
    // wherever the verifier is on).
    var nearMissDuck: String
        get() = this.sharedPrefs.getString("near_miss_duck", "auto") ?: "auto"
        set(value) { this.sharedPrefs.edit { putString("near_miss_duck", value) } }
    val nearMissDuckEnabled: Boolean
        get() = when (nearMissDuck) { "on" -> true; "off" -> false; else -> verifierMode != "off" }
    var verifierModel: String
        get() = this.sharedPrefs.getString("verifier_model", "") ?: ""
        set(value) { this.sharedPrefs.edit { putString("verifier_model", value.trim()) } }

    // microWakeWord run next to openWakeWord only to compare them (casa fork, MwwObserver):
    // "off" or "observe"; mwwWord and mwwVerifier name files in the custom microwakeword folder.
    var mwwMode: String
        get() = (this.sharedPrefs.getString("mww_mode", "off") ?: "off").takeIf { it in MWW_MODES } ?: "off"
        set(value) { this.sharedPrefs.edit { putString("mww_mode", value) } }
    var mwwWord: String
        get() = this.sharedPrefs.getString("mww_word", "") ?: ""
        set(value) { this.sharedPrefs.edit { putString("mww_word", value.trim()) } }
    // "vote" (block mode only): a detection the verifier turns down is still answered when the
    // microWakeWord word model peaked at mwwRescue or more in the last 2 s (both must say no).
    var mwwRescue: Float
        get() = this.sharedPrefs.getFloat("mww_resgate", 0.5f).coerceIn(0f, 1f)
        set(value) { this.sharedPrefs.edit { putFloat("mww_resgate", value.coerceIn(0f, 1f)) } }
    // Send HA the 3 s before each wake word at the moment it is detected (wake_word_preroll), so
    // HA can vote before the wake sound. Off by default.
    // Vote: how long a detection the verifier turned down waits for a microWakeWord rescue (it
    // often fires a little after openWakeWord). Detections the verifier passes never wait.
    var mwwWaitMs: Int
        get() = this.sharedPrefs.getInt("mww_espera_ms", 400).coerceIn(0, 1500)
        set(value) { this.sharedPrefs.edit { putInt("mww_espera_ms", value.coerceIn(0, 1500)) } }
    // With preroll_send: the wake sound waits for HA's verdict on the preroll (action
    // wake_word_verdict) up to preroll_max_wait_ms; no verdict = answer, refused = blocked.
    var prerollWait: Boolean
        get() = this.sharedPrefs.getBoolean("preroll_wait", false)
        set(value) { this.sharedPrefs.edit { putBoolean("preroll_wait", value) } }
    var prerollMaxWaitMs: Int
        get() = this.sharedPrefs.getInt("preroll_max_wait_ms", 1500).coerceIn(0, 3000)
        set(value) { this.sharedPrefs.edit { putInt("preroll_max_wait_ms", value.coerceIn(0, 3000)) } }
    var prerollSend: Boolean
        get() = this.sharedPrefs.getBoolean("preroll_send", false)
        set(value) { this.sharedPrefs.edit { putBoolean("preroll_send", value) } }
    // With preroll_wait: a detection the verifier (or the vote) turned down still waits for HA's
    // verdict, and plays the wake sound if HA approves it (verifier decision "rescued_ha"). Off by default.
    var prerollRescue: Boolean
        get() = this.sharedPrefs.getBoolean("preroll_resgate", false)
        set(value) { this.sharedPrefs.edit { putBoolean("preroll_resgate", value) } }
    // microWakeWord wakes on its own when openWakeWord didn't fire and the word model peaked at
    // mwwSoloCutoff or more (judged 1 s after it fired); mwwSoloVerifier also asks the mWW verifier
    // model to have fired. It then goes on as any detection (preroll, HA's verdict). Off by default.
    var mwwSolo: Boolean
        get() = this.sharedPrefs.getBoolean("mww_sozinho", false)
        set(value) { this.sharedPrefs.edit { putBoolean("mww_sozinho", value) } }
    var mwwSoloCutoff: Float
        get() = this.sharedPrefs.getFloat("mww_sozinho_corte", 0.97f).coerceIn(0f, 1f)
        set(value) { this.sharedPrefs.edit { putFloat("mww_sozinho_corte", value.coerceIn(0f, 1f)) } }
    var mwwSoloVerifier: Boolean
        get() = this.sharedPrefs.getBoolean("mww_sozinho_verificador", false)
        set(value) { this.sharedPrefs.edit { putBoolean("mww_sozinho_verificador", value) } }
    var mwwVerifier: String
        get() = this.sharedPrefs.getString("mww_verifier", "") ?: ""
        set(value) { this.sharedPrefs.edit { putString("mww_verifier", value.trim()) } }

    // Wake word threshold while this device plays music (0-1; 0 = use the normal threshold).
    // Music lowers the score of a real wake word, so a lower bar can be set for when it plays;
    // it is never taken below MUSIC_THRESHOLD_FLOOR. Meant to be set by a calibration that
    // measured both the user's wake word and the music alone on the current output. Stored on
    // the device; HA can push it.
    var wakeWordThresholdMusic: Float
        get() = this.sharedPrefs.getFloat("wake_word_threshold_music", 0f).coerceIn(0f, 1f)
        set(value) {
            val old = wakeWordThresholdMusic
            this.sharedPrefs.edit { putFloat("wake_word_threshold_music", value.coerceIn(0f, 1f)) }
            if (old != wakeWordThresholdMusic) eventBroadcaster.notifyEvent(Event("wakeWordThresholdMusic", old, wakeWordThresholdMusic))
        }

    // Whether this device is playing music right now (Sendspin stream or the music player).
    @Volatile var sendspinStreaming = false
    @Volatile var musicPlayerPlaying = false
    // The hosted music player page (player_url, e.g. Spotify Connect) says it is playing.
    @Volatile var playerPlaying = false
    @Volatile var playerTitle = ""
    val musicPlaying: Boolean get() = sendspinStreaming || musicPlayerPlaying || playerPlaying

    // Music player page hosted in a hidden WebView (PlayerHost), pushed by HA; empty = off.
    // May carry a secret in its fragment: never logged.
    var playerUrl: String
        get() = this.sharedPrefs.getString("player_url", "") ?: ""
        set(value) {
            val old = playerUrl
            this.sharedPrefs.edit { putString("player_url", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("playerUrl", "", ""))
        }

    /** The threshold in force now: the music one while music plays (if set), else the normal one. */
    val effectiveWakeWordThreshold: Float
        get() {
            val music = wakeWordThresholdMusic
            return if (musicPlaying && music > 0f) maxOf(music, MUSIC_THRESHOLD_FLOOR) else wakeWordThreshold
        }

    // Extra gain for the assistant's voice, in dB (0-12), applied with compression so it doesn't
    // clip. Stored on the device, so it survives a restart; HA can also push it.
    var voiceGainDb: Int
        get() = this.sharedPrefs.getInt("voice_gain", 0).coerceIn(0, 12)
        set(value) {
            val old = voiceGainDb
            this.sharedPrefs.edit { putInt("voice_gain", value.coerceIn(0, 12)) }
            if (old != voiceGainDb) eventBroadcaster.notifyEvent(Event("voiceGainDb", old, voiceGainDb))
        }

    // WebRTC echo cancellation with the music this device plays (Sendspin) as reference, so the
    // microphone hears less of it. Off by default; applies the next time the microphone opens.
    // Stored on the device, so it survives a restart; HA can also push it.
    // Echo cancellation remembered per output ("type:name" -> on/off): a setting that suits the
    // phone's speaker can cut the voice on a Bluetooth speaker (latency), and vice versa.
    fun outputAec(key: String): Boolean? = runCatching {
        Json.parseToJsonElement(sharedPrefs.getString("output_aec", "{}") ?: "{}").jsonObject[key]?.jsonPrimitive?.booleanOrNull
    }.getOrNull()

    fun setOutputAec(key: String, enabled: Boolean) {
        val map = runCatching {
            Json.parseToJsonElement(sharedPrefs.getString("output_aec", "{}") ?: "{}").jsonObject.toMutableMap()
        }.getOrDefault(mutableMapOf())
        map[key] = kotlinx.serialization.json.JsonPrimitive(enabled)
        sharedPrefs.edit { putString("output_aec", kotlinx.serialization.json.JsonObject(map).toString()) }
    }

    var echoCancellationEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("echo_cancellation", false)
        set(value) {
            val old = echoCancellationEnabled
            this.sharedPrefs.edit { putBoolean("echo_cancellation", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("echoCancellationEnabled", old, value))
        }

    // Calibration results per output ("type:name"), each a JSON map in its own preference: the
    // echo reference delay (aec_delay_ms) and the voice EQ (voice_eq) that suit one speaker are
    // wrong for another, so an output without a saved value gets the neutral one (0 / none).
    private fun outputMap(pref: String): MutableMap<String, kotlinx.serialization.json.JsonElement> = runCatching {
        Json.parseToJsonElement(sharedPrefs.getString(pref, "{}") ?: "{}").jsonObject.toMutableMap()
    }.getOrDefault(mutableMapOf())

    fun outputAecDelay(key: String): Int? = outputMap("output_aec_delay")[key]?.jsonPrimitive?.intOrNull
    fun setOutputAecDelay(key: String, ms: Int) {
        val map = outputMap("output_aec_delay")
        map[key] = kotlinx.serialization.json.JsonPrimitive(ms)
        sharedPrefs.edit { putString("output_aec_delay", kotlinx.serialization.json.JsonObject(map).toString()) }
    }

    fun outputVoiceEq(key: String): String? = outputMap("output_voice_eq")[key]?.jsonPrimitive?.contentOrNull
    fun setOutputVoiceEq(key: String, eq: String) {
        val map = outputMap("output_voice_eq")
        map[key] = kotlinx.serialization.json.JsonPrimitive(eq)
        sharedPrefs.edit { putString("output_voice_eq", kotlinx.serialization.json.JsonObject(map).toString()) }
    }

    // Extra delay of the echo canceller's reference, in ms (0-1000, 0 = the canceller finds it by
    // itself), for the output in use. HA sets it from the calibration's echo test.
    var aecDelayMs: Int
        get() = this.sharedPrefs.getInt("aec_delay_ms", 0).coerceIn(0, 1000)
        set(value) {
            val old = aecDelayMs
            this.sharedPrefs.edit { putInt("aec_delay_ms", value.coerceIn(0, 1000)) }
            if (old != aecDelayMs) eventBroadcaster.notifyEvent(Event("aecDelayMs", old, aecDelayMs))
        }

    fun outputLayerMode(key: String): String? = outputMap("output_layer_mode")[key]?.jsonPrimitive?.contentOrNull
    fun setOutputLayerMode(key: String, mode: String) {
        val map = outputMap("output_layer_mode")
        map[key] = kotlinx.serialization.json.JsonPrimitive(mode)
        sharedPrefs.edit { putString("output_layer_mode", kotlinx.serialization.json.JsonObject(map).toString()) }
    }

    // How the voice and alarm layers follow their volume on the output in use: "step" (Android's
    // step, default) or "digital" (the app applies the step as a gain), see audio.LayerVolume.
    var layerVolumeMode: String
        get() = this.sharedPrefs.getString("layer_volume_mode", "step").takeIf { it == "digital" } ?: "step"
        set(value) {
            val old = layerVolumeMode
            val v = if (value == "digital") "digital" else "step"
            this.sharedPrefs.edit { putString("layer_volume_mode", v) }
            if (old != v) eventBroadcaster.notifyEvent(Event("layerVolumeMode", old, v))
        }

    fun outputAlarmMode(key: String): String? = outputMap("output_alarm_mode")[key]?.jsonPrimitive?.contentOrNull
    fun setOutputAlarmMode(key: String, mode: String) {
        val map = outputMap("output_alarm_mode")
        map[key] = kotlinx.serialization.json.JsonPrimitive(mode)
        sharedPrefs.edit { putString("output_alarm_mode", kotlinx.serialization.json.JsonObject(map).toString()) }
    }

    // The same for the alarm layer, separately: on some outputs the voice follows its step and
    // the alarm doesn't (layer_volume_mode is the voice's).
    var alarmVolumeMode: String
        get() = this.sharedPrefs.getString("alarm_volume_mode", "step").takeIf { it == "digital" } ?: "step"
        set(value) {
            val old = alarmVolumeMode
            val v = if (value == "digital") "digital" else "step"
            this.sharedPrefs.edit { putString("alarm_volume_mode", v) }
            if (old != v) eventBroadcaster.notifyEvent(Event("alarmVolumeMode", old, v))
        }

    // Each request kept raw, echo-cancelled only and as sent, for HA to compare (audio.RequestAudio).
    var requestAudioVariants: Boolean
        get() = this.sharedPrefs.getBoolean("request_audio_variants", false)
        set(value) {
            this.sharedPrefs.edit { putBoolean("request_audio_variants", value) }
            com.msp1974.vacompanion.audio.RequestAudio.enabled = value
        }

    // With them, the echo canceller's reference (what this device played).
    var requestAudioReference: Boolean
        get() = this.sharedPrefs.getBoolean("request_audio_reference", false)
        set(value) {
            this.sharedPrefs.edit { putBoolean("request_audio_reference", value) }
            com.msp1974.vacompanion.audio.RequestAudio.withReference = value
        }

    // dB per volume step below the top in "digital" mode (0.5-10, default 3).
    var layerDbPerStep: Float
        get() = this.sharedPrefs.getFloat("layer_db_per_step", 3f).coerceIn(0.5f, 10f)
        set(value) {
            this.sharedPrefs.edit { putFloat("layer_db_per_step", value.coerceIn(0.5f, 10f)) }
            com.msp1974.vacompanion.audio.LayerVolume.dbPerStep = layerDbPerStep
        }

    // The voice's EQ for the output in use ("125:-3,...,4000:1", "" = none), see audio.VoiceEq.
    var voiceEq: String
        get() = this.sharedPrefs.getString("voice_eq", "") ?: ""
        set(value) {
            val old = voiceEq
            val v = com.msp1974.vacompanion.audio.VoiceEq.normalise(value)
            this.sharedPrefs.edit { putString("voice_eq", v) }
            if (old != v) eventBroadcaster.notifyEvent(Event("voiceEq", old, v))
        }

    // Send Home Assistant the audio around each wake word detection, with its outcome, so the
    // wake word model can be retrained on real use. Off by default. Stored on the device, so it
    // survives a restart; HA can also push it.
    var wakeWordClipsEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("wake_word_clips", false)
        set(value) {
            val old = wakeWordClipsEnabled
            this.sharedPrefs.edit { putBoolean("wake_word_clips", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("wakeWordClipsEnabled", old, value))
        }

    // Played once before the thinking sound loop starts ("none" = no intro), e.g. a spoken
    // "let me think...". Same choices as the thinking sound. Stored on the device; HA can push it.
    var thinkingIntroSound: String
        get() = this.sharedPrefs.getString("thinking_intro_sound", "none") ?: "none"
        set(value) {
            val old = thinkingIntroSound
            this.sharedPrefs.edit { putString("thinking_intro_sound", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("thinkingIntroSound", old, value))
        }

    // Seconds to wait after the request before the thinking sound starts, so quick answers stay
    // silent. Stored on the device; HA can push it.
    var thinkingDelay: Float
        get() = this.sharedPrefs.getFloat("thinking_delay", 1.5f).coerceIn(0f, 10f)
        set(value) {
            val old = thinkingDelay
            this.sharedPrefs.edit { putFloat("thinking_delay", value.coerceIn(0f, 10f)) }
            if (old != thinkingDelay) eventBroadcaster.notifyEvent(Event("thinkingDelay", old, thinkingDelay))
        }

    // Keeps a connected Bluetooth speaker awake with a continuous, inaudible stream (on by default).
    // Stored on the device; HA can push it (bt_keep_alive).
    var btKeepAlive: Boolean
        get() = this.sharedPrefs.getBoolean("bt_keep_alive", true)
        set(value) {
            val old = btKeepAlive
            this.sharedPrefs.edit { putBoolean("bt_keep_alive", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("btKeepAlive", old, value))
        }

    // Sound looped while the assistant works out its answer ("none" = off). An id from
    // availableWakeSounds, so a custom sound uploaded to Home Assistant can be used. Stored on
    // the device, so it survives a restart; HA can also push it.
    var thinkingSound: String
        get() = this.sharedPrefs.getString("thinking_sound", "none") ?: "none"
        set(value) {
            val old = thinkingSound
            this.sharedPrefs.edit { putString("thinking_sound", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("thinkingSound", old, value))
        }

    var micGain: Int by Delegates.observable(DEFAULT_MIC_GAIN) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }


    var screenBrightness: Float by Delegates.observable(DEFAULT_SCREEN_BRIGHTNESS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenAutoBrightness: Boolean by Delegates.observable(DEFAULT_SCREEN_AUTO_BRIGHTNESS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenAlwaysOn: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var doNotDisturb: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Persisted so the UI can pick the right theme at launch, before HA connects and pushes settings.
    var darkMode: Boolean by Delegates.observable(sharedPrefs.getBoolean("dark_mode", false)) { property, oldValue, newValue ->
        if (oldValue != newValue) sharedPrefs.edit { putBoolean("dark_mode", newValue) }
        onValueChangedListener(property, oldValue, newValue)
    }

    var diagnosticsEnabled: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var recordingWakewordEnabled: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var zoomLevel: Int by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var textSize: Int by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnWakeWord: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnBump: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnProximity: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnMotion: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOn: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Whether to try to reconnect Wi-Fi if it stays down, including with root (`su`) as a last
    // resort. On-device preference that HA can also push. Turning it back on after being off gives
    // root another chance (see [wifiRootFailed]).
    var enableNetworkRecovery: Boolean
        get() = this.sharedPrefs.getBoolean("enable_network_recovery", true)
        set(value) {
            val wasEnabled = enableNetworkRecovery
            this.sharedPrefs.edit {
                putBoolean("enable_network_recovery", value)
                if (value && !wasEnabled) putBoolean("wifi_root_failed", false)
            }
        }

    // Set when root was refused, missing or didn't answer, so Wi-Fi recovery never asks again
    // (a root manager such as Magisk prompts on every attempt).
    var wifiRootFailed: Boolean
        get() = this.sharedPrefs.getBoolean("wifi_root_failed", false)
        set(value) = this.sharedPrefs.edit { putBoolean("wifi_root_failed", value) }


    var enableMotionDetection: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var motionDetectionMode: String by Delegates.observable("none") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue) // or motion
    }

    var motionDetectionSensitivity: Int by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var currentPath: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var lastMotion: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var lastActivity: Long by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenTimeout: Int by Delegates.observable(300000) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var bumpSensitivity: Float by Delegates.observable(0.1f) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenSaver: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenSaverDisableOnTouch: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOrientationMode: String by Delegates.observable("auto") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var enableQuickActions: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var customFiles: JsonElement by Delegates.observable(buildJsonObject {
        putJsonArray("microwakeword") {}
        putJsonArray("openwakeword") {}
    }) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspEnabled: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspPort: Int by Delegates.observable(DEFAULT_RTSP_PORT) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspResolution: String by Delegates.observable(DEFAULT_RTSP_RESOLUTION) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspFps: Int by Delegates.observable(DEFAULT_RTSP_FPS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspBitrate: Int by Delegates.observable(DEFAULT_RTSP_BITRATE) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Lower = a client joining or resyncing waits less time for a keyframe, at the cost of a
    // slightly higher bitrate. Keep in sync with rtsp_keyframe_interval in processSettings.
    var rtspKeyframeIntervalSecs: Float by Delegates.observable(DEFAULT_RTSP_KEYFRAME_INTERVAL_SECS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspUsername: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspPassword: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // -1 = automatically let Android/AudioManager pick the output; otherwise an
    // AudioDeviceInfo.id (see AudioOutputRouter, which resolves this into an actual device for
    // every player to route to). Settable via the Wyoming settings push (audio_output) or the
    // on-device quick actions menu - both just assign this same property.
    var audioOutputId: Int by Delegates.observable(DEFAULT_AUDIO_OUTPUT_ID) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // -1 = AudioInRouter's normal auto-selection logic (USB > Bluetooth > Wired > built-in);
    // otherwise an AudioDeviceInfo.id to force as the microphone, falling back to auto-selection
    // if that device isn't currently connected. Settable via the Wyoming settings push
    // (audio_input).
    var audioInputId: Int by Delegates.observable(DEFAULT_AUDIO_INPUT_ID) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }


    // SharedPreferences
    var canSetScreenWritePermission: Boolean
        get() = this.sharedPrefs.getBoolean("can_set_screen_write_permission", true)
        set(value) = this.sharedPrefs.edit { putBoolean("can_set_screen_write_permission", value) }

    // Packages shown on the app launcher page, in order. Local to this device (not shared with HA).
    var launcherApps: List<String>
        get() = this.sharedPrefs.getString("launcher_apps", "")?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
        set(value) = this.sharedPrefs.edit { putString("launcher_apps", value.joinToString("\n")) }

    var canSetNotificationPolicyAccess: Boolean
        get() = this.sharedPrefs.getBoolean("can_set_notification_policy_access", true)
        set(value) = this.sharedPrefs.edit { putBoolean("can_set_notification_policy_access", value) }

    // True once the background services have started for the first time. Installs that pre-date
    // this setting already have a uuid stored, so they are marked onboarded on first read.
    var onboarded: Boolean
        get() {
            if (!this.sharedPrefs.contains("onboarded") && pairedDeviceId.isNotEmpty()) {
                this.sharedPrefs.edit { putBoolean("onboarded", true) }
            }
            return this.sharedPrefs.getBoolean("onboarded", false)
        }
        set(value) = this.sharedPrefs.edit { putBoolean("onboarded", value) }

    var uuid: String
        get() = this.sharedPrefs.getString("uuid", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("uuid", value) }

    var refreshToken: String
        get() = this.sharedPrefs.getString("refresh_token", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("refresh_token", value) }

    var pairedDeviceId: String
        get() = this.sharedPrefs.getString("paired_device_id", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("paired_device_id", value) }

    var alwaysIgnoreSSLErrors: Boolean
        get() = this.sharedPrefs.getBoolean("always_ignore_ssl_errors", false)
        set(value) = this.sharedPrefs.edit { putBoolean("always_ignore_ssl_errors", value) }

    var bluetoothMicEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("bluetooth_mic_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("bluetooth_mic_enabled", value) }

    // On-device-only display preference (not HA-driven, unlike rtspEnabled etc.) - whether to
    // show the on-screen indicator while the RTSP stream has one or more connections.
    var showRtspStreamingIndicator: Boolean
        get() = this.sharedPrefs.getBoolean("show_rtsp_streaming_indicator", true)
        set(value) = this.sharedPrefs.edit { putBoolean("show_rtsp_streaming_indicator", value) }

    // Whether the Android status bar is shown. Off (hidden) is the kiosk default. HA-pushed only.
    // The navigation bar stays hidden either way.
    var showStatusBar: Boolean
        get() = this.sharedPrefs.getBoolean("show_status_bar", false)
        set(value) = this.sharedPrefs.edit { putBoolean("show_status_bar", value) }

    // Whether to run the Sendspin player (this device appears as a synchronised audio output to
    // Music Assistant / Home Assistant). On-device preference that can also be pushed by HA, so it
    // is persisted rather than only held in memory.
    var sendspinEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("sendspin_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("sendspin_enabled", value) }

    // Which Music Assistant (Sendspin) server this device accepts, as the URL HA gives for it (e.g.
    // http://192.168.200.240:8095), or blank for Auto: whichever server connects first. Pushed by
    // HA only, and persisted so it applies after a reboot before HA has reconnected.
    var sendspinPreferredServer: String
        get() = this.sharedPrefs.getString("sendspin_preferred_server", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("sendspin_preferred_server", value.trim()) }

    // Whether to run the Home Assistant Bluetooth proxy (this device appears as an ESPHome node that
    // forwards BLE advertisements and GATT connections). On-device preference that can also be
    // pushed by HA, so it is persisted rather than only held in memory.
    var bluetoothProxyEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("bluetooth_proxy_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("bluetooth_proxy_enabled", value) }

    // Whether to show the on-screen now-playing player while Sendspin audio is playing. Separate
    // from sendspinEnabled: the audio can play without the overlay. On-device preference that HA
    // can also push; on unless turned off.
    // Experimental: whether this device takes part in wake word arbitration, reporting what it hears
    // to the master and abiding by its decision. Off, it answers every wake word it hears. On-device
    // preference that HA can also push; on unless turned off.
    var wakeWordArbitrationEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("wake_word_arbitration", true)
        set(value) = this.sharedPrefs.edit { putBoolean("wake_word_arbitration", value) }

    var sendspinOverlayEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("sendspin_overlay_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("sendspin_overlay_enabled", value) }

    // Extra rotation (0, 90, 180 or 270 degrees) applied to the camera image - the RTSP stream and
    // the on-device preview - on top of the automatic orientation, for a device whose camera
    // orientation is reported wrongly. On-device preference that HA can also push.
    /**
     * How much is added to this device's measured wake word level so it can be compared with other
     * devices' (microphones differ in sensitivity). Set by the calibration wizard; 0 until then.
     * On-device only: Home Assistant isn't told.
     */
    /**
     * Whether the microphone has been calibrated, so [wakeLevelOffsetDb] means
     * something. A device that saved an offset before this was kept separately counts as calibrated.
     */
    var wakeLevelCalibrated: Boolean
        get() = this.sharedPrefs.getBoolean("wake_level_calibrated", this.sharedPrefs.getFloat("wake_level_offset_db", 0f) != 0f)
        set(value) {
            val old = wakeLevelCalibrated
            this.sharedPrefs.edit { putBoolean("wake_level_calibrated", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("wakeLevelCalibrated", old, value))
        }

    var wakeLevelOffsetDb: Float
        get() = this.sharedPrefs.getFloat("wake_level_offset_db", 0f)
        set(value) {
            val old = wakeLevelOffsetDb
            val new = value.coerceIn(-WakeLevelCalibration.MAX_OFFSET_DB, WakeLevelCalibration.MAX_OFFSET_DB)
            this.sharedPrefs.edit { putFloat("wake_level_offset_db", new) }
            if (old != new) eventBroadcaster.notifyEvent(Event("wakeLevelOffsetDb", old, new))
        }

    /** Collects the readings for the wake level calibration wizard. Not stored. */
    val wakeLevelCalibration = WakeLevelCalibration()

    var cameraRotationOffset: Int
        get() = this.sharedPrefs.getInt("camera_rotation_offset", 0)
        set(value) = this.sharedPrefs.edit {
            putInt("camera_rotation_offset", (((value % 360) + 360) % 360) / 90 * 90)
        }

    /** Flips the camera image left to right, in the on-device preview and in the RTSP stream. */
    var cameraMirror: Boolean
        get() = this.sharedPrefs.getBoolean("camera_mirror", false)
        set(value) {
            val old = cameraMirror
            this.sharedPrefs.edit { putBoolean("camera_mirror", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("cameraMirror", old, value))
        }

    fun processSettings(settingString: String) {
        val settings = Json.parseToJsonElement(settingString).jsonObject

        settings["ha_port"]?.jsonPrimitive?.intOrNull?.let { homeAssistantHTTPPort = it }
        settings["ha_url"]?.jsonPrimitive?.contentOrNull?.let { homeAssistantURL = it }
        settings["ha_dashboard"]?.jsonPrimitive?.contentOrNull?.let { homeAssistantDashboard = it }
        settings["advanced_gain"]?.jsonPrimitive?.booleanOrNull?.let { useAdvancedGain = it }
        settings["wake_word_engine"]?.jsonPrimitive?.contentOrNull?.let { wakeWordEngine = it }
        settings["wake_word"]?.jsonPrimitive?.contentOrNull?.let { wakeWord = it }
        settings["wake_word_sound"]?.jsonPrimitive?.contentOrNull?.let { wakeWordSound = it }
        settings["alarm_sound"]?.jsonPrimitive?.contentOrNull?.let { alarmSound = it }
        settings["wake_word_threshold"]?.jsonPrimitive?.floatOrNull?.let { wakeWordThreshold = (it / 10).round(2) }
        settings["raw_proximity_threshold"]?.jsonPrimitive?.intOrNull?.let { rawProximitySensorThreshold = it }
        settings["notification_volume"]?.jsonPrimitive?.floatOrNull?.let { notificationVolume = it.toInt() }
        settings["music_volume"]?.jsonPrimitive?.floatOrNull?.let { musicVolume = it.toInt() }
        settings["alarm_volume"]?.jsonPrimitive?.floatOrNull?.let { alarmVolume = it.toInt() }
        settings["ducking_volume"]?.jsonPrimitive?.floatOrNull?.let { duckingVolume = it.toInt() }
        settings["area"]?.jsonPrimitive?.contentOrNull?.let { area = it }
        settings["duck_scope"]?.jsonPrimitive?.contentOrNull?.let { duckScope = it }
        settings["duck_zone"]?.jsonPrimitive?.contentOrNull?.let { duckZone = it }
        settings["mic_gain"]?.jsonPrimitive?.intOrNull?.let { micGain = it }
        settings["mute"]?.jsonPrimitive?.booleanOrNull?.let { isMuted = it }
        settings["screen_brightness"]?.jsonPrimitive?.floatOrNull?.let { screenBrightness = it / 100 }
        settings["screen_auto_brightness"]?.jsonPrimitive?.booleanOrNull?.let { screenAutoBrightness = it }
        settings["screen_always_on"]?.jsonPrimitive?.booleanOrNull?.let { screenAlwaysOn = it }
        settings["do_not_disturb"]?.jsonPrimitive?.booleanOrNull?.let { doNotDisturb = it }
        settings["dark_mode"]?.jsonPrimitive?.booleanOrNull?.let { darkMode = it }
        settings["diagnostics_enabled"]?.jsonPrimitive?.booleanOrNull?.let { diagnosticsEnabled = it }
        settings["integration_version"]?.jsonPrimitive?.contentOrNull?.let { integrationVersion = it }
        settings["min_required_apk_version"]?.jsonPrimitive?.contentOrNull?.let { minRequiredApkVersion = it }
        settings["zoom_level"]?.jsonPrimitive?.intOrNull?.let { zoomLevel = it }
        settings["text_size"]?.jsonPrimitive?.intOrNull?.let { textSize = it }
        settings["screen_on_wake_word"]?.jsonPrimitive?.booleanOrNull?.let { screenOnWakeWord = it }
        settings["screen_on_bump"]?.jsonPrimitive?.booleanOrNull?.let { screenOnBump = it }
        settings["screen_on_proximity"]?.jsonPrimitive?.booleanOrNull?.let { screenOnProximity = it }
        settings["screen_on_motion"]?.jsonPrimitive?.booleanOrNull?.let { screenOnMotion = it }
        settings["screen_on"]?.jsonPrimitive?.booleanOrNull?.let { screenOn = it }
        settings["enable_network_recovery"]?.jsonPrimitive?.booleanOrNull?.let { enableNetworkRecovery = it }
        settings["motion_detection_mode"]?.jsonPrimitive?.contentOrNull?.let {
            motionDetectionMode = it
            enableMotionDetection = it != "none"
        }
        settings["motion_detection_sensitivity"]?.jsonPrimitive?.intOrNull?.let { motionDetectionSensitivity = it }
        settings["screen_timeout"]?.jsonPrimitive?.intOrNull?.let { screenTimeout = it * 1000 }
        settings["bump_sensitivity"]?.jsonPrimitive?.floatOrNull?.let { bumpSensitivity = it / 10 }
        settings["screen_saver"]?.jsonPrimitive?.booleanOrNull?.let { screenSaver = it }
        settings["screen_saver_disable_on_touch"]?.jsonPrimitive?.booleanOrNull?.let { screenSaverDisableOnTouch = it }
        settings["screen_orientation_mode"]?.jsonPrimitive?.contentOrNull?.let { screenOrientationMode = it }
        settings["continue_conversation"]?.jsonPrimitive?.booleanOrNull?.let { continueConversation = it }
        settings["suppress_wake_sound"]?.jsonPrimitive?.booleanOrNull?.let { suppressWakeSound = it }
        settings["thinking_sound"]?.jsonPrimitive?.contentOrNull?.let { thinkingSound = it }
        settings["thinking_intro_sound"]?.jsonPrimitive?.contentOrNull?.let { thinkingIntroSound = it }
        settings["thinking_delay"]?.jsonPrimitive?.floatOrNull?.let { thinkingDelay = it }
        settings["bt_keep_alive"]?.jsonPrimitive?.booleanOrNull?.let { btKeepAlive = it }
        settings["wake_word_clips"]?.jsonPrimitive?.booleanOrNull?.let { wakeWordClipsEnabled = it }
        settings["echo_cancellation"]?.jsonPrimitive?.booleanOrNull?.let { echoCancellationEnabled = it }
        settings["voice_gain"]?.jsonPrimitive?.floatOrNull?.let { voiceGainDb = it.toInt() }
        settings["aec_delay_ms"]?.jsonPrimitive?.floatOrNull?.let { aecDelayMs = it.toInt() }
        settings["voice_eq"]?.jsonPrimitive?.contentOrNull?.let { voiceEq = it }
        settings["layer_volume_mode"]?.jsonPrimitive?.contentOrNull?.let { layerVolumeMode = it }
        settings["alarm_volume_mode"]?.jsonPrimitive?.contentOrNull?.let { alarmVolumeMode = it }
        settings["request_audio_variants"]?.jsonPrimitive?.booleanOrNull?.let { requestAudioVariants = it }
        settings["request_audio_reference"]?.jsonPrimitive?.booleanOrNull?.let { requestAudioReference = it }
        settings["layer_db_per_step"]?.jsonPrimitive?.floatOrNull?.let { layerDbPerStep = it }
        settings["local_end_of_speech"]?.jsonPrimitive?.booleanOrNull?.let { localEndOfSpeech = it }
        settings["finished_speaking_detection"]?.jsonPrimitive?.contentOrNull?.let { finishedSpeakingDetection = it }
        settings["verifier_mode"]?.jsonPrimitive?.contentOrNull?.let { if (it in VERIFIER_MODES) verifierMode = it }
        settings["verifier_threshold"]?.jsonPrimitive?.floatOrNull?.let { verifierThreshold = it }
        settings["verifier_model"]?.jsonPrimitive?.contentOrNull?.let { verifierModel = it }
        settings["listen_always"]?.jsonPrimitive?.booleanOrNull?.let { listenAlways = it }
        settings["verifier_interrupt"]?.jsonPrimitive?.booleanOrNull?.let { verifierInterrupt = it }
        settings["near_miss_duck"]?.jsonPrimitive?.contentOrNull?.let { if (it in listOf("on", "off", "auto")) nearMissDuck = it }
        settings["mww_mode"]?.jsonPrimitive?.contentOrNull?.let { if (it in MWW_MODES) mwwMode = it }
        settings["mww_resgate"]?.jsonPrimitive?.floatOrNull?.let { mwwRescue = it }
        settings["preroll_send"]?.jsonPrimitive?.booleanOrNull?.let { prerollSend = it }
        settings["preroll_resgate"]?.jsonPrimitive?.booleanOrNull?.let { prerollRescue = it }
        settings["mww_sozinho"]?.jsonPrimitive?.booleanOrNull?.let { mwwSolo = it }
        settings["mww_sozinho_corte"]?.jsonPrimitive?.floatOrNull?.let { mwwSoloCutoff = it }
        settings["mww_sozinho_verificador"]?.jsonPrimitive?.booleanOrNull?.let { mwwSoloVerifier = it }
        // A number sets it; null (or a negative number) goes back to verifier_threshold.
        settings["verifier_threshold_music"]?.jsonPrimitive?.let { verifierThresholdMusic = it.floatOrNull ?: -1f }
        settings["mww_espera_ms"]?.jsonPrimitive?.floatOrNull?.let { mwwWaitMs = it.toInt() }
        settings["preroll_wait"]?.jsonPrimitive?.booleanOrNull?.let { prerollWait = it }
        settings["preroll_max_wait_ms"]?.jsonPrimitive?.floatOrNull?.let { prerollMaxWaitMs = it.toInt() }
        settings["mww_word"]?.jsonPrimitive?.contentOrNull?.let { mwwWord = it }
        settings["mww_verifier"]?.jsonPrimitive?.contentOrNull?.let { mwwVerifier = it }
        settings["volume_diagnostics"]?.jsonPrimitive?.booleanOrNull?.let { volumeDiagnostics = it }
        settings["duck_attack_ms"]?.jsonPrimitive?.floatOrNull?.let { duckAttackMs = it.toInt() }
        settings["duck_release_ms"]?.jsonPrimitive?.floatOrNull?.let { duckReleaseMs = it.toInt() }
        settings["assist_indicator"]?.jsonPrimitive?.booleanOrNull?.let { assistIndicatorEnabled = it }
        settings["master_priority"]?.jsonPrimitive?.floatOrNull?.let { masterPriority = it.toInt() }
        settings["arbitration_key"]?.jsonPrimitive?.contentOrNull?.let { arbitrationKey = it }
        settings["arbitration_keys"]?.jsonPrimitive?.contentOrNull?.let { arbitrationKeys = it }
        settings["player_url"]?.jsonPrimitive?.contentOrNull?.let { playerUrl = it }
        settings["chat_path"]?.jsonPrimitive?.contentOrNull?.let { chatPath = it.trim().removePrefix("/") }
        settings["drawer_timeout"]?.jsonPrimitive?.floatOrNull?.let { drawerTimeout = it.toInt() }
        settings["level_offset_db"]?.jsonPrimitive?.floatOrNull?.let { levelOffsetDb = it }
        settings["mic_source"]?.jsonPrimitive?.contentOrNull?.let { micSource = it }
        settings["mic_auto_switch"]?.jsonPrimitive?.booleanOrNull?.let { micAutoSwitch = it }
        settings["output_auto_switch"]?.jsonPrimitive?.booleanOrNull?.let { outputAutoSwitch = it }
        // Same scale as wake_word_threshold (1-10 from HA, stored as 0-1); 0 turns it off.
        settings["wake_word_threshold_music"]?.jsonPrimitive?.floatOrNull?.let { wakeWordThresholdMusic = (it / 10).round(2) }
        settings["mic_min_level"]?.jsonPrimitive?.intOrNull?.let { micMinLevel = it }
        settings["quick_actions"]?.jsonPrimitive?.booleanOrNull?.let { enableQuickActions = it }
        settings["custom_files"]?.let { customFiles = it }
        settings["rtsp_enabled"]?.jsonPrimitive?.booleanOrNull?.let { rtspEnabled = it }
        settings["rtsp_port"]?.jsonPrimitive?.intOrNull?.let { rtspPort = it }
        settings["rtsp_resolution"]?.jsonPrimitive?.contentOrNull?.let { rtspResolution = it }
        settings["rtsp_fps"]?.jsonPrimitive?.intOrNull?.let { rtspFps = it }
        settings["rtsp_bitrate"]?.jsonPrimitive?.intOrNull?.let { rtspBitrate = it }
        // Seconds, and may be a fraction (0.5 = a keyframe twice a second); 0.1 is the shortest.
        settings["rtsp_keyframe_interval"]?.jsonPrimitive?.floatOrNull?.let { rtspKeyframeIntervalSecs = it.coerceIn(0.1f, 10f) }
        settings["rtsp_username"]?.jsonPrimitive?.contentOrNull?.let { rtspUsername = it }
        settings["rtsp_password"]?.jsonPrimitive?.contentOrNull?.let { rtspPassword = it }
        settings["audio_output"]?.jsonPrimitive?.intOrNull?.let { audioOutputId = it }
        settings["audio_input"]?.jsonPrimitive?.intOrNull?.let { audioInputId = it }
        settings["sendspin_enabled"]?.jsonPrimitive?.booleanOrNull?.let { sendspinEnabled = it }
        settings["sendspin_preferred_server"]?.jsonPrimitive?.contentOrNull?.let { sendspinPreferredServer = it }
        settings["sendspin_overlay_enabled"]?.jsonPrimitive?.booleanOrNull?.let { sendspinOverlayEnabled = it }
        settings["wake_word_arbitration"]?.jsonPrimitive?.booleanOrNull?.let { wakeWordArbitrationEnabled = it }
        settings["bluetooth_proxy_enabled"]?.jsonPrimitive?.booleanOrNull?.let { bluetoothProxyEnabled = it }
        settings["camera_rotation_offset"]?.jsonPrimitive?.intOrNull?.let { cameraRotationOffset = it }
        settings["camera_mirror"]?.jsonPrimitive?.booleanOrNull?.let { cameraMirror = it }
        settings["show_status_bar"]?.jsonPrimitive?.booleanOrNull?.let { showStatusBar = it }

        initSettings = true
        firebase.addToCrashLog("Settings update")
    }

    @SuppressLint("HardwareIds")
    private fun getUUID(): String {
        if (Build.SERIAL != UNKNOWN) {
            if (Build.MANUFACTURER.lowercase() != "google") {
                return "${Build.MANUFACTURER}-${Build.SERIAL}".lowercase()
            } else {
                return "${Build.SERIAL}".lowercase()
            }
        }
        val aId = Secure.getString(context.applicationContext.contentResolver, Secure.ANDROID_ID)
        if (aId != null) {
            return aId.slice(0..8)
        }
        val uid = UUID.randomUUID().toString()
        return uid.slice(0..8)

    }

    // Before onboarding existed the uuid defaulted to getUUID() without ever being saved, so
    // upgraded installs can have no stored value yet still be using that derived id. Adopt and
    // persist it for any install that is already onboarded or has been paired, so its identity
    // is kept. Fresh installs return "" and go through onboarding.
    fun storedOrLegacyUuid(): String {
        val stored = this.sharedPrefs.getString("uuid", "") ?: ""
        if (stored.isNotEmpty()) return stored
        val alreadyOnboarded = this.sharedPrefs.getBoolean("onboarded", false)
        val legacyInstall = !this.sharedPrefs.contains("onboarded") && this.sharedPrefs.contains("paired_device_id")
        if (!alreadyOnboarded && !legacyInstall) return ""
        return getUUID().also { id -> this.sharedPrefs.edit { putString("uuid", id) } }
    }

    fun onSharedPreferenceChangedListener(prefs: SharedPreferences, key: String?) {
        log.d("SharedPreference changed: $key")
        val event = Event(key.toString(), "", "")
        firebase.addToCrashLog("${key.toString()} changed")
        eventBroadcaster.notifyEvent(event)
        // The event above carries no old/new value, so UI that only reacts to a changed value
        // (the Configuration screen) would miss it. This one differs by carrying the key.
        eventBroadcaster.notifyEvent(Event("preferenceChanged", "", key.toString()))
    }

    fun onValueChangedListener(property: KProperty<*>, oldValue: Any, newValue: Any) {
        if (oldValue != newValue) {
            val event = Event(property.name, oldValue, newValue)
            firebase.addToCrashLog("${property.name} changed from $oldValue to $newValue")
            eventBroadcaster.notifyEvent(event)
        }
    }

    companion object {
        /** The music threshold is never taken below this, to keep false wakes from the music down. */
        const val MUSIC_THRESHOLD_FLOOR = 0.3f
        val VERIFIER_MODES = listOf("off", "observe", "block")
        val MWW_MODES = listOf("off", "observe", "vote")
        const val NAME = "VACA"
        const val SERVER_PORT = 10800
        const val DEFAULT_HA_HTTP_PORT = 8123
        const val DEFAULT_RAW_PROXIMITY_THRESHOLD = 300
        const val DEFAULT_WAKE_WORD = "hey_jarvis"
        const val DEFAULT_WAKE_WORD_SOUND = "none"
        const val DEFAULT_ALARM_SOUND = "alarm_sound"
        const val DEFAULT_WAKE_WORD_THRESHOLD = 0.6f
        const val DEFAULT_NOTIFICATION_VOLUME = 10
        const val DEFAULT_MUSIC_VOLUME = 10
        const val DEFAULT_ALARM_VOLUME = 10
        const val DEFAULT_SCREEN_BRIGHTNESS = 0.5f
        const val DEFAULT_SCREEN_AUTO_BRIGHTNESS = true
        const val DEFAULT_DUCKING_VOLUME = 2
        const val DUCK_SCOPE_AREA = "area"
        const val DUCK_SCOPE_ZONE = "zone"
        const val DUCK_SCOPE_DISABLED = "disabled"
        val DUCK_ZONES = (1..10).map { "Zone$it" }
        const val DEFAULT_MUTE = false
        const val DEFAULT_MIC_GAIN = 0
        const val DEFAULT_RTSP_PORT = 8554
        const val DEFAULT_RTSP_RESOLUTION = "720p"
        const val DEFAULT_RTSP_FPS = 15
        const val DEFAULT_RTSP_BITRATE = 2_000_000
        const val DEFAULT_RTSP_KEYFRAME_INTERVAL_SECS = 1f
        const val DEFAULT_AUDIO_OUTPUT_ID = -1
        const val DEFAULT_AUDIO_INPUT_ID = -1
        // This fork publishes its own releases; the updater and the "releases" link follow it.
        const val GITHUB_API_URL = "https://api.github.com/repos/felipearmat/ViewAssistCompanionApp/releases"
        const val GITHUB_RELEASES_URL = "https://github.com/felipearmat/ViewAssistCompanionApp/releases"
    }
}
