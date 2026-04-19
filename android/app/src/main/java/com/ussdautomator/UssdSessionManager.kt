package com.ussdautomator

import java.util.Collections
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch

/**
 * Shared state between [UssdExecutor] and [UssdAccessibilityService].
 *
 * Flow for a multi-step sequence:
 *  1. Caller loads follow-up steps into [replyQueue] and sets [sessionActive] = true.
 *  2. Caller opens a [completionLatch] (count=1) and stores it here.
 *  3. The initial USSD code is sent via [UssdExecutor.sendUssd] — its
 *     onReceiveUssdResponse fires with step-0 result.
 *  4. The system USSD dialog appears. [UssdAccessibilityService] fills
 *     each follow-up reply from [replyQueue] and captures each response text
 *     into [collectedResults].
 *  5. When the queue is empty and the final response-only dialog is shown,
 *     the service calls [signalComplete] which counts down the latch.
 *  6. [UssdExecutor.runSequence] wakes up, reads [collectedResults], and returns.
 */
object UssdSessionManager {

    data class StepResult(val text: String, val success: Boolean)

    /** Follow-up reply strings, consumed one-by-one by the accessibility service. */
    val replyQueue: ConcurrentLinkedDeque<String> = ConcurrentLinkedDeque()

    /** Responses captured from the USSD dialog by the accessibility service. */
    val collectedResults: MutableList<StepResult> = Collections.synchronizedList(mutableListOf())

    /** Set to true while a multi-step session is in progress. */
    @Volatile var sessionActive: Boolean = false

    /** Latch counted down by the accessibility service when the session finishes. */
    @Volatile var completionLatch: CountDownLatch? = null

    /** True if the accessibility service encountered an error. */
    @Volatile var failed: Boolean = false

    fun reset() {
        replyQueue.clear()
        collectedResults.clear()
        sessionActive = false
        completionLatch = null
        failed = false
    }

    fun signalComplete() {
        sessionActive = false
        completionLatch?.countDown()
    }

    fun signalFailed(reason: String) {
        collectedResults.add(StepResult(reason, false))
        failed = true
        sessionActive = false
        completionLatch?.countDown()
    }
}
