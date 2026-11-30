package com.rtwp.hub.dpi

/** ByeDPI (GPLv3): локальный SOCKS5-прокси с обходом DPI. jniStart блокирует поток до остановки. */
object ByeDpi {
    init { System.loadLibrary("byedpi") }

    @JvmStatic external fun jniStart(args: Array<String>): Int
    @JvmStatic external fun jniStop()
}

/** hev-socks5-tunnel (MIT): пакеты из tun → соединения через SOCKS5. Методы регистрирует JNI_OnLoad. */
object Tun2Socks {
    init { System.loadLibrary("hev-socks5-tunnel") }

    @JvmStatic external fun TProxyStartService(configPath: String, fd: Int): Boolean
    @JvmStatic external fun TProxyStopService(): Boolean
    @JvmStatic external fun TProxyIsRunning(): Boolean
    @JvmStatic external fun TProxyGetStats(): LongArray?
}
