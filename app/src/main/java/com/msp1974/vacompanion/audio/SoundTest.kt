package com.msp1974.vacompanion.audio

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A sound test asked for by HA (custom action "play-sound"): one of the satellite's own sounds,
 * played the way it plays for real, so the person can hear the choice and confirm the phone has it.
 *
 * Payload: {"kind": "wake" | "thinking" | "alarm", "seconds": N}. [seconds] only matters for the
 * looping sounds (thinking, alarm), which are stopped after it.
 */
data class SoundTest(val kind: Kind, val seconds: Int) {
    enum class Kind(val id: String) { WAKE("wake"), THINKING("thinking"), ALARM("alarm") }

    companion object {
        const val DEFAULT_SECONDS = 4
        const val MAX_SECONDS = 10

        /** The test in [payload], or null when the kind is unknown. No payload means the wake sound. */
        fun parse(payload: String): SoundTest? {
            val obj = if (payload.isBlank()) null else runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val id = obj?.get("kind")?.jsonPrimitive?.contentOrNull ?: Kind.WAKE.id
            val kind = Kind.entries.firstOrNull { it.id == id } ?: return null
            val seconds = (obj?.get("seconds")?.jsonPrimitive?.intOrNull ?: DEFAULT_SECONDS).coerceIn(1, MAX_SECONDS)
            return SoundTest(kind, seconds)
        }
    }
}
