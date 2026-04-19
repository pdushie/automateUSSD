package com.ussdautomator

import android.os.Build
import com.facebook.react.bridge.*
import com.facebook.react.modules.core.DeviceEventManagerModule
import java.util.concurrent.Executors

/**
 * React Native bridge for single USSD calls.
 * Delegates to UssdExecutor so logic is shared with the HTTP server.
 * Emits a "UssdError" event whenever a USSD step fails so JS listeners
 * can react regardless of which layer triggered the call.
 */
class UssdModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName() = "UssdModule"

    private val executor = Executors.newCachedThreadPool()

    /** Returns whether the USSD Automator accessibility service is currently enabled. */
    @ReactMethod
    fun isAccessibilityEnabled(promise: Promise) {
        promise.resolve(UssdAccessibilityService.isEnabled(reactApplicationContext))
    }

    /** Send a single USSD code and resolve the promise with the carrier response. */
    @ReactMethod
    fun sendUssd(ussdCode: String, simSlot: Int, promise: Promise) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            promise.reject("UNSUPPORTED", "USSD API requires Android 8.0 (API 26) or higher.")
            return
        }
        executor.execute {
            try {
                val result = UssdExecutor(reactApplicationContext).sendUssd(ussdCode, simSlot)
                if (result.success) {
                    promise.resolve(result.response)
                } else {
                    emitErrorEvent(ussdCode, result.response)
                    promise.reject("USSD_FAILED", result.response)
                }
            } catch (e: Exception) {
                emitErrorEvent(ussdCode, e.message ?: "Unknown error")
                promise.reject("USSD_ERROR", e.message)
            }
        }
    }

    /**
     * Run a full USSD sequence (initial code + follow-up replies) [repeatCount] times.
     * For multi-step sequences uses Intent(ACTION_CALL) + Accessibility Service instead
     * of TelephonyManager.sendUssdRequest(), which fails with -1 on interactive codes.
     *
     * Resolves with a map: { responses: [{success, response}], failedAtRun, failedAtStep }
     */
    @ReactMethod
    fun runSequence(ussdCode: String, sequence: ReadableArray, repeatCount: Int, simSlot: Int, promise: Promise) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            promise.reject("UNSUPPORTED", "USSD API requires Android 8.0 (API 26) or higher.")
            return
        }
        executor.execute {
            try {
                val steps = (0 until sequence.size()).map { sequence.getString(it) ?: "" }
                val result = UssdExecutor(reactApplicationContext).runSequence(ussdCode, steps, repeatCount, simSlot)

                // Only expose the final response per run — intermediate responses are
                // menu prompts used for navigation and are not meaningful to the caller.
                val stepsPerRun = if (steps.isEmpty()) 1 else steps.size + 1
                val finalResponses = (0 until repeatCount).mapNotNull { run ->
                    val startIdx = run * stepsPerRun
                    val endIdx = minOf(startIdx + stepsPerRun, result.responses.size)
                    if (startIdx >= result.responses.size) null
                    else result.responses.subList(startIdx, endIdx).lastOrNull()
                }

                val responsesArr = Arguments.createArray()
                finalResponses.forEachIndexed { i, r ->
                    val item = Arguments.createMap().apply {
                        putInt("run", i + 1)
                        putBoolean("success", r.success)
                        putString("response", r.response)
                    }
                    responsesArr.pushMap(item)
                }

                val output = Arguments.createMap().apply {
                    putArray("responses", responsesArr)
                    putInt("failedAtRun", result.failedAtRun)
                    putInt("failedAtStep", result.failedAtStep)
                }

                if (result.hasFailure) {
                    emitErrorEvent(ussdCode, result.failureMessage ?: "USSD sequence failed")
                }
                promise.resolve(output)
            } catch (e: Exception) {
                emitErrorEvent(ussdCode, e.message ?: "Unknown error")
                promise.reject("USSD_ERROR", e.message)
            }
        }
    }

    private fun emitErrorEvent(ussdCode: String, errorMessage: String) {
        try {
            val map = Arguments.createMap().apply {
                putString("ussdCode", ussdCode)
                putString("error", errorMessage)
                putInt("failedAtRun", 0)
                putInt("failedAtStep", 0)
                putDouble("timestamp", System.currentTimeMillis().toDouble())
            }
            reactApplicationContext
                .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit("UssdError", map)
        } catch (_: Exception) {}
    }
}
