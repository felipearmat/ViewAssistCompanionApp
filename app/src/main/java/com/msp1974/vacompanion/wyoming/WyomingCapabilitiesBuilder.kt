package com.msp1974.vacompanion.wyoming

import kotlinx.serialization.json.JsonPrimitive
import com.msp1974.vacompanion.device.DeviceManager
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import javax.inject.Inject

class WyomingCapabilitiesBuilder @Inject constructor(private val deviceManager: DeviceManager) {

    val config = deviceManager.config
    val deviceInfo = deviceManager.deviceInfo

    @OptIn(ExperimentalSerializationApi::class)
    fun buildInfo(): JsonObject {
        val baseCapabilities = deviceInfo.getJson()
        val availableWakeSounds = config.availableWakeSounds
        val availableAlarms = config.availableAlarms

        return buildJsonObject {
           baseCapabilities.forEach { (key, value) -> put(key, value) }
            putJsonArray("wake_sounds") {
                availableWakeSounds.forEach { sound ->
                    add(buildJsonObject {
                        put("id", sound.id)
                        put("name", sound.name)
                    })
                }
            }
            // casa extension (docs/casa-extensions.md): version and features, so the integration
            // creates only what the device supports.
            put("has_screen", true)
            put("casa_protocol", CASA_PROTOCOL)
            // Whether the voice satellite itself runs (the app can be connected with it stopped).
            put("satellite_running", deviceManager.status.value.wyoming.satelliteRunning)
            // The client app (a person's own phone) or a dedicated satellite.
            put("client_app", com.msp1974.vacompanion.BuildConfig.CLIENT_APP)
            put("listen_always", config.listenAlways)
            // Wake word verifier as the engine last found it (checked every ~10 s while listening).
            com.msp1974.vacompanion.wakeword.openwakeword.ml.WakeWordVerifier.status.let { s ->
                put("verifier", buildJsonObject {
                    put("mode", s.mode)
                    put("model", s.model)
                    put("loaded", s.loaded)
                    put("error", s.error)
                })
            }
            // microWakeWord comparison as it last loaded (casa fork, MwwObserver).
            com.msp1974.vacompanion.wakeword.microwakeword.MwwObserver.status.let { s ->
                put("mww", buildJsonObject {
                    put("mode", s.mode)
                    put("word", s.word)
                    put("verifier", s.verifier)
                    put("loaded", s.loaded)
                    put("error", s.error)
                })
            }
            putJsonArray("casa_features") { CASA_FEATURES.forEach { add(JsonPrimitive(it)) } }
            // A dedicated satellite whose app is device owner: HA can update it silently
            // (install_update) and release it (release_device_owner).
            put("device_owner", com.msp1974.vacompanion.device.ManagedDevice.isOwner(deviceManager.context))
            // The exact build (versionCode), so HA can confirm an update installed and roll back
            // if not: every build of this fork shares the version name.
            put("app_build", com.msp1974.vacompanion.BuildConfig.VERSION_CODE)
            putJsonArray("alarms") {
                availableAlarms.forEach { alarm ->
                    add(buildJsonObject {
                        put("id", alarm.id)
                        put("name", alarm.name)
                    })
                }
            }
        }
    }
}

const val CASA_PROTOCOL = 1
val CASA_FEATURES = listOf(
    "thinking_sound", "thinking_intro_sound", "thinking_delay", "voice_gain", "echo_cancellation",
    "wake_word_clips", "wake_word_threshold_music", "local_end_of_speech", "assist_indicator",
    "wake_word_detection", "wake_word_near_miss", "ambient_capture", "level_offset_db",
    "mic_source", "mic_auto_switch", "output_auto_switch", "conversation_ducking", "indicator_prompt", "chat_drawer", "ambient_noise",
    "bt_keep_alive", "install_update", "remove_accounts", "player_url", "bt_battery", "no_barge_in", "install_update_report", "finished_speaking_detection", "output_level", "measure_mode", "play_test", "duck_ramp",
    "play_test_sweep", "play_test_aec", "play_test_id", "aec_delay_ms", "voice_eq", "mic_loudness",
    "output_key", "output_status", "play_test_step", "play_test_player_gain",
    "layer_volume_mode", "aec_delay_measure_v2", "test_snr", "alarm_volume_mode",
    "app_crash", "satellite_running", "request_audio_variants", "play_sound", "update_custom_files",
    "wake_word_verifier", "near_miss_duck", "verifier_status", "verifier_interrupt", "client_app", "player_alive", "player_log", "reload_player",
    "mww_observe", "mww_vote", "wake_word_preroll", "wake_word_verdict",
)
