package com.ussdautomator

import android.content.Context
import android.os.Build
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Maintains a persistent, auto-reconnecting WebSocket connection to the relay server.
 * Receives USSD requests from the relay, executes them via [UssdExecutor],
 * and sends responses back through the same socket.
 */
class RelayClient(
    private val context: Context,
    private val relayWsUrl: String,  // e.g. wss://your-relay.example.com/device?secret=X&deviceId=Y
    private val onStatusChange: (connected: Boolean, message: String) -> Unit
) {
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)  // no read timeout — connection is long-lived
        .build()

    private val executor  = Executors.newCachedThreadPool()
    private var webSocket: WebSocket? = null

    @Volatile private var shouldReconnect = false
    @Volatile private var reconnectDelayMs = INITIAL_RECONNECT_MS

    // ── Public API ────────────────────────────────────────────────────────────

    fun connect() {
        shouldReconnect = true
        reconnectDelayMs = INITIAL_RECONNECT_MS
        openConnection()
    }

    fun disconnect() {
        shouldReconnect = false
        webSocket?.close(1000, "Client disconnecting")
        webSocket = null
        onStatusChange(false, "Disconnected")
    }

    val isConnected: Boolean
        get() = webSocket?.let { it.send("{\"type\":\"ping\"}") == true } ?: false

    // ── Internal ──────────────────────────────────────────────────────────────

    private fun openConnection() {
        val request = Request.Builder().url(relayWsUrl).build()
        webSocket = httpClient.newWebSocket(request, Listener())
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        executor.execute {
            Thread.sleep(reconnectDelayMs)
            reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_MS)
            if (shouldReconnect) openConnection()
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(ws: WebSocket, response: Response) {
            reconnectDelayMs = INITIAL_RECONNECT_MS
            onStatusChange(true, "Connected to relay")
        }

        override fun onMessage(ws: WebSocket, text: String) {
            var msg: JSONObject? = null
            try { msg = JSONObject(text) } catch (e: Exception) { return }

            when (msg.optString("type")) {
                "ussd_request" -> handleUssdRequest(ws, msg)
                "pong"         -> {}  // heartbeat ack — no action needed
            }
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code?.toString() ?: ""
            val reason = t.message ?: "Connection error"
            onStatusChange(false, "Disconnected — $reason${if (code.isNotEmpty()) " ($code)" else ""}")

            // 4001 = unauthorized — do not reconnect
            if (response?.code == 4001) {
                shouldReconnect = false
                onStatusChange(false, "Unauthorized. Check your Device Secret.")
                return
            }
            scheduleReconnect()
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            onStatusChange(false, "Disconnected — $reason")
            if (code != 1000 && code != 4001) scheduleReconnect()
        }
    }

    private fun handleUssdRequest(ws: WebSocket, msg: JSONObject) {
        val requestId = msg.optString("requestId")

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            ws.send(errorResponse(requestId, "Android 8.0 (API 26) or higher is required."))
            return
        }

        executor.execute {
            val ussdCode    = msg.optString("ussdCode")
            val sequenceArr = msg.optJSONArray("sequence")
            val sequence    = (0 until (sequenceArr?.length() ?: 0))
                .map { sequenceArr!!.getString(it) }
            val repeatCount = msg.optInt("repeatCount", 1)
            val simSlot     = msg.optInt("simSlot", -1)

            try {
                val result = UssdExecutor(context).runSequence(
                    ussdCode, sequence, repeatCount, simSlot
                )

                val responsesArr = JSONArray()
                result.responses.forEach { r ->
                    responsesArr.put(JSONObject().apply {
                        put("success", r.success)
                        put("response", r.response)
                    })
                }

                val reply = JSONObject().apply {
                    put("type",        "ussd_response")
                    put("requestId",   requestId)
                    put("success",     !result.hasFailure)
                    put("ussdCode",    ussdCode)
                    put("responses",   responsesArr)
                    if (result.hasFailure) {
                        put("error",        result.failureMessage ?: "USSD step failed")
                        put("failedAtRun",  result.failedAtRun)
                        put("failedAtStep", result.failedAtStep)
                    }
                }
                ws.send(reply.toString())
            } catch (e: Exception) {
                ws.send(errorResponse(requestId, e.message ?: "Execution error"))
            }
        }
    }

    private fun errorResponse(requestId: String, error: String): String =
        JSONObject().apply {
            put("type",      "ussd_response")
            put("requestId", requestId)
            put("success",   false)
            put("error",     error)
        }.toString()

    companion object {
        private const val INITIAL_RECONNECT_MS = 3_000L
        private const val MAX_RECONNECT_MS     = 60_000L
    }
}
