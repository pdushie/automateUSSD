package com.ussdautomator

import android.content.Context
import android.net.wifi.WifiManager
import com.facebook.react.bridge.*
import com.facebook.react.modules.core.DeviceEventManagerModule
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

class UssdServerModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName() = "UssdServerModule"

    private var server: UssdServer? = null

    /**
     * Emit a React Native event with key "UssdError" so JS listeners receive
     * failures that originate from HTTP API requests (even when the UI is idle).
     */
    private fun emitErrorEvent(payload: JSONObject) {
        emitEvent("UssdError", payload)
    }

    /**
     * Emit a React Native event with key "UssdSuccess" so JS listeners receive
     * successful completions that originate from HTTP API requests.
     */
    private fun emitSuccessEvent(payload: JSONObject) {
        emitEvent("UssdSuccess", payload)
    }

    private fun emitEvent(eventName: String, payload: JSONObject) {
        try {
            val map = Arguments.createMap().apply {
                putString("ussdCode", payload.optString("ussdCode"))
                putString("event", payload.optString("event"))
                putInt("failedAtRun", payload.optInt("failedAtRun"))
                putInt("failedAtStep", payload.optInt("failedAtStep"))
                putString("error", payload.optString("error"))
                putDouble("timestamp", payload.optLong("timestamp").toDouble())

                val responsesArr = payload.optJSONArray("responses")
                if (responsesArr != null) {
                    val rnArr = Arguments.createArray()
                    for (i in 0 until responsesArr.length()) {
                        val item = responsesArr.optJSONObject(i) ?: continue
                        rnArr.pushMap(Arguments.createMap().apply {
                            putBoolean("success", item.optBoolean("success"))
                            putString("response", item.optString("response"))
                        })
                    }
                    putArray("responses", rnArr)
                }
            }
            reactApplicationContext
                .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit(eventName, map)
        } catch (_: Exception) {}
    }

    /**
     * Start the HTTP server on the given port.
     * Resolves with an object: { port, ip, url }
     */
    @ReactMethod
    fun startServer(port: Int, apiToken: String, promise: Promise) {
        try {
            server?.stop()
            val srv = UssdServer(
                port = port,
                context = reactApplicationContext,
                apiToken = apiToken,
                onError = { payload -> emitErrorEvent(payload) },
                onSuccess = { payload -> emitSuccessEvent(payload) }
            )
            srv.start()
            server = srv

            val ip = getDeviceIpAddress()
            val result = Arguments.createMap().apply {
                putInt("port", port)
                putString("ip", ip)
                putString("url", "http://$ip:$port")
            }
            promise.resolve(result)
        } catch (e: Exception) {
            promise.reject("SERVER_START_FAILED", e.message)
        }
    }

    /** Stop the HTTP server. */
    @ReactMethod
    fun stopServer(promise: Promise) {
        server?.stop()
        server = null
        promise.resolve(null)
    }

    /** Returns true if the server is currently running. */
    @ReactMethod
    fun isRunning(promise: Promise) {
        promise.resolve(server?.isAlive == true)
    }

    private fun getDeviceIpAddress(): String {
        // Prefer Wi-Fi IP
        try {
            val wm = reactApplicationContext
                .applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipInt = wm.connectionInfo.ipAddress
            if (ipInt != 0) {
                return String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xff,
                    (ipInt shr 8) and 0xff,
                    (ipInt shr 16) and 0xff,
                    (ipInt shr 24) and 0xff
                )
            }
        } catch (_: Exception) {}

        // Fall back to any active non-loopback IPv4
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { iface ->
                if (!iface.isLoopback && iface.isUp) {
                    iface.inetAddresses.toList().forEach { addr ->
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            return addr.hostAddress ?: "127.0.0.1"
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        return "127.0.0.1"
    }
}
