package com.rtwp.hub.engine

/**
 * Домены Cloudflare-воркеров, проксирующих WSS к Telegram (kwsN.<домен>/apiws).
 * Список из оригинального tg-ws-proxy хранится в «зашифрованном» виде
 * (сдвиг Цезаря + .com вместо .co.uk), чтобы его не выгребали поиском.
 */
object CfDomains {
    private val ENC = listOf(
        "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com",
        "awzwsldi.com", "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com", "dmohrsgmohcrwb.com",
        "vwbmtmoi.com", "khgrre.com", "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com",
        "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com", "efabnxaowuzs.com", "zaftuzsftqdq.com",
    )

    fun defaults(): List<String> = ENC.map(::decode).filter { it.isNotEmpty() }

    fun decode(s: String): String {
        if (!s.endsWith(".com")) return s
        val p = s.dropLast(4)
        val n = p.count { it in 'a'..'z' || it in 'A'..'Z' } % 26
        val sb = StringBuilder()
        for (c in p) sb.append(
            when (c) {
                in 'a'..'z' -> 'a' + ((c - 'a' - n + 26) % 26)
                in 'A'..'Z' -> 'A' + ((c - 'A' - n + 26) % 26)
                else -> c
            }
        )
        return sb.append(".co.uk").toString().lowercase()
    }

    /** Чистим ввод пользователя: убираем схему, путь и пробелы. */
    fun normalize(input: String): String =
        input.trim().lowercase()
            .removePrefix("https://").removePrefix("http://").removePrefix("wss://").removePrefix("ws://")
            .substringBefore('/').substringBefore('?').trimEnd('.')

    /**
     * Хост и путь для подключения через воркер:
     *  - имя.workers.dev → один хост, DC в параметрах (?dc=N&m=0|1)
     *  - свой домен      → kwsN.<домен>/apiws (нужен wildcard-маршрут домена на воркер)
     */
    fun endpoint(domain: String, dc: Int, isMedia: Boolean): Pair<String, String> =
        if (domain.endsWith(".workers.dev")) domain to "/apiws?dc=$dc&m=${if (isMedia) 1 else 0}"
        else "kws$dc.$domain" to "/apiws"

    /** Для логов: показываем только половину имени. */
    fun mask(d: String): String {
        val name = d.substringBefore('.')
        return name.take(name.length / 2) + "*".repeat(name.length - name.length / 2) + "." + d.substringAfter('.')
    }
}
