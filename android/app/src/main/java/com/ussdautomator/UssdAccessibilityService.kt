package com.ussdautomator

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles multi-step USSD sessions by automating the system USSD dialog.
 *
 * Flow:
 *   1. UssdExecutor dials the initial USSD code via Intent(ACTION_CALL) and marks
 *      UssdSessionManager.sessionActive = true.
 *   2. The system USSD dialog appears (package com.android.phone etc.).
 *   3. This service detects the dialog:
 *        - If an EditText is present: capture the displayed menu text, fill the next
 *          reply from UssdSessionManager.replyQueue, click Send.
 *        - If no EditText (final response only): capture the text, dismiss, signal done.
 *   4. Debouncing prevents double-processing the same dialog state.
 */
class UssdAccessibilityService : AccessibilityService() {

    companion object {
        // Known packages that host USSD dialogs. Used as a fast-path hint but NOT
        // the sole gate — placeCall() may route through in-call UI packages not listed here.
        private val KNOWN_USSD_PACKAGES = setOf(
            "com.android.phone",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.motorola.blur.phone",
            "com.htc.phone",
            "com.lge.phone",
        )

        // All patterns are lower-case; matched against lower-cased dialog text.
        // Any response whose text contains one of these is treated as a carrier error.
        val ERROR_PATTERNS = listOf(
            "connection problem",
            "invalid mmi",
            "invalid code",
            "not available",
            "service unavailable",
            "service not available",
            "request not supported",
            "operation not allowed",
            "network busy",
            "network not available",
            "no network",
            "no service",
            "call failed",
            "error occurred",
            "error processing",
            "unable to process",
            "could not complete",
            "try again later",
            "please try again",
            "temporarily unavailable",
            "feature not available",
            "not supported",
            "roaming not allowed"
        )

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val cn = ComponentName(context, UssdAccessibilityService::class.java)
                .flattenToString()
            return flat.split(':').any { it.equals(cn, ignoreCase = true) }
        }
    }

    // Guards against processing two events concurrently. Released early (before
    // the actual UI interaction) so fast-appearing follow-up dialogs aren't dropped.
    private val handling = AtomicBoolean(false)

    // Text of the last dialog we committed to handling. Prevents re-processing the
    // same dialog if it fires multiple WINDOW_STATE_CHANGED events in a burst.
    @Volatile private var lastHandledText: String = ""

    // Serial background thread for all UI interaction — keeps the event callback
    // fast and ensures steps are executed one at a time in arrival order.
    private val interactionThread = HandlerThread("ussd-interaction")
    private lateinit var interactionHandler: Handler

    override fun onCreate() {
        super.onCreate()
        interactionThread.start()
        interactionHandler = Handler(interactionThread.looper)
    }

    override fun onDestroy() {
        super.onDestroy()
        interactionThread.quitSafely()
    }

    override fun onServiceConnected() {
        serviceInfo = serviceInfo.also { info ->
            // TYPE_WINDOW_STATE_CHANGED fires when the focused window changes state.
            // TYPE_WINDOWS_CHANGED (API 28+) fires whenever a window is added/removed — this
            // is critical for secure lock screens (pattern/password/PIN): the USSD dialog
            // appears over the keyguard but may not receive focus, so
            // TYPE_WINDOW_STATE_CHANGED never fires. TYPE_WINDOWS_CHANGED catches it.
            var eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("InlinedApi")
                eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOWS_CHANGED
            }
            info.eventTypes = eventTypes
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            info.notificationTimeout = 100
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!UssdSessionManager.sessionActive) return
        val isRelevant = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
             event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        if (!isRelevant) return
        // Only one event processed at a time; new events queue on interactionHandler.
        if (!handling.compareAndSet(false, true)) return
        interactionHandler.post { processEvent() }
    }

    /**
     * Runs on [interactionHandler] (background thread).
     *
     * Key design: the [handling] lock is released BEFORE the settle-sleep and UI
     * interaction. This means a new WINDOW_STATE_CHANGED event for the next dialog
     * can be captured and queued on [interactionHandler] while we are still
     * interacting with the current one — preventing any step from being skipped
     * on fast carriers.
     */
    private fun processEvent() {
        // 1. Quickly find the USSD dialog root and read its text.
        val dialogText: String
        val root = findUssdDialogRoot()
        if (root == null) { handling.set(false); return }
        try {
            if (!looksLikeUssdDialog(root)) { handling.set(false); return }
            dialogText = extractDialogText(root)
        } finally {
            root.recycle()
        }

        // 2. Skip if this is the same dialog we already acted on.
        if (dialogText.isBlank() || dialogText == lastHandledText) {
            handling.set(false)
            return
        }

        // 3. Commit: mark this dialog text as handled, then release the lock.
        //    New events for the *next* dialog can now be queued while we sleep/interact.
        lastHandledText = dialogText
        handling.set(false)

        // 4. Let the dialog fully render, then interact with a fresh root.
        Thread.sleep(300)
        val freshRoot = findUssdDialogRoot() ?: return
        try {
            handleUssdWindow(freshRoot)
        } finally {
            freshRoot.recycle()
        }
    }

    /**
     * Returns the root [AccessibilityNodeInfo] for the window that looks like
     * the system USSD dialog, or null if none is found.
     *
     * Strategy:
     *  1. If the event package is a known USSD host, use [rootInActiveWindow].
     *  2. Otherwise scan every TYPE_APPLICATION window for one that contains an
     *     EditText (input dialog) or a Send/OK button with no EditText (final response).
     */
    private fun findUssdDialogRoot(): AccessibilityNodeInfo? {
        // Fast path: active window from a known USSD package
        val activeRoot = rootInActiveWindow
        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString() ?: ""
            if (pkg in KNOWN_USSD_PACKAGES && looksLikeUssdDialog(activeRoot)) {
                return activeRoot
            }
            activeRoot.recycle()
        }

        // Slow path: scan all windows for a USSD-like dialog
        return windows
            ?.filter { w -> w.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                            w.type == AccessibilityWindowInfo.TYPE_SYSTEM }
            ?.mapNotNull { w -> w.root }
            ?.firstOrNull { root -> looksLikeUssdDialog(root) }
    }

    /**
     * A window "looks like" a USSD dialog if it contains either:
     *  - An EditText (waiting for input), or
     *  - A clickable button labelled Send / OK alongside a non-trivial TextView
     *    (final message dialog).
     */
    private fun looksLikeUssdDialog(root: AccessibilityNodeInfo): Boolean {
        if (findNodesByClassName(root, "EditText").isNotEmpty()) return true
        val hasText = findNodesByClassName(root, "TextView")
            .any { n -> (n.text?.length ?: 0) > 3 }
        val hasSendOk = listOf("send", "ok", "yes", "submit").any { kw ->
            root.findAccessibilityNodeInfosByText(kw)
                ?.any { n -> n.isClickable && n.isEnabled } == true
        }
        return hasText && hasSendOk
    }

    private fun handleUssdWindow(root: AccessibilityNodeInfo) {
        val editTexts = findNodesByClassName(root, "EditText")
        val displayText = extractDialogText(root)

        if (editTexts.isNotEmpty()) {
            // Dialog shows a menu/question and expects a reply.
            // Capture the current text as an intermediate result.
            if (displayText.isNotBlank()) {
                // Even an input dialog can carry a carrier error (e.g. "Invalid MMI code")
                if (looksLikeErrorResponse(displayText)) {
                    UssdSessionManager.collectedResults.add(
                        UssdSessionManager.StepResult(displayText, false)
                    )
                    clickButton(root, listOf("ok", "cancel", "dismiss", "close"))
                    UssdSessionManager.signalFailed(displayText)
                    return
                }
                UssdSessionManager.collectedResults.add(
                    UssdSessionManager.StepResult(displayText, true)
                )
            }

            val nextReply = UssdSessionManager.replyQueue.poll()
            if (nextReply == null) {
                // Queue exhausted but dialog still wants input — not expected
                UssdSessionManager.signalFailed(
                    "USSD dialog requested more input but no steps remain"
                )
                clickButton(root, listOf("ok", "cancel", "dismiss", "close"))
                return
            }

            val args = Bundle()
            args.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                nextReply
            )
            editTexts[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            Thread.sleep(300)
            clickButton(root, listOf("send", "ok", "yes", "submit", "enter", "reply"))

        } else {
            // Final response dialog — no more input expected.
            if (displayText.isNotBlank()) {
                val isError = looksLikeErrorResponse(displayText)
                UssdSessionManager.collectedResults.add(
                    UssdSessionManager.StepResult(displayText, !isError)
                )
                if (isError) {
                    clickButton(root, listOf("ok", "dismiss", "close", "cancel", "done"))
                    UssdSessionManager.signalFailed(displayText)
                    return
                }
            }
            clickButton(root, listOf("ok", "dismiss", "close", "cancel", "done"))
            UssdSessionManager.signalComplete()
        }
    }

    /**
     * Returns true if the dialog text looks like a carrier or Android error rather than
     * a real USSD response. Checked case-insensitively against known error patterns.
     */
    private fun looksLikeErrorResponse(text: String): Boolean {
        val lower = text.lowercase()
        return ERROR_PATTERNS.any { lower.contains(it) }
    }

    /** Walk the accessibility tree and collect nodes whose className ends with [simpleClassName]. */
    private fun findNodesByClassName(
        root: AccessibilityNodeInfo,
        simpleClassName: String
    ): List<AccessibilityNodeInfo> {
        val results = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo) {
            val cn = node.className?.toString() ?: ""
            if (cn.endsWith(simpleClassName)) results.add(node)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { child -> walk(child) }
            }
        }
        walk(root)
        return results
    }

    private fun clickButton(root: AccessibilityNodeInfo, keywords: List<String>): Boolean {
        for (kw in keywords) {
            val nodes: List<AccessibilityNodeInfo> =
                root.findAccessibilityNodeInfosByText(kw) ?: continue
            val btn: AccessibilityNodeInfo? = nodes.firstOrNull { n -> n.isClickable && n.isEnabled }
            if (btn != null) {
                btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }
        }
        // Fallback: last clickable Button in the tree
        val buttons = findNodesByClassName(root, "Button")
        val last: AccessibilityNodeInfo? = buttons.lastOrNull { n -> n.isClickable && n.isEnabled }
        return if (last != null) {
            last.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            true
        } else false
    }

    private fun extractDialogText(root: AccessibilityNodeInfo): String {
        return findNodesByClassName(root, "TextView")
            .mapNotNull { n -> n.text?.toString()?.trim() }
            .filter { t -> t.length > 2 }
            .joinToString("\n")
    }

    override fun onInterrupt() {
        if (UssdSessionManager.sessionActive) {
            UssdSessionManager.signalFailed("Accessibility service interrupted")
        }
        lastHandledText = ""
        handling.set(false)
    }
}
