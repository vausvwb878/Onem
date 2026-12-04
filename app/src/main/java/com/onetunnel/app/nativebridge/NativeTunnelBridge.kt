package com.onetunnel.app.nativebridge

object NativeTunnelBridge {

    interface ProtectCallback {
        fun protectSocket(fd: Int): Boolean
    }

    interface TunnelEventCallback {
        fun onNativeLog(level: Int, tag: String, message: String)
        fun onStatsUpdate(txBytes: Long, rxBytes: Long)
        fun onTunnelStopped(reason: String?)
    }

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("onetunnel_core")
            isLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            isLoaded = false
            loadError = e.message ?: "libonetunnel_core.so belum dikompilasi (jalankan ./build.sh)"
        }
    }

    fun ensureLoaded(): Boolean {
        if (isLoaded) return true
        return try {
            System.loadLibrary("onetunnel_core")
            isLoaded = true
            loadError = null
            true
        } catch (e: UnsatisfiedLinkError) {
            loadError = e.message ?: "libonetunnel_core.so belum dikompilasi (jalankan ./build.sh)"
            false
        }
    }

    external fun nativeStartTunnel(
        tunFd: Int,
        configJson: String,
        protectCallback: ProtectCallback,
        eventCallback: TunnelEventCallback
    ): Int

    external fun nativeStopTunnel()

    external fun nativeIsRunning(): Boolean

    external fun nativeGetVersion(): String
}
