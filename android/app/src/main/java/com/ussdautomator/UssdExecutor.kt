package com.ussdautomator

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Standalone USSD execution logic — no React Native dependency.
 * Can be called from both the RN bridge (UssdModule) and the HTTP server (UssdServer).
 */
class UssdExecutor(private val context: Context) {

    data class UssdResult(val success: Boolean, val response: String)

    /**
     * Holds the full outcome of a multi-step sequence run.
     *
     * @param responses   All responses collected (stops at first failure).
     * @param failedAtRun 1-based run index that first failed; 0 means all runs succeeded.
     * @param failedAtStep 1-based step index within the failing run (0 = initial USSD code).
     */
    data class SequenceResult(
        val responses: List<UssdResult>,
        val failedAtRun: Int,
        val failedAtStep: Int
    ) {
        val hasFailure: Boolean get() = failedAtRun > 0
        val failureMessage: String? get() = if (hasFailure) responses.lastOrNull()?.response else null
    }

    /**
     * Synchronously sends a USSD code and waits up to 30 s for a carrier response.
     * Must NOT be called on the main thread (it blocks).
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun sendUssd(ussdCode: String, simSlot: Int): UssdResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return UssdResult(false, "sendUssd must not be called on the main thread.")
        }

        val latch = CountDownLatch(1)
        var result = UssdResult(false, "Timed out waiting for USSD response.")

        val tm = getTelephonyManager(simSlot)

        Handler(Looper.getMainLooper()).post {
            try {
                tm.sendUssdRequest(
                    ussdCode,
                    object : TelephonyManager.UssdResponseCallback() {
                        override fun onReceiveUssdResponse(
                            telephonyManager: TelephonyManager,
                            request: String,
                            response: CharSequence
                        ) {
                            result = UssdResult(true, response.toString())
                            latch.countDown()
                        }

                        override fun onReceiveUssdResponseFailed(
                            telephonyManager: TelephonyManager,
                            request: String,
                            failureCode: Int
                        ) {
                            val reason = when (failureCode) {
                                -1 -> "USSD rejected by network — verify the code is correct and CALL_PHONE permission is granted"
                                1  -> "USSD service unavailable on this network"
                                2  -> "No mobile network — check signal/SIM"
                                else -> "USSD request failed (code: $failureCode)"
                            }
                            result = UssdResult(false, reason)
                            latch.countDown()
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
            } catch (e: Exception) {
                result = UssdResult(false, e.message ?: "Failed to initiate USSD request")
                latch.countDown()
            }
        }

        latch.await(15, TimeUnit.SECONDS)
        return result
    }

    /**
     * Runs the full sequence (initial code + follow-up inputs) [repeatCount] times.
     *
     * For **no-step** sequences this simply calls [sendUssd] [repeatCount] times.
     *
     * For **multi-step** sequences this uses [UssdAccessibilityService]:
     *  - Android's public [TelephonyManager.sendUssdRequest] can only initiate a new
     *    USSD session; it cannot send a reply inside an active one.
     *  - The system USSD dialog (from com.android.phone etc.) CAN reply to the active
     *    session. The accessibility service automates that dialog.
     *  - Returns a helpful error if the service is not yet enabled.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun runSequence(
        ussdCode: String,
        sequence: List<String>,
        repeatCount: Int,
        simSlot: Int
    ): SequenceResult {
        // --- Simple case: no follow-up steps ---
        if (sequence.isEmpty()) {
            val responses = mutableListOf<UssdResult>()
            var failedAtRun = 0
            for (run in 1..repeatCount) {
                if (run > 1) Thread.sleep(1500)
                val r = sendUssd(ussdCode, simSlot)
                responses.add(r)
                if (!r.success) { failedAtRun = run; break }
            }
            return SequenceResult(responses, failedAtRun, 0)
        }

        // --- Multi-step: accessibility service required ---
        if (!UssdAccessibilityService.isEnabled(context)) {
            return SequenceResult(
                listOf(UssdResult(false,
                    "Multi-step USSD requires the Accessibility Service.\n" +
                    "Enable 'USSD Automator' in Settings → Accessibility → Installed services."
                )),
                1, 0
            )
        }

        // Wake the screen so the USSD dialog is visible and accessibility events fire.
        // SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP turns the display on even
        // when the device is locked/sleeping — system USSD dialogs always show over
        // the lock screen, but the accessibility service only receives window events
        // while the screen is on.
        @Suppress("DEPRECATION")
        val wakeLock = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "UssdAutomator:UssdExecution"
            )
        wakeLock?.acquire()

        val allResponses = mutableListOf<UssdResult>()
        var failedAtRun = 0

        try {
        for (run in 1..repeatCount) {
            if (run > 1) Thread.sleep(7000)

            UssdSessionManager.reset()
            sequence.forEach { UssdSessionManager.replyQueue.add(it) }

            val latch = java.util.concurrent.CountDownLatch(1)
            UssdSessionManager.completionLatch = latch
            UssdSessionManager.sessionActive = true

            // Dial via TelecomManager.placeCall() — bypasses the dialer app chooser and
            // SIM selector that ACTION_CALL triggers on multi-dialer or dual-SIM devices.
            // The accessibility service handles all subsequent dialog interactions.
            try {
                val telecomManager = context.getSystemService(TelecomManager::class.java)
                    ?: throw IllegalStateException("TelecomManager unavailable")
                val callExtras = Bundle()
                val phoneAccountHandle = getPhoneAccountHandle(simSlot)
                if (phoneAccountHandle != null) {
                    callExtras.putParcelable(
                        TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, phoneAccountHandle
                    )
                }
                telecomManager.placeCall(Uri.parse("tel:${Uri.encode(ussdCode)}"), callExtras)
            } catch (e: Exception) {
                UssdSessionManager.reset()
                allResponses.add(UssdResult(false, "Failed to dial USSD: ${e.message}"))
                failedAtRun = run
                break
            }

            // Wait up to 60 s for the accessibility service to finish all dialog interactions
            val completed = latch.await(60, TimeUnit.SECONDS)

            if (!completed) {
                UssdSessionManager.reset()
                allResponses.add(UssdResult(false, "Timed out waiting for USSD dialog. Is the screen on?"))
                failedAtRun = run
                break
            }

            val stepResults = UssdSessionManager.collectedResults.map { UssdResult(it.success, it.text) }
            allResponses.addAll(stepResults)

            if (UssdSessionManager.failed || stepResults.any { !it.success }) {
                failedAtRun = run
                break
            }
        }
        } finally {
            if (wakeLock?.isHeld == true) wakeLock.release()
        }

        UssdSessionManager.reset()
        return SequenceResult(allResponses, failedAtRun, 0)
    }

    /**
     * Returns the [PhoneAccountHandle] for the given SIM slot so placeCall() can
     * skip the SIM-selection dialog.  Returns null if nothing suitable is found
     * (telecom will then use the default SIM).
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun getPhoneAccountHandle(simSlot: Int): PhoneAccountHandle? {
        val telecomManager = context.getSystemService(TelecomManager::class.java) ?: return null
        return try {
            if (simSlot < 0) {
                // Let telecom use its own default — don't inject a handle
                return null
            }
            val subscriptionManager = context.getSystemService(
                android.telephony.SubscriptionManager::class.java
            )
            val subId = subscriptionManager
                ?.activeSubscriptionInfoList
                ?.firstOrNull { it.simSlotIndex == simSlot }
                ?.subscriptionId ?: return null
            // On stock Android the PhoneAccountHandle ID for a SIM is the subscription ID string.
            telecomManager.callCapablePhoneAccounts
                .firstOrNull { it.id == subId.toString() }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun getTelephonyManager(simSlot: Int): TelephonyManager {
        val base = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        if (simSlot < 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return base

        return try {
            val subscriptionManager = context.getSystemService(
                android.telephony.SubscriptionManager::class.java
            )
            val subId = subscriptionManager
                ?.activeSubscriptionInfoList
                ?.firstOrNull { it.simSlotIndex == simSlot }
                ?.subscriptionId ?: return base
            base.createForSubscriptionId(subId)
        } catch (_: SecurityException) {
            base
        }
    }
}
