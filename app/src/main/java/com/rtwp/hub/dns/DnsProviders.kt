package com.rtwp.hub.dns

/** [plain] — адреса обычного DNS (UDP:53) этого же сервиса, запасной путь, если DoH не проходит. */
data class DnsProvider(val id: String, val title: String, val note: String, val url: String, val plain: List<String>)

/**
 * Готовые DNS-сервисы. Основной путь — DoH, чтобы оператор не подменял ответы.
 * Состояние на 30.11.2026: Gemini подменяют GeoHide и Dagami; Comss с 18.11 отдаёт для Gemini
 * настоящие адреса Google; XBox DNS с октября отвечает 0.0.0.0 на всё, кроме Xbox Live.
 */
object DnsProviders {
    const val CUSTOM = "custom"
    const val DEFAULT = "cloudflare"

    val all = listOf(
        DnsProvider("geohide", "GeoHide DNS", "ИИ: Gemini, ChatGPT и др.",
            "https://geohide.ru/dns-query", listOf("193.233.112.88", "159.194.200.33")),
        DnsProvider("dagami", "Dagami DNS", "ИИ: Gemini, ChatGPT и др.",
            "https://dns.dagami.ru/dns-query", listOf("48.102.213.179")),
        DnsProvider("comss", "Comss DNS", "ChatGPT и др.; Gemini с ноября не открывает",
            "https://dns.comss.one/dns-query", listOf("212.109.195.93", "83.220.169.155")),
        DnsProvider("xbox", "XBox DNS", "Сейчас только Xbox Live, ИИ не открывает",
            "https://xbox-dns.ru/dns-query", listOf("111.88.96.54", "111.88.96.55")),
        DnsProvider("cloudflare", "Cloudflare", "Обычный DNS без подмены (ИИ не откроет)",
            "https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1")),
        DnsProvider("google", "Google", "Обычный DNS без подмены (ИИ не откроет)",
            "https://dns.google/dns-query", listOf("8.8.8.8", "8.8.4.4")),
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }
    fun byUrl(url: String) = all.firstOrNull { it.url == url }
}
