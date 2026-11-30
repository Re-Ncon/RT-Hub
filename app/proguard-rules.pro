# RTWP не использует рефлексию — дефолтных правил достаточно.

# Нативные методы ByeDPI и hev-socks5-tunnel (JNI ищет классы и методы по имени)
-keep class com.rtwp.hub.dpi.ByeDpi { *; }
-keep class com.rtwp.hub.dpi.Tun2Socks { *; }
