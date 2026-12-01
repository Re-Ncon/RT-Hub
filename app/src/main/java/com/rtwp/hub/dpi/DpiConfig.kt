package com.rtwp.hub.dpi

data class DpiPreset(val id: String, val title: String, val note: String, val args: String)

/** Список сайтов и стратегии ByeDPI. $HOSTS заменяется путём к файлу со списком. */
object DpiConfig {
    const val PORT = 11080
    const val CUSTOM = "custom"
    const val DEFAULT = "auto"

    val presets = listOf(
        DpiPreset(
            "auto", "Авто",
            "Самообучение: цепочка лучших стратегий из подбора. Если сайт не ответил или соединение замерло — " +
                "сразу пробуем следующую и запоминаем удачную для сайта и сети (оператор / Wi-Fi)",
            DpiLearn.MARK
        ),
        DpiPreset(
            "standard", "Стандарт",
            "disorder + разрез TLS-записи; если не помогло — fake. UDP (QUIC, звонки Discord) — 1 фейковый пакет",
            "-Ku -a1 -An -Kt,h -H \$HOSTS -d1 -s1+s -r1+s -At,r,s -Kt,h -H \$HOSTS -f-1 -t8 -r1+s -An"
        ),
        DpiPreset(
            "tcp", "Только TCP",
            "Как «Стандарт», но UDP не трогаем (если ломаются звонки или игры)",
            "-Kt,h -H \$HOSTS -d1 -s1+s -r1+s -At,r,s -Kt,h -H \$HOSTS -f-1 -t8 -r1+s -An"
        ),
        DpiPreset(
            "split", "Мягкий",
            "Только разрез по SNI и OOB-байт — самый лёгкий вариант",
            "-Kt,h -H \$HOSTS -s1+s -o2+s -r1+s -At,r,s -Kt,h -H \$HOSTS -d1 -s1+s -An"
        ),
    )

    fun byId(id: String) = presets.firstOrNull { it.id == id }

    /** Сайты, к которым применяется обход (поддомены тоже). */
    val defaultHosts = """
        youtube.com
        youtu.be
        googlevideo.com
        ytimg.com
        ggpht.com
        youtube-nocookie.com
        youtubei.googleapis.com
        youtubekids.com
        discord.com
        discord.gg
        discord.media
        discordapp.com
        discordapp.net
        discordcdn.com
        discord-attachments-uploads-prd.storage.googleapis.com
        instagram.com
        cdninstagram.com
        facebook.com
        fbcdn.net
        x.com
        twitter.com
        twimg.com
        t.co
        rutracker.org
        rutracker.cc
        rutor.info
        nnmclub.to
        linkedin.com
        licdn.com
        patreon.com
        soundcloud.com
        sndcdn.com
        proton.me
        medium.com
    """.trimIndent()

    fun parseHosts(text: String): List<String> =
        text.split(Regex("[\\s,;]+")).map { it.trim().lowercase().removePrefix("*.").removePrefix(".") }
            .filter { it.contains('.') && !it.startsWith("#") }.distinct()

    /** Аргументы командной строки ByeDPI. */
    fun buildArgs(strategy: String, hostsFile: String): Array<String> {
        val parts = strategy.replace("\$HOSTS", hostsFile).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return (listOf("ciadpi", "-i", "127.0.0.1", "-p", PORT.toString()) + parts).toTypedArray()
    }

    fun hevConfig(mtu: Int) = """
        tunnel:
          mtu: $mtu
        socks5:
          port: $PORT
          address: 127.0.0.1
          udp: 'udp'
        misc:
          task-stack-size: 81920
          connect-timeout: 10000
          read-write-timeout: 300000
          log-level: warn
    """.trimIndent() + "\n"
}
