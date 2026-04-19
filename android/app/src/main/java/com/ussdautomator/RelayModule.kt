package com.ussdautomator

import com.facebook.react.bridge.*
import com.facebook.react.modules.core.DeviceEventManagerModule

class RelayModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName() = "RelayModule"

    private var client: RelayClient? = null

    @ReactMethod
    fun connect(relayWsUrl: String, promise: Promise) {
        try {
            client?.disconnect()
            client = RelayClient(
                context       = reactApplicationContext,
                relayWsUrl    = relayWsUrl,
                onStatusChange = { connected, message ->
                    emitStatusEvent(connected, message)
                }
            )
            client!!.connect()
            promise.resolve(null)
        } catch (e: Exception) {
            promise.reject("RELAY_CONNECT_FAILED", e.message)
        }
    }

    @ReactMethod
    fun disconnect(promise: Promise) {
        client?.disconnect()
        client = null
        promise.resolve(null)
    }

    @ReactMethod
    fun isConnected(promise: Promise) {
        promise.resolve(client?.isConnected == true)
    }

    private fun emitStatusEvent(connected: Boolean, message: String) {
        try {
            val map = Arguments.createMap().apply {
                putBoolean("connected", connected)
                putString("message", message)
            }
            reactApplicationContext
                .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit("RelayStatus", map)
        } catch (_: Exception) {}
    }
}
