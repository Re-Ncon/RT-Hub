package com.rtwp.hub.dns

/** [plain] — адреса обычного DNS (UDP:53) этого же сервиса, запасной путь, если DoH не проходит. */
data class DnsProvider(val id: String, val title: String, val note: String, val url: String, val plain: List<String>)

/** Готовые DNS-сервисы. Основной путь — DoH, чтобы оператор не подменял ответы. */
object DnsProviders {
    const val CUSTOM = "custom"
    const val DEFAULT = "comss"

    val all = listOf(
        DnsProvider("comss", "Comss DNS", "ИИ-сервисы и часть заблокированных сайтов",
            "https://dns.comss.one/dns-query", listOf("83.220.169.155", "212.109.195.93")),
        DnsProvider("xbox", "XBox DNS", "ИИ-сервисы, игровые сервисы",
            "https://xbox-dns.ru/dns-query", listOf("176.99.11.77", "80.78.247.254")),
        DnsProvider("geohide", "GeoHide DNS", "ИИ-сервисы и сайты, закрытые для России",
            "https://dns.geohide.ru/dns-query", listOf("45.155.204.190", "95.182.120.241")),
        DnsProvider("cloudflare", "Cloudflare", "Обычный DNS без подмены (ИИ не откроет)",
            "https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1")),
        DnsProvider("google", "Google", "Обычный DNS без подмены (ИИ не откроет)",
            "https://dns.google/dns-query", listOf("8.8.8.8", "8.8.4.4")),
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }
    fun byUrl(url: String) = all.firstOrNull { it.url == url }
}
