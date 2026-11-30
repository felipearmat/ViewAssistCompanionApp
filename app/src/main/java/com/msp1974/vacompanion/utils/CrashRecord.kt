package com.msp1974.vacompanion.utils

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add

/**
 * The last crash, kept across the restart AppExceptionHandler makes, so it reaches HA (status
 * "app_crash") once the satellite runs again. Without it a crash only shows in logcat, and a
 * managed satellite without ADB never tells anyone.
 */
object CrashRecord {
    private const val PREFS = "vaca_crash"
    private const val KEY = "pending"
    private const val COUNT = "count"
    private const val STACK_LINES = 8

    /** Called from the uncaught exception handler: must be quick and synchronous. */
    fun save(context: Context, thread: Thread, ex: Throwable) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val count = prefs.getInt(COUNT, 0) + 1
            val cause = generateSequence(ex) { it.cause }.last()
            val record = buildJsonObject {
                put("at_ms", System.currentTimeMillis())
                put("thread", thread.name.take(80))
                put("exception", ex.javaClass.name)
                put("message", (ex.message ?: "").take(300))
                if (cause !== ex) put("root_cause", "${cause.javaClass.name}: ${(cause.message ?: "").take(200)}")
                putJsonArray("stack") { ex.stackTrace.take(STACK_LINES).forEach { add(it.toString().take(200)) } }
                put("app_build", com.msp1974.vacompanion.BuildConfig.VERSION_CODE)
                put("crashes_total", count)
            }
            // commit(), not apply(): the process is about to exit.
            prefs.edit().putString(KEY, record.toString()).putInt(COUNT, count).commit()
        }
    }

    /** The pending crash, if any, removed so it is reported once. */
    fun take(context: Context): JsonObject? = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val text = prefs.getString(KEY, null) ?: return null
        prefs.edit().remove(KEY).apply()
        kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject
    }.getOrNull()
}
