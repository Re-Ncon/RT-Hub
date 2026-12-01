package com.rtwp.hub

import android.content.Context
import com.rtwp.hub.dns.DnsProviders
import com.rtwp.hub.dns.HostsList
import com.rtwp.hub.dpi.DpiConfig
import com.rtwp.hub.engine.toHex
import java.security.SecureRandom

class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("hub", Context.MODE_PRIVATE)

    // --- Модуль Telegram ---
    var tgEnabled: Boolean
        get() = p.getBoolean("tg_on", true)
        set(v) = p.edit().putBoolean("tg_on", v).apply()

    var port: Int
        get() = p.getInt("port", 1444)
        set(v) = p.edit().putInt("port", v).apply()

    var secret: String
        get() = p.getString("secret", null) ?: newSecret().also { secret = it }
        set(v) = p.edit().putString("secret", v).apply()

    var useCloudflare: Boolean
        get() = p.getBoolean("cf", true)
        set(v) = p.edit().putBoolean("cf", v).apply()

    var useDoh: Boolean
        get() = p.getBoolean("doh", true)
        set(v) = p.edit().putBoolean("doh", v).apply()

    var customCfDomain: String
        get() = p.getString("cf_domain", "") ?: ""
        set(v) = p.edit().putString("cf_domain", v).apply()

    // --- Модуль DNS ---
    var dnsEnabled: Boolean
        get() = p.getBoolean("dns_on", false)
        set(v) = p.edit().putBoolean("dns_on", v).apply()

    var dnsProvider: String
        get() = p.getString("dns_provider", DnsProviders.DEFAULT) ?: DnsProviders.DEFAULT
        set(v) = p.edit().putString("dns_provider", v).apply()

    var dnsCustomUrl: String
        get() = p.getString("dns_custom", "") ?: ""
        set(v) = p.edit().putString("dns_custom", v).apply()

    // --- Модуль обхода DPI ---
    var dpiEnabled: Boolean
        get() = p.getBoolean("dpi_on", false)
        set(v) = p.edit().putBoolean("dpi_on", v).apply()

    var dpiPreset: String
        get() = p.getString("dpi_preset", DpiConfig.DEFAULT) ?: DpiConfig.DEFAULT
        set(v) = p.edit().putString("dpi_preset", v).apply()

    var dpiCustom: String
        get() = p.getString("dpi_custom", null) ?: DpiConfig.byId("standard")!!.args
        set(v) = p.edit().putString("dpi_custom", v).apply()

    var dpiHosts: String
        get() = p.getString("dpi_hosts", null) ?: DpiConfig.defaultHosts
        set(v) = p.edit().putString("dpi_hosts", v).apply()

    /** Сеть, память которой сбросить при следующем запуске ByeDPI (пока он работает, сам пишет её обратно). */
    var dpiLearnReset: String
        get() = p.getString("dpi_learn_reset", "") ?: ""
        set(v) = p.edit().putString("dpi_learn_reset", v).commit().let { }

    /** Правило UDP для сайтов из списка: pass / quic / udp (DnsTun.UDP_*). */
    var dpiUdpMode: String
        get() = p.getString("dpi_udp_mode", com.rtwp.hub.dns.DnsTun.UDP_QUIC) ?: com.rtwp.hub.dns.DnsTun.UDP_QUIC
        set(v) = p.edit().putString("dpi_udp_mode", v).apply()

    /** Исключения из правила UDP: этим сайтам QUIC можно (YouTube на Tele2 работает только по QUIC). */
    var dpiQuicAllow: String
        get() = p.getString("dpi_quic_allow", null) ?: DEFAULT_QUIC_ALLOW
        set(v) = p.edit().putString("dpi_quic_allow", v).apply()

    /**
     * «Прямой путь» — что идёт мимо VPN (быстрее, но без обхода и без нашего DNS):
     * all — все приложения через RT Hub; only — только выбранные; except — все, кроме выбранных.
     */
    var directMode: String
        get() = p.getString("direct_mode", "all") ?: "all"
        set(v) = p.edit().putString("direct_mode", v).apply()

    /** Выбранные приложения (пакеты через запятую) для режимов only / except. */
    var directApps: Set<String>
        get() = (p.getString("direct_apps", "") ?: "").split(',').filter { it.isNotBlank() }.toSet()
        set(v) = p.edit().putString("direct_apps", v.sorted().joinToString(",")).apply()

    /** Домашняя и локальная сеть (192.168.x, 10.x, 172.16–31.x) мимо VPN — Android 13+. */
    var directLan: Boolean
        get() = p.getBoolean("direct_lan", true)
        set(v) = p.edit().putBoolean("direct_lan", v).apply()

    /**
     * Не давать процессору засыпать (wake lock). По умолчанию выключено: из-за него Samsung помечает
     * приложение «энергоёмким», а сеть и так будит телефон при входящих данных (в Doze wake lock игнорируется).
     */
    var keepAwake: Boolean
        get() = p.getBoolean("keep_awake", false)
        set(v) = p.edit().putBoolean("keep_awake", v).apply()

    /** Разрешить отладочные команды через intent (adb). По умолчанию выключено. */
    var adbLab: Boolean
        get() = p.getBoolean("adb_lab", false)
        set(v) = p.edit().putBoolean("adb_lab", v).apply()

    /** Подставной первый пакет QUIC с безобидным именем (обход блокировки QUIC по SNI). */
    var quicDecoy: Boolean
        get() = p.getBoolean("quic_decoy", true)
        set(v) = p.edit().putBoolean("quic_decoy", v).apply()

    /** YouTube резолвить через DNS Google (адреса ближайших серверов Google, без подмены). */
    var ytGoogleDns: Boolean
        get() = p.getBoolean("yt_google_dns", true)
        set(v) = p.edit().putBoolean("yt_google_dns", v).apply()

    /** Отладка: tun напрямую в hev, без нашего DNS. */
    var dpiDirect: Boolean
        get() = p.getBoolean("dpi_direct", false)
        set(v) = p.edit().putBoolean("dpi_direct", v).apply()

    /** Параметры ByeDPI выбранной стратегии. */
    fun dpiStrategy(): String = DpiConfig.byId(dpiPreset)?.args ?: dpiCustom

    /** hosts-список для ИИ: id из HostsList или "off". */
    var hostsSource: String
        get() = p.getString("hosts", HostsList.DEFAULT) ?: HostsList.DEFAULT
        set(v) = p.edit().putString("hosts", v).apply()

    /** Обновлять hosts-список раз в сутки. */
    var hostsAuto: Boolean
        get() = p.getBoolean("hosts_auto", true)
        set(v) = p.edit().putBoolean("hosts_auto", v).apply()

    /** Российские сайты: doh / yandex / system (см. DnsTun). */
    var ruDns: String
        get() = p.getString("ru_dns", "yandex") ?: "yandex"
        set(v) = p.edit().putString("ru_dns", v).apply()

    /** DoH-адрес выбранного DNS-сервиса. */
    fun dnsUrl(): String =
        if (dnsProvider == DnsProviders.CUSTOM) dnsCustomUrl.trim()
        else DnsProviders.byId(dnsProvider)?.url ?: DnsProviders.all.first().url

    fun regenerateSecret() { secret = newSecret() }

    /** Ссылка на прокси: dd-префикс = padded intermediate. */
    fun tgLink(): String = "tg://proxy?server=127.0.0.1&port=$port&secret=dd$secret"
    fun httpsLink(): String = "https://t.me/proxy?server=127.0.0.1&port=$port&secret=dd$secret"

    companion object {
        fun newSecret(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.toHex()
        const val DEFAULT_QUIC_ALLOW = "youtube.com\ngooglevideo.com\nyoutubei.googleapis.com\nytimg.com\nggpht.com\nyoutu.be"
    }
}
