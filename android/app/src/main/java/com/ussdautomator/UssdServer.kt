package com.ussdautomator

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors

/**
 * Embedded HTTP server using Java's built-in ServerSocket — no third-party library needed.
 *
 * Routes:
 *   GET  /               → web UI (index.html from assets)
 *   GET  /status         → health check (requires auth if token set)
 *   POST /run-ussd       → execute a USSD sequence (requires auth if token set)
 *   GET  /tasks          → list all saved tasks
 *   POST /tasks          → create a task  (body: task JSON)
 *   PUT  /tasks/{id}     → update a task
 *   DELETE /tasks/{id}   → delete a task
 *   GET  /history        → execution log (last 100 entries)
 *   DELETE /history      → clear execution log
 */
class UssdServer(
    private val port: Int,
    private val context: Context,
    private val apiToken: String,
    private val onError: ((errorPayload: JSONObject) -> Unit)? = null,
    private val onSuccess: ((successPayload: JSONObject) -> Unit)? = null
) {
    private val executor = Executors.newCachedThreadPool()
    private val db by lazy { UssdDatabase(context) }
    private val jobQueue = UssdJobQueue()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    val isAlive: Boolean
        get() = running && serverSocket?.isClosed == false

    fun start() {
        if (running) return
        running = true
        executor.execute { acceptLoop() }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    // ── Accept loop ───────────────────────────────────────────────────────────

    private fun acceptLoop() {
        try {
            val ss = ServerSocket(port)
            serverSocket = ss
            while (running) {
                try {
                    val socket = ss.accept()
                    executor.execute { handleSocket(socket) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        } catch (_: Exception) {
            running = false
        }
    }

    // ── Request handler ───────────────────────────────────────────────────────

    private fun handleSocket(socket: Socket) {
        try {
            socket.use {
                val reader = BufferedReader(InputStreamReader(it.inputStream))
                val out = it.outputStream

                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val uri = parts[1].substringBefore("?")

                val headers = mutableMapOf<String, String>()
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                        if (key == "content-length") contentLength = value.toIntOrNull() ?: 0
                    }
                }

                val body = if (contentLength > 0 && method == "POST") {
                    val chars = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(chars, read, contentLength - read)
                        if (n < 0) break
                        read += n
                    }
                    String(chars, 0, read)
                } else ""

                when {
                    method == "GET" && (uri == "/" || uri == "/index.html") ->
                        sendWebUi(out)
                    method == "GET" && uri == "/favicon.ico" ->
                        sendRaw(out, 204, "No Content", "text/plain", "")
                    !checkAuth(headers, out) -> { /* 401 already sent */ }
                    method == "GET" && uri == "/status" ->
                        handleStatus(out)
                    method == "GET" && uri == "/queue" ->
                        sendJsonResponse(out, 200, JSONObject().apply {
                            put("pending", jobQueue.getPendingCount())
                            put("running", jobQueue.getRunningCount())
                            put("jobs", jobQueue.getSnapshot())
                        })
                    method == "POST" && uri == "/run-ussd" ->
                        handleRunUssd(out, body)
                    method == "GET" && uri == "/tasks" ->
                        sendJsonResponse(out, 200, JSONObject().apply { put("tasks", db.getAllTasks()) })
                    method == "POST" && uri == "/tasks" ->
                        handleCreateTask(out, body)
                    (method == "PUT" || method == "PATCH") && uri.startsWith("/tasks/") ->
                        handleUpdateTask(out, uri, body)
                    method == "DELETE" && uri.startsWith("/tasks/") ->
                        handleDeleteTask(out, uri)
                    method == "GET" && uri == "/history" ->
                        sendJsonResponse(out, 200, JSONObject().apply { put("history", db.getHistory()) })
                    method == "DELETE" && uri == "/history" -> {
                        db.clearHistory()
                        sendJsonResponse(out, 200, JSONObject().apply { put("success", true) })
                    }
                    else ->
                        sendJsonError(out, 404, "Endpoint not found.")
                }
            }
        } catch (_: Exception) {}
    }

    // ── Auth ──────────────────────────────────────────────────────────────────

    private fun checkAuth(headers: Map<String, String>, out: OutputStream): Boolean {
        if (apiToken.isEmpty()) return true
        if ((headers["x-api-token"] ?: "") != apiToken) {
            sendJsonError(out, 401, "Invalid or missing X-Api-Token header.")
            return false
        }
        return true
    }

    // ── Route handlers ────────────────────────────────────────────────────────

    private fun sendWebUi(out: OutputStream) {
        try {
            val html = context.assets.open("webui/index.html").bufferedReader().readText()
            sendRaw(out, 200, "OK", "text/html; charset=utf-8", html)
        } catch (e: Exception) {
            sendJsonError(out, 500, "Web UI assets not found: ${e.message}")
        }
    }

    private fun handleStatus(out: OutputStream) {
        sendJsonResponse(out, 200, JSONObject().apply {
            put("status", "ok")
            put("service", "UssdAutomator")
        })
    }

    private fun handleCreateTask(out: OutputStream, rawBody: String) {
        try {
            val json = JSONObject(rawBody.ifBlank { "{}" })
            if (json.optString("ussdCode").isBlank()) {
                sendJsonError(out, 400, "Missing required field: ussdCode"); return
            }
            val id = db.insertTask(json)
            sendJsonResponse(out, 200, JSONObject().apply {
                put("success", true)
                put("id", id)
            })
        } catch (e: Exception) {
            sendJsonError(out, 500, e.message ?: "Failed to save task")
        }
    }

    private fun handleUpdateTask(out: OutputStream, uri: String, rawBody: String) {
        val id = uri.removePrefix("/tasks/").toLongOrNull()
            ?: run { sendJsonError(out, 400, "Invalid task ID"); return }
        try {
            val json = JSONObject(rawBody.ifBlank { "{}" })
            val updated = db.updateTask(id, json)
            if (updated == 0) sendJsonError(out, 404, "Task not found")
            else sendJsonResponse(out, 200, JSONObject().apply { put("success", true) })
        } catch (e: Exception) {
            sendJsonError(out, 500, e.message ?: "Failed to update task")
        }
    }

    private fun handleDeleteTask(out: OutputStream, uri: String) {
        val id = uri.removePrefix("/tasks/").toLongOrNull()
            ?: run { sendJsonError(out, 400, "Invalid task ID"); return }
        val deleted = db.deleteTask(id)
        if (deleted == 0) sendJsonError(out, 404, "Task not found")
        else sendJsonResponse(out, 200, JSONObject().apply { put("success", true) })
    }

    private fun handleRunUssd(out: OutputStream, rawBody: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            sendJsonError(out, 500, "USSD API requires Android 8.0 (API 26) or higher.")
            return
        }

        try {
            val json = JSONObject(rawBody.ifBlank { "{}" })

            // Support running a saved task by name: POST {"taskName": "My Task"}
            // Any inline fields (ussdCode, repeatCount, etc.) override the task's stored values.
            val taskName = json.optString("taskName").takeIf { it.isNotBlank() }
            val taskDefaults: JSONObject? = if (taskName != null) {
                db.getTaskByName(taskName)
                    ?: run { sendJsonError(out, 404, "No task found with name: $taskName"); return }
            } else null

            val ussdCode = json.optString("ussdCode").takeIf { it.isNotBlank() }
                ?: taskDefaults?.optString("ussdCode")?.takeIf { it.isNotBlank() }
                ?: run { sendJsonError(out, 400, "Missing required field: ussdCode (or provide taskName)"); return }

            val sequenceArr = json.optJSONArray("sequence") ?: taskDefaults?.optJSONArray("sequence")
            val sequence: List<String> = if (sequenceArr != null)
                (0 until sequenceArr.length()).map { sequenceArr.getString(it) }
            else emptyList()

            val repeatCount = if (json.has("repeatCount")) json.getInt("repeatCount")
                             else taskDefaults?.optInt("repeatCount", 1) ?: 1
            val repeatCountClamped = repeatCount.coerceAtLeast(1).coerceAtMost(100)
            val simSlot = if (json.has("simSlot")) json.getInt("simSlot")
                         else taskDefaults?.optInt("simSlot", -1) ?: -1
            val callbackUrl = json.optString("callbackUrl").takeIf { it.isNotBlank() }
                ?: taskDefaults?.optString("callbackUrl")?.takeIf { it.isNotBlank() }
            val successCallbackUrl = json.optString("successCallbackUrl").takeIf { it.isNotBlank() }
                ?: taskDefaults?.optString("successCallbackUrl")?.takeIf { it.isNotBlank() }

            val result = jobQueue.submit(ussdCode, repeatCountClamped) {
                executor.submit<UssdExecutor.SequenceResult> {
                    UssdExecutor(context).runSequence(ussdCode, sequence, repeatCountClamped, simSlot)
                }.get()
            }

            // For multi-step sequences the intermediate responses are menu prompts used
            // purely for navigation.  Only the last response per run is the actual result.
            // Collect one final response per run (grouped by stepsPerRun).
            val stepsPerRun = if (sequence.isEmpty()) 1 else sequence.size + 1
            val finalResponses = if (result.responses.isEmpty()) {
                result.responses
            } else {
                // Pick the last response of each run
                (0 until repeatCountClamped).mapNotNull { run ->
                    val startIdx = run * stepsPerRun
                    val endIdx = minOf(startIdx + stepsPerRun, result.responses.size)
                    if (startIdx >= result.responses.size) null
                    else result.responses.subList(startIdx, endIdx).lastOrNull()
                }
            }

            val responsesArr = JSONArray()
            finalResponses.forEachIndexed { i, r ->
                responsesArr.put(JSONObject().apply {
                    put("run", i + 1)
                    put("success", r.success)
                    put("response", r.response)
                })
            }

            val responseBody = JSONObject().apply {
                put("success", !result.hasFailure)
                put("ussdCode", ussdCode)
                put("repeatCount", repeatCountClamped)
                put("responses", responsesArr)
                if (result.hasFailure) {
                    put("error", result.failureMessage ?: "USSD step failed")
                    put("failedAtRun", result.failedAtRun)
                    put("failedAtStep", result.failedAtStep)
                }
            }

            if (result.hasFailure) {
                val errorMsg = result.failureMessage ?: "USSD step failed"
                // Log each completed run; mark the last one (which failed) accordingly
                finalResponses.forEachIndexed { i, r ->
                    val isFailed = i == finalResponses.lastIndex
                    db.logExecution(ussdCode, sequence, !isFailed, r.response,
                        if (isFailed) errorMsg else "")
                }
                if (finalResponses.isEmpty()) {
                    db.logExecution(ussdCode, sequence, false, "", errorMsg)
                }

                val errPayload = buildErrorPayload(
                    ussdCode, result.failedAtRun, result.failedAtStep, errorMsg, responsesArr
                )
                onError?.invoke(errPayload)
                val errorUrl = callbackUrl
                errorUrl?.let { url -> executor.execute { sendWebhook(url, errPayload) } }
            } else {
                // Log each run separately so history shows one entry per repetition
                finalResponses.forEach { r ->
                    db.logExecution(ussdCode, sequence, r.success, r.response)
                }

                val successPayload = buildSuccessPayload(ussdCode, repeatCountClamped, responsesArr)
                onSuccess?.invoke(successPayload)
                val successUrl = successCallbackUrl ?: callbackUrl
                successUrl?.let { url -> executor.execute { sendWebhook(url, successPayload) } }
            }

            sendJsonResponse(out, 200, responseBody)

        } catch (e: Exception) {
            val errPayload = buildErrorPayload(
                "unknown", 0, 0, e.message ?: "Unexpected error", JSONArray()
            )
            onError?.invoke(errPayload)
            sendJsonError(out, 500, e.message ?: "Unknown error")
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun buildSuccessPayload(
        ussdCode: String, repeatCount: Int, responses: JSONArray
    ): JSONObject = JSONObject().apply {
        put("event", "ussd_success")
        put("ussdCode", ussdCode)
        put("repeatCount", repeatCount)
        put("responses", responses)
        put("timestamp", System.currentTimeMillis())
    }

    private fun buildErrorPayload(
        ussdCode: String, failedAtRun: Int, failedAtStep: Int,
        message: String, responses: JSONArray
    ): JSONObject = JSONObject().apply {
        put("event", "ussd_error")
        put("ussdCode", ussdCode)
        put("failedAtRun", failedAtRun)
        put("failedAtStep", failedAtStep)
        put("error", message)
        put("responses", responses)
        put("timestamp", System.currentTimeMillis())
    }

    private fun sendWebhook(callbackUrl: String, payload: JSONObject) {
        try {
            val conn = URL(callbackUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("User-Agent", "UssdAutomator/1.0")
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }

    private fun sendJsonResponse(out: OutputStream, status: Int, body: JSONObject) =
        sendRaw(out, status, statusText(status), "application/json", body.toString())

    private fun sendJsonError(out: OutputStream, status: Int, message: String) =
        sendRaw(out, status, statusText(status), "application/json",
            JSONObject().apply { put("success", false); put("error", message) }.toString())

    private fun sendRaw(out: OutputStream, status: Int, statusText: String, mime: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status $statusText\r\n" +
                "Content-Type: $mime\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"
        401 -> "Unauthorized"; 404 -> "Not Found"; 500 -> "Internal Server Error"
        else -> "Unknown"
    }
}
