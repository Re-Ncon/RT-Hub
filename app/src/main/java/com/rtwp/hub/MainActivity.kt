package com.rtwp.hub

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rtwp.hub.dns.DnsCheck
import com.rtwp.hub.dns.DnsProviders
import com.rtwp.hub.dns.HostsList
import com.rtwp.hub.dpi.DpiConfig
import com.rtwp.hub.dpi.DpiTester
import com.rtwp.hub.engine.AppLog
import com.rtwp.hub.engine.Diagnostics
import com.rtwp.hub.engine.Level
import com.rtwp.hub.engine.ProxyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent { HubTheme { App() } }
        labFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        labFromIntent(intent)
    }

    /** Лаборатория стратегий для отладки через adb (см. DpiTester.lab). */
    private fun labFromIntent(i: Intent?) {
        // команды через adb — только если пользователь сам включил «Отладку через adb» (иначе их может послать любое приложение)
        if (i == null || !Settings(this).adbLab) return
        if (i?.getBooleanExtra("hub_start", false) == true) { i.removeExtra("hub_start"); HubService.apply(this) }
        i?.getStringExtra("quic_sni")?.let { q -> i.removeExtra("quic_sni")
            val p = q.split('|')
            com.rtwp.hub.dpi.QuicProbe.experiment(p[0], p[1].split(','), p.getOrElse(2) { "1200" }.split(',').map { it.toInt() })
        }
        i?.getStringExtra("quic_var")?.let { q -> i.removeExtra("quic_var")
            val p = q.split('|'); com.rtwp.hub.dpi.QuicProbe.variants(p[0], p[1])
        }
        i?.getStringExtra("quic_probe")?.let { q -> i.removeExtra("quic_probe"); com.rtwp.hub.dpi.DpiTester.quicProbe(q.split(',')) }
        val s = i?.getStringExtra("lab_s") ?: return
        val h = i.getStringExtra("lab_h") ?: return
        i.removeExtra("lab_s")
        com.rtwp.hub.dpi.DpiTester.logCerts = i.getBooleanExtra("lab_cert", false)
        com.rtwp.hub.dpi.DpiTester.lab(this,
            s.split(';').map { it.trim() }.filter { it.isNotEmpty() },
            h.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            i.getIntExtra("lab_n", 1))
    }
}

// ---------------- Оформление (в духе Zapret Manager) ----------------

private object C {
    val bg = Color(0xFF0E0E10)
    val card = Color(0xFF17171A)
    val card2 = Color(0xFF1F1F24)
    val border = Color(0xFF2A2A30)
    val text = Color(0xFFECECEF)
    val muted = Color(0xFF9A9AA3)
    /** Синий логотипа (улитка) — заливки: кнопки, переключатели, выбранное; текст на нём белый. */
    val accent = Color(0xFF064481)
    val onAccent = Color.White
    /** Тот же синий светлее — для текста и тонких линий на тёмном фоне (иначе тёмно-синий не виден). */
    val accentBright = Color(0xFF4A8FDB)
    val green = Color(0xFF3DDC84)
    val red = Color(0xFFFF5F57)
    val warn = Color(0xFFE0A000)
}

@Composable
fun HubTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = C.accent, onPrimary = C.onAccent, background = C.bg, surface = C.card,
            onSurface = C.text, onBackground = C.text, surfaceVariant = C.card2, onSurfaceVariant = C.muted,
            error = C.red, outline = C.border,
        ),
        content = content
    )
}

private enum class Page { HOME, TELEGRAM, DNS, DPI, PHONE, LOG, HELP, ABOUT }

@Composable
fun App() {
    val ctx = LocalContext.current
    val settings = remember { Settings(ctx) }
    val st by HubService.state.collectAsState()
    var page by remember { mutableStateOf(Page.HOME) }
    BackHandler(enabled = page != Page.HOME) { page = Page.HOME }

    var tgOn by remember { mutableStateOf(settings.tgEnabled) }
    var dnsOn by remember { mutableStateOf(settings.dnsEnabled) }
    var dpiOn by remember { mutableStateOf(settings.dpiEnabled) }
    var activeConns by remember { mutableIntStateOf(0) }
    var dnsCount by remember { mutableIntStateOf(0) }
    var hostsHits by remember { mutableIntStateOf(0) }
    LaunchedEffect(st.running) {
        while (st.running) {
            activeConns = ProxyEngine.activeConnections()
            dnsCount = HubService.dnsAnswered()
            hostsHits = HubService.hostsHits()
            delay(1000)
        }
    }

    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) HubService.apply(ctx)
        else Toast.makeText(ctx, "Без разрешения на VPN модули DNS и обхода DPI не работают", Toast.LENGTH_LONG).show()
    }
    val actions = remember {
        object : Actions {
            override fun startOrApply() {
                if (settings.dnsEnabled || settings.dpiEnabled) {
                    VpnService.prepare(ctx)?.let { vpnLauncher.launch(it); return }
                }
                HubService.apply(ctx)
            }
            override fun changed() { if (HubService.state.value.running) startOrApply() }
            override fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
            override fun open(url: String) {
                try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { toast("Нет браузера") }
            }
            override fun copy(text: String, what: String) {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(what, text))
                toast("$what скопирован")
            }
        }
    }

    Box(Modifier.fillMaxSize().background(C.bg)) {
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
            when (page) {
                Page.HOME -> Home(
                    st, tgOn, dnsOn, dpiOn, activeConns, dnsCount, settings, actions,
                    onTg = { tgOn = it; settings.tgEnabled = it; actions.changed() },
                    onDns = { dnsOn = it; settings.dnsEnabled = it; actions.changed() },
                    onDpi = { dpiOn = it; settings.dpiEnabled = it; actions.changed() },
                    go = { page = it },
                )
                Page.TELEGRAM -> TelegramPage(st, tgOn, activeConns, settings, actions, { page = Page.HOME }) {
                    tgOn = it; settings.tgEnabled = it; actions.changed()
                }
                Page.DNS -> DnsPage(st, dnsOn, dnsCount, hostsHits, settings, actions, { page = Page.HOME }) {
                    dnsOn = it; settings.dnsEnabled = it; actions.changed()
                }
                Page.DPI -> DpiPage(st, dpiOn, settings, actions, { page = Page.HOME }) {
                    dpiOn = it; settings.dpiEnabled = it; actions.changed()
                }
                Page.PHONE -> PhonePage(settings, actions) { page = Page.HOME }
                Page.LOG -> LogPage(actions) { page = Page.HOME }
                Page.HELP -> HelpPage { page = Page.HOME }
                Page.ABOUT -> AboutPage(actions) { page = Page.HOME }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private interface Actions {
    fun startOrApply()
    fun changed()
    fun toast(s: String)
    fun open(url: String)
    fun copy(text: String, what: String)
}

// ---------------- Главная ----------------

@Composable
private fun Home(
    st: HubService.State, tgOn: Boolean, dnsOn: Boolean, dpiOn: Boolean, conns: Int, dnsCount: Int,
    settings: Settings, a: Actions, onTg: (Boolean) -> Unit, onDns: (Boolean) -> Unit, onDpi: (Boolean) -> Unit,
    go: (Page) -> Unit,
) {
    val ctx = LocalContext.current
    var update by remember { mutableStateOf<Release?>(null) }
    LaunchedEffect(Unit) { update = withContext(Dispatchers.IO) { runCatching { Updater.check() }.getOrNull() } }

    // Заголовок
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
        Box(Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).background(Color.White), contentAlignment = Alignment.Center) {
            Image(painterResource(R.mipmap.ic_launcher_fg), null, Modifier.requiredSize(68.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Row {
                Text("RT ", color = C.text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("Hub", color = C.accentBright, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
            Text("by Re-Ncon · v${BuildConfig.VERSION_NAME}", color = C.muted, fontSize = 13.sp)
        }
    }

    update?.let { u ->
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.accent)
                .clickable { a.open(u.apkUrl ?: u.pageUrl) }.padding(14.dp)
        ) {
            Column {
                Text("Доступна версия ${u.version}", color = C.onAccent, fontWeight = FontWeight.Bold)
                Text("Нажми, чтобы скачать APK", color = C.onAccent, fontSize = 12.sp)
            }
        }
    }

    Spacer(Modifier.height(12.dp))
    Section("Статус") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(if (st.running) C.green else C.muted, 12.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (st.running) "Работает" else "Остановлено", color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Text(
                    if (st.running) listOfNotNull(
                        "Telegram".takeIf { st.telegram }, "DNS".takeIf { st.dns }, "обход DPI".takeIf { st.dpi }
                    ).joinToString(" · ") else "Включи модули и нажми «Запустить»",
                    color = C.muted, fontSize = 13.sp
                )
            }
        }
        BigButton(if (st.running) "Остановить" else "Запустить", danger = st.running) {
            if (st.running) HubService.stop(ctx) else if (!tgOn && !dnsOn && !dpiOn) a.toast("Включи хотя бы один модуль") else a.startOrApply()
        }
    }

    Group("Обход блокировок")
    NavRow(Icons.Filled.Send, "Telegram", if (st.telegram) "127.0.0.1:${settings.port} · соединений: $conns" else "Прокси через WebSocket и Cloudflare",
        active = st.telegram, checked = tgOn, onCheck = onTg) { go(Page.TELEGRAM) }
    NavRow(Icons.Filled.Build, "Обход DPI", if (st.dpi) "Работает · ByeDPI" else "YouTube, Discord и другие (ByeDPI)",
        active = st.dpi, checked = dpiOn, onCheck = onDpi) { go(Page.DPI) }

    Group("Сеть")
    NavRow(Icons.Filled.LocationOn, "DNS и Hosts", if (st.dns) "${st.dnsName} · ответов: $dnsCount" else "Доступ к ИИ: ChatGPT, Gemini, Claude",
        active = st.dns, checked = dnsOn, onCheck = onDns) { go(Page.DNS) }

    Group("Сервис")
    NavRow(Icons.Filled.Phone, "Телефон и скорость", "Память, батарея, задержка, прямой путь", active = false, checked = null) { go(Page.PHONE) }
    NavRow(Icons.Filled.List, "Лог", "Что происходит внутри", active = false, checked = null) { go(Page.LOG) }
    NavRow(Icons.Filled.Info, "Справка", "Что делает каждая кнопка", active = false, checked = null) { go(Page.HELP) }
    NavRow(Icons.Filled.Star, "О проекте", "GitHub, обновления, поддержать", active = false, checked = null) { go(Page.ABOUT) }
}

// ---------------- Telegram ----------------

@Composable
private fun TelegramPage(st: HubService.State, on: Boolean, conns: Int, s: Settings, a: Actions, back: () -> Unit, onToggle: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    var useCf by remember { mutableStateOf(s.useCloudflare) }
    var useDoh by remember { mutableStateOf(s.useDoh) }
    var cfDomain by remember { mutableStateOf(s.customCfDomain) }
    var port by remember { mutableStateOf(s.port.toString()) }
    var secret by remember { mutableStateOf(s.secret) }
    var busy by remember { mutableStateOf(false) }

    PageHeader("Telegram", "Прокси через WebSocket и Cloudflare (движок RTWP)", back)

    Section("Модуль") {
        ToggleRow("Включить", if (st.telegram) "127.0.0.1:${s.port} · соединений: $conns" else "Выключен", on, onToggle)
        BigButton("Применить в Telegram", enabled = st.telegram) {
            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.tgLink()))) } catch (e: ActivityNotFoundException) {
                try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.httpsLink()))) } catch (_: Exception) { a.toast("Telegram не найден") }
            }
        }
        Hint("Один раз добавь прокси в Telegram этой кнопкой — дальше он подключается сам, пока RT Hub работает.")
    }

    Section("Подключение") {
        ToggleRow("Защищённый DNS (DoH)", "Адреса серверов Telegram через 1.1.1.1 / 8.8.8.8 по HTTPS", useDoh) {
            useDoh = it; s.useDoh = it
        }
        ToggleRow("Обход через Cloudflare", "Если прямое подключение к Telegram заблокировано", useCf) {
            useCf = it; s.useCloudflare = it; a.changed()
        }
        if (useCf) Field(cfDomain, "Свой CF-воркер: имя.workers.dev или домен") { cfDomain = it.trim(); s.customCfDomain = cfDomain }
    }

    Section("Прокси") {
        Field(port, "Порт (1024–65535)", number = true) { v ->
            port = v.filter(Char::isDigit).take(5)
            port.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { s.port = it }
        }
        Text("Секрет", color = C.muted, fontSize = 12.sp)
        Text(secret, color = C.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        FlowRow2 {
            Chip("Новый секрет") { s.regenerateSecret(); secret = s.secret; a.changed() }
            Chip("Копировать ссылку") { a.copy(s.httpsLink(), "Ссылка") }
            if (st.running) Chip("Применить порт и домен") { a.startOrApply() }
        }
    }

    Section("Диагностика") {
        BigButton(if (busy) "Идёт проверка…" else "Диагностика сети", secondary = true, enabled = !busy) {
            busy = true
            Thread { try { Diagnostics.run(s.customCfDomain) } finally { busy = false } }.start()
        }
        Hint("Результат — в разделе «Лог».")
    }
}

// ---------------- DNS и Hosts ----------------

@Composable
private fun DnsPage(st: HubService.State, on: Boolean, count: Int, hits: Int, s: Settings, a: Actions, back: () -> Unit, onToggle: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    var hosts by remember { mutableStateOf(s.hostsSource) }
    var provider by remember { mutableStateOf(s.dnsProvider) }
    var customUrl by remember { mutableStateOf(s.dnsCustomUrl) }
    var auto by remember { mutableStateOf(s.hostsAuto) }
    var ru by remember { mutableStateOf(s.ruDns) }
    var busy by remember { mutableStateOf(false) }
    var updated by remember(hosts) { mutableLongStateOf(HostsList.updatedAt(ctx, hosts)) }
    val fmt = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }

    PageHeader("DNS и Hosts", "Доступ к ИИ-сервисам через подмену адресов", back)

    Section("Модуль") {
        ToggleRow(
            "Включить", if (st.dns) "${st.dnsName} · ответов: $count · из списка: $hits" else "Работает как VPN, но через него идут только DNS-запросы",
            on, onToggle
        )
    }

    Section("Hosts-список для ИИ") {
        Options(
            listOf(HostsList.OFF to "Выключен") + HostsList.sources.map { it.id to it.title }, hosts
        ) { hosts = it; s.hostsSource = it; a.changed() }
        val src = HostsList.byId(hosts)
        if (src != null) {
            Hint(
                "Адреса ChatGPT, Gemini, Claude и других сервисов из списка ${src.title} (${src.note.lowercase()}). " +
                    "Остальные сайты — через DNS ниже."
            )
            ToggleRow(
                "Обновлять раз в сутки",
                if (auto) "Свежий список скачивается сам, пока RT Hub работает" else "Список обновляется только кнопкой",
                auto
            ) { auto = it; s.hostsAuto = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (updated > 0) "Скачан: ${fmt.format(Date(updated))}" else "Ещё не скачан",
                    color = C.muted, fontSize = 12.sp, modifier = Modifier.weight(1f)
                )
                Chip(if (busy) "Скачиваю…" else "Обновить сейчас") {
                    if (busy) return@Chip
                    busy = true
                    Thread {
                        try {
                            val t = HostsList.download(ctx, hosts)
                            t.probe()
                            HubService.replaceHosts(t)
                            updated = t.updated
                        } catch (e: Exception) {
                            AppLog.w("Hosts: ${e.message}")
                        } finally { busy = false }
                    }.start()
                }
            }
        } else Hint("Без списка адреса ИИ берутся у выбранного DNS-сервиса.")
    }

    Section("Российские сайты — .ru, .su, .рф") {
        Text("У кого узнавать их адреса", color = C.muted, fontSize = 12.sp)
        Options(listOf("doh" to "Через DoH", "yandex" to "Яндекс DNS", "system" to "DNS провайдера"), ru) {
            ru = it; s.ruDns = it; a.changed()
        }
        Hint(
            when (ru) {
                "yandex" -> "Адреса сайтов в .ru, .su и .рф — у Яндекс DNS (77.88.8.8, 77.88.8.1): российские сайты открываются с ближайших серверов. Эти запросы идут без шифрования, остальные — через DoH."
                "system" -> "Адреса сайтов в .ru, .su и .рф — у DNS оператора или Wi-Fi. Без шифрования, остальные — через DoH."
                else -> "Все сайты, и российские тоже, — через выбранный ниже DoH."
            }
        )
    }

    Section(if (HostsList.byId(hosts) != null) "DNS для остальных сайтов" else "DNS-сервис") {
        Options(DnsProviders.all.map { it.id to it.title } + (DnsProviders.CUSTOM to "Свой"), provider) {
            provider = it; s.dnsProvider = it
            if (it != DnsProviders.CUSTOM) a.changed()
        }
        val p = DnsProviders.byId(provider)
        if (p != null) Hint(p.note + " · " + p.url.substringAfter("//").substringBefore('/'))
        if (provider == DnsProviders.CUSTOM) {
            Field(customUrl, "https://…/dns-query") { customUrl = it.trim(); s.dnsCustomUrl = customUrl }
            Chip("Применить адрес") { a.changed() }
        }
        Hint("Запросы идут по DoH (зашифрованно). Если DoH не отвечает — обычный DNS сервиса, в крайнем случае DNS сети, чтобы интернет не пропал.")
    }

    Section("Проверка") {
        BigButton(if (busy) "Идёт проверка…" else "Проверить ИИ-сервисы", secondary = true, enabled = !busy) {
            busy = true
            val url = s.dnsUrl()
            val id = hosts
            Thread {
                try {
                    val table = HostsList.load(ctx, id)
                    DnsCheck.run(url, table)
                    AppLog.i("── Все hosts-списки (HTTPS) ──")
                    DnsCheck.checkLists(ctx)
                } finally { busy = false }
            }.start()
        }
        Hint("Пишет в «Лог», какие адреса получают ChatGPT, Gemini и Claude и отвечают ли серверы (✅ / ❌).")
        Hint("Если в настройках телефона задан «Частный DNS» с именем сервера — он перекрывает этот модуль. Поставь там «Выкл» или «Автоматически».")
    }
}

// ---------------- Остальные страницы ----------------

@Composable
private fun DpiPage(st: HubService.State, on: Boolean, s: Settings, a: Actions, back: () -> Unit, onToggle: (Boolean) -> Unit) {
    var preset by remember { mutableStateOf(s.dpiPreset) }
    var custom by remember { mutableStateOf(s.dpiCustom) }
    var hosts by remember { mutableStateOf(s.dpiHosts) }
    var traffic by remember { mutableLongStateOf(0L) }
    LaunchedEffect(st.dpi) {
        while (st.dpi) { traffic = HubService.dpiBytes(); delay(1000) }
    }

    PageHeader("Обход DPI", "YouTube, Discord и другие замедленные сайты (ByeDPI)", back)

    Section("Модуль") {
        ToggleRow(
            "Включить",
            if (st.dpi) "Работает · через ByeDPI прошло ${traffic / 1_048_576} МБ" else "Весь трафик телефона пойдёт через RT Hub, обход — только для сайтов из списка",
            on, onToggle
        )
        Hint("Остальные сайты идут как обычно, без приёмов обхода: на Tele2 лишние приёмы «замораживают» соединения. Telegram и DNS-модуль продолжают работать.")
        var yg by remember { mutableStateOf(s.ytGoogleDns) }
        ToggleRow("YouTube через DNS Google", "Адреса YouTube спрашиваем у dns.google — ближайшие серверы Google, без подмены", yg) {
            yg = it; s.ytGoogleDns = it; a.changed()
        }
    }

    Section("UDP для сайтов из списка") {
        var mode by remember { mutableStateOf(s.dpiUdpMode) }
        Options(listOf(
            com.rtwp.hub.dns.DnsTun.UDP_PASS to "Пропускать",
            com.rtwp.hub.dns.DnsTun.UDP_QUIC to "Закрыть QUIC",
            com.rtwp.hub.dns.DnsTun.UDP_ALL to "Закрыть весь UDP",
        ), mode) { mode = it; s.dpiUdpMode = it; a.changed() }
        Hint("Как правило в прокси-клиентах: для сайтов из списка закрываем QUIC (или весь UDP), и приложение сразу идёт по TCP, где работает обход. Если QUIC к серверу не отвечает 2 с, он закрывается сам на 10 минут — для любых сайтов.")
        var decoy by remember { mutableStateOf(s.quicDecoy) }
        ToggleRow("Подставной первый пакет QUIC", "Перед каждым новым QUIC-соединением шлём такой же пакет с именем www.google.com — ТСПУ пропускает поток. Против блокировки QUIC по имени сайта (Tele2)", decoy) {
            decoy = it; s.quicDecoy = it; a.changed()
        }
        var allow by remember { mutableStateOf(s.dpiQuicAllow) }
        Text("QUIC разрешён (исключения)", color = C.muted, fontSize = 12.sp)
        OutlinedTextField(
            value = allow, onValueChange = { allow = it }, minLines = 3, maxLines = 8,
            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = C.text),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = C.accentBright, unfocusedBorderColor = C.border, cursorColor = C.accentBright),
            modifier = Modifier.fillMaxWidth()
        )
        Hint("YouTube на Tele2 работает только по QUIC: по TCP кэш-серверы видео недоступны.")
        FlowRow2 {
            Chip("Сохранить", accent = true) { s.dpiQuicAllow = allow; a.changed(); a.toast("Исключения сохранены") }
            Chip("По умолчанию") { allow = Settings.DEFAULT_QUIC_ALLOW; s.dpiQuicAllow = allow; a.changed() }
        }
    }

    Section("Подбор стратегии") {
        val ts by DpiTester.state.collectAsState()
        val ctx = LocalContext.current
        LaunchedEffect(Unit) { DpiTester.loadSaved(ctx) }
        var siteSet by remember { mutableStateOf("app") }
        Hint("Как «Тест прокси» в ByeByeDPI: по очереди пробуем ${DpiTester.strategies(ctx).size} стратегий на тестовых сайтах и считаем, сколько открылось. Потом применяешь лучшую. Занимает несколько минут, обход на это время выключается.")
        Text("Что проверяем", color = C.muted, fontSize = 12.sp)
        Options(DpiTester.siteSets.map { it.id to it.title }, siteSet) { if (!ts.running) siteSet = it }
        if (ts.running) {
            Text(ts.message, color = C.text, fontWeight = FontWeight.SemiBold)
            androidx.compose.material3.LinearProgressIndicator(
                progress = { if (ts.count > 0) ts.current.toFloat() / ts.count else 0f },
                color = C.accentBright, trackColor = C.card2, modifier = Modifier.fillMaxWidth()
            )
            BigButton("Остановить проверку", secondary = true) { DpiTester.stop() }
        } else {
            BigButton("Проверить стратегии") { DpiTester.start(ctx, siteSet) }
            if (ts.message.isNotEmpty()) Text(ts.message, color = C.text, fontWeight = FontWeight.SemiBold)
        }
        ts.results.take(8).forEach { r ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card2)
                    .border(1.dp, C.border, RoundedCornerShape(12.dp)).padding(10.dp)
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("№${r.index} · ${r.ok} из ${r.total} сайтов", color = if (r.ok == r.total) C.green else C.text, fontWeight = FontWeight.SemiBold)
                    Text(r.args, color = C.muted, fontFamily = FontFamily.Monospace, fontSize = 10.sp, maxLines = 2)
                }
                Chip("Применить", accent = true) {
                    val wrapped = DpiTester.wrapForHosts(r.args)
                    s.dpiCustom = wrapped; s.dpiPreset = DpiConfig.CUSTOM
                    custom = wrapped; preset = DpiConfig.CUSTOM
                    a.changed(); a.toast("Стратегия №${r.index} применена")
                }
            }
        }
    }

    Section("Стратегия") {
        Options(DpiConfig.presets.map { it.id to it.title } + (DpiConfig.CUSTOM to "Своя"), preset) {
            preset = it; s.dpiPreset = it
            if (it != DpiConfig.CUSTOM) a.changed()
        }
        val p = DpiConfig.byId(preset)
        if (p != null) {
            Hint(p.note)
            Text(p.args, color = C.muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        } else {
            Field(custom, "Параметры ByeDPI (\$HOSTS — файл списка)") { custom = it; s.dpiCustom = it }
            FlowRow2 {
                Chip("Применить", accent = true) { a.changed() }
                Chip("Взять из «Стандарт»") { custom = DpiConfig.byId("standard")!!.args; s.dpiCustom = custom }
            }
        }
    }

    if (preset == "auto") Section("Что выучено") {
        val ctx = LocalContext.current
        var tick by remember { mutableIntStateOf(0) }
        val net = remember(tick) { com.rtwp.hub.dpi.DpiLearn.netKey(ctx) }
        val items = remember(tick) { com.rtwp.hub.dpi.DpiLearn.learned(ctx, net) }
        LaunchedEffect(st.dpi) { while (st.dpi) { delay(5000); tick++ } }
        Hint("Сеть: $net. Здесь сайты, для которых первая стратегия не сработала и нашлась другая. Память своя у каждой сети, живёт 3 дня.")
        if (items.isEmpty()) Text("Пока ничего — значит, первая стратегия подходит всем сайтам", color = C.muted, fontSize = 12.sp)
        items.take(40).forEach { l ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card2)
                    .border(1.dp, C.border, RoundedCornerShape(12.dp)).padding(10.dp)
            ) {
                Text(l.host.ifEmpty { l.ip }, color = C.text, fontWeight = FontWeight.SemiBold)
                Text(if (l.host.isEmpty()) "" else l.ip, color = C.muted, fontSize = 11.sp)
                Text(l.strategy, color = C.muted, fontFamily = FontFamily.Monospace, fontSize = 10.sp, maxLines = 2)
            }
        }
        FlowRow2 {
            Chip("Обновить") { tick++ }
            Chip("Сбросить для этой сети") {
                if (st.dpi) { s.dpiLearnReset = net } else com.rtwp.hub.dpi.DpiLearn.reset(ctx, net)
                a.changed(); tick++; a.toast("Память стратегий сброшена")
            }
        }
    }

    Section("Отладка") {
        var lab by remember { mutableStateOf(s.adbLab) }
        ToggleRow("Отладка через adb", "Разрешить команды лаборатории (подбор, QUIC-опыты, запуск) через adb. Только для разработки — иначе выключено", lab) {
            lab = it; s.adbLab = it
        }
        var trace by remember { mutableStateOf(AppLog.traceDns) }
        ToggleRow("Писать DNS-запросы в logcat", "Какие домены спрашивают приложения (для разбора проблем)", trace) {
            trace = it; AppLog.traceDns = it
        }
        var direct by remember { mutableStateOf(s.dpiDirect) }
        ToggleRow("Туннель без перехвата DNS", "tun целиком в hev-socks5-tunnel, DNS 1.1.1.1. Только для проверки", direct) {
            direct = it; s.dpiDirect = it; a.changed()
        }
    }

    Section("Сайты для обхода") {
        Hint("По одному домену в строке, поддомены входят автоматически.")
        OutlinedTextField(
            value = hosts, onValueChange = { hosts = it }, minLines = 6, maxLines = 14,
            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = C.text),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = C.accentBright, unfocusedBorderColor = C.border, cursorColor = C.accentBright,
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Text("Доменов: ${DpiConfig.parseHosts(hosts).size}", color = C.muted, fontSize = 12.sp)
        FlowRow2 {
            Chip("Сохранить и применить", accent = true) { s.dpiHosts = hosts; a.changed(); a.toast("Список сохранён") }
            Chip("Вернуть стандартный") { hosts = DpiConfig.defaultHosts; s.dpiHosts = hosts; a.changed() }
        }
    }
}

// ---------------- Справка ----------------

@Composable
private fun HelpPage(back: () -> Unit) {
    PageHeader("Справка", "Что делает каждая страница и кнопка", back)
    Section("Что такое RT Hub") { Hint(Help.about) }
    Help.blocks.forEach { b -> HelpBlock(b) }
}

@Composable
private fun HelpBlock(b: Help.Block) {
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(16.dp)).background(C.card)
            .border(1.dp, if (open) C.accentBright.copy(alpha = 0.45f) else C.border, RoundedCornerShape(16.dp))
            .clickable { open = !open }.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(18.dp).background(C.accentBright, RoundedCornerShape(2.dp)))
            Spacer(Modifier.width(10.dp))
            Text(b.title, color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Icon(Icons.Filled.KeyboardArrowRight, null, tint = C.muted,
                modifier = Modifier.size(22.dp).graphicsLayer { rotationZ = if (open) 90f else 0f })
        }
        Hint(b.intro)
        if (open) b.items.forEach { (name, text) ->
            Column {
                Text(name, color = C.accentBright, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(text, color = C.text, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

// ---------------- Телефон и скорость ----------------

private data class AppItem(val pkg: String, val label: String)

@Composable
private fun PhonePage(s: Settings, a: Actions, back: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val snap = remember(tick) { PhoneCheck.snapshot(ctx) }
    LaunchedEffect(Unit) { while (true) { delay(3000); tick++ } }
    fun gb(b: Long) = String.format(Locale.US, "%.1f", b / 1_073_741_824.0)

    PageHeader("Телефон и скорость", "Состояние, очистка памяти, прямой путь", back)

    Section("Состояние") {
        InfoRow("Память", "свободно ${gb(snap.ramFree)} из ${gb(snap.ramTotal)} ГБ", if (snap.ramLow || snap.ramFree * 10 < snap.ramTotal) C.warn else null)
        InfoRow("Хранилище", "свободно ${gb(snap.diskFree)} из ${gb(snap.diskTotal)} ГБ", if (snap.diskFree * 10 < snap.diskTotal) C.warn else null)
        InfoRow("Батарея", "${snap.battery}% · ${String.format(Locale.US, "%.1f", snap.tempC)} °C" + if (snap.charging) " · заряжается" else "",
            if (snap.tempC >= 42f) C.warn else null)
        InfoRow("Нагрев", PhoneCheck.thermalText(snap.thermal), if (snap.thermal >= 3) C.warn else null)
        InfoRow("Сеть", snap.network, null)
        FlowRow2 {
            Chip("Очистить память", accent = true) { if (!PhoneCheck.openRamCleaner(ctx)) a.toast("Не нашёл, где чистить память") }
            Chip("Оптимизировать") { if (!PhoneCheck.openOptimize(ctx)) a.toast("Не нашёл оптимизацию") }
            Chip("Освободить место") { PhoneCheck.openStorage(ctx) }
        }
        Hint("Закрывать чужие приложения с Android 14 может только система, поэтому чистим её же средствами — «Обслуживание устройства». Сторонние «ускорители» лишь перезапускают приложения и тратят батарею.")
    }

    Section("Быстрый доступ") {
        FlowRow2 {
            Chip("Плитка в шторку", accent = true) { if (!QuickAccess.addTile(ctx)) a.toast("Добавь вручную: шторка → ✏️ → RT Hub") }
            Chip("Виджет на экран") { if (!QuickAccess.addWidget(ctx)) a.toast("Добавь вручную: долгое нажатие на экран → Виджеты → RT Hub") }
            Chip("Виджет-дуги") { if (!QuickAccess.addWidget(ctx, circles = true)) a.toast("Добавь вручную: долгое нажатие на экран → Виджеты → RT Hub") }
        }
        Hint("Плитка включает и выключает RT Hub из шторки. Виджет показывает температуру, DPI / TG / DNS и меняет цвет кнопкой ◐.")
    }

    Section("Батарея") {
        var awake by remember { mutableStateOf(s.keepAwake) }
        ToggleRow("Не давать телефону засыпать", "Обычно выключено: так RT Hub почти не тратит батарею. Включай, только если в фоне отваливается Telegram — расход заметно вырастет", awake) {
            awake = it; s.keepAwake = it; a.changed()
        }
    }

    Section("Что мешает RT Hub") {
        var any = false
        if (snap.batteryOptimized) {
            any = true
            IssueRow("Оптимизация батареи", "Android может выгрузить RT Hub в фоне — пропадут обход и Telegram") { PhoneCheck.openBatteryOptimization(ctx) }
        }
        if (snap.powerSave) {
            any = true
            IssueRow("Экономия энергии", "Режет работу в фоне и скорость сети") { PhoneCheck.openPowerSave(ctx) }
        }
        if (snap.dataSaver) {
            any = true
            IssueRow("Экономия трафика", "Фоновый трафик ограничен — VPN может тормозить") { PhoneCheck.openDataSaver(ctx) }
        }
        if (!snap.privateDns.isNullOrEmpty()) {
            any = true
            IssueRow("Частный DNS: ${snap.privateDns}", "Перекрывает DNS RT Hub — поставь «Выкл» или «Автоматически»") { PhoneCheck.openPrivateDns(ctx) }
        }
        if (!any) Text("✅ Всё в порядке", color = C.green, fontWeight = FontWeight.SemiBold)
    }

    Section("Задержка до сервисов") {
        var pings by remember { mutableStateOf<List<PhoneCheck.Ping>>(emptyList()) }
        var busy by remember { mutableStateOf(false) }
        BigButton(if (busy) "Меряю…" else "Проверить задержку", secondary = true, enabled = !busy) {
            busy = true
            Thread { try { pings = PhoneCheck.pings() } finally { busy = false } }.start()
        }
        pings.forEach { p ->
            val tg = p.name == "Telegram" && p.ms == null
            InfoRow(p.name, p.ms?.let { "$it мс" } ?: if (tg) "закрыт — RT Hub ходит в обход" else "нет ответа",
                when { tg -> C.warn; p.ms == null -> C.red; p.ms > 150 -> C.warn; else -> null })
        }
        Hint("Время соединения с сервером напрямую, без обхода, — показывает качество сети. До 60 мс — отлично, больше 150 — сеть медленная или перегружена.")
    }

    Section("Прямой путь") {
        var mode by remember { mutableStateOf(s.directMode) }
        var chosen by remember { mutableStateOf(s.directApps) }
        var lan by remember { mutableStateOf(s.directLan) }
        Hint("Как ускорение соединений в роутере (flow offloading): то, чему обход не нужен, вообще не заходит в VPN и идёт напрямую — меньше задержка и расход батареи. Минус: такие приложения остаются без обхода и без DNS RT Hub.")
        Options(listOf("all" to "Все через RT Hub", "only" to "Только выбранные", "except" to "Все, кроме выбранных"), mode) {
            mode = it; s.directMode = it; a.changed()
        }
        Hint(when (mode) {
            "only" -> "Через RT Hub идут только отмеченные приложения (YouTube, Discord, браузер, ИИ…), остальные — напрямую. Пока ничего не отмечено — работают все."
            "except" -> "Отмеченные приложения (банки, игры, российские сервисы) идут напрямую, остальные — через RT Hub."
            else -> "Весь трафик телефона идёт через RT Hub. Обход всё равно применяется только к сайтам из списка."
        })
        ToggleRow("Домашняя и локальная сеть напрямую",
            if (android.os.Build.VERSION.SDK_INT >= 33) "Роутер, принтер, ТВ, 192.168.x, 10.x — мимо VPN" else "Нужен Android 13+", lan) {
            lan = it; s.directLan = it; a.changed()
        }
        if (mode != "all") {
            val apps by androidx.compose.runtime.produceState(emptyList<AppItem>()) {
                value = withContext(Dispatchers.IO) {
                    val pm = ctx.packageManager
                    pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                        .map { AppItem(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                        .distinctBy { it.pkg }.filter { it.pkg != ctx.packageName }.sortedBy { it.label.lowercase() }
                }
            }
            var query by remember { mutableStateOf("") }
            Text("Выбрано: ${chosen.size}", color = C.muted, fontSize = 12.sp)
            Field(query, "Поиск приложения") { query = it }
            val shown = apps.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
                .sortedByDescending { it.pkg in chosen }
            if (apps.isEmpty()) Hint("Загружаю список приложений…")
            shown.take(60).forEach { app ->
                val on = app.pkg in chosen
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(if (on) C.accent.copy(alpha = 0.30f) else C.card2)
                        .clickable { chosen = if (on) chosen - app.pkg else chosen + app.pkg; s.directApps = chosen }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(app.label, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(app.pkg, color = C.muted, fontSize = 11.sp)
                    }
                    if (on) Icon(Icons.Filled.Check, null, tint = C.accentBright, modifier = Modifier.size(20.dp))
                }
            }
            if (shown.size > 60) Hint("Показаны первые 60 — уточни поиск.")
            BigButton("Применить") { a.changed(); a.toast("Прямой путь применён") }
        }
    }
}

@Composable
private fun InfoRow(title: String, value: String, color: Color?) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = C.muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, color = color ?: C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun IssueRow(title: String, text: String, fix: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text("⚠️ $title", color = C.warn, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(text, color = C.muted, fontSize = 12.sp)
        }
        Chip("Исправить", accent = true, onClick = fix)
    }
}

@Composable
private fun LogPage(a: Actions, back: () -> Unit) {
    val logs by AppLog.lines.collectAsState()
    var errorsOnly by remember { mutableStateOf(false) }
    PageHeader("Лог", "Последние события модулей", back)
    Section("Фильтр") {
        Options(listOf("all" to "Всё", "err" to "Только ошибки"), if (errorsOnly) "err" else "all") { errorsOnly = it == "err" }
        FlowRow2 {
            Chip("Копировать") { a.copy(logs.joinToString("\n") { it.format() }, "Лог") }
            Chip("Очистить") { AppLog.clear() }
        }
    }
    val shown = logs.filter { !errorsOnly || it.level >= Level.WARN }.takeLast(200)
    Column(
        Modifier.fillMaxWidth().heightIn(min = 120.dp).clip(RoundedCornerShape(14.dp)).background(C.card)
            .border(1.dp, C.border, RoundedCornerShape(14.dp)).padding(12.dp)
    ) {
        if (shown.isEmpty()) Text("Пусто", color = C.muted, fontSize = 12.sp)
        shown.asReversed().forEach { l ->
            Text(
                l.format(), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                color = when (l.level) { Level.ERROR -> C.red; Level.WARN -> C.warn; else -> C.muted }
            )
        }
    }
}

@Composable
private fun AboutPage(a: Actions, back: () -> Unit) {
    var status by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    var update by remember { mutableStateOf<Release?>(null) }
    LaunchedEffect(tick) {
        if (tick == 0) return@LaunchedEffect
        status = "Проверяю…"
        val r = withContext(Dispatchers.IO) { runCatching { Updater.check() } }
        update = r.getOrNull()
        status = when { r.isFailure -> "Не удалось проверить"; update == null -> "Последняя версия"; else -> "Есть версия ${update?.version}" }
    }
    PageHeader("О проекте", "RT Hub v${BuildConfig.VERSION_NAME} · GPLv3", back)
    Section("О приложении") {
        Hint(Help.about)
        Hint("Автор — Re-Ncon. Исходный код открыт (GPLv3), всё работает на телефоне, без root и без своего сервера.")
    }
    Section("Ссылки") {
        FlowRow2 {
            Chip("GitHub") { a.open(Updater.REPO_URL) }
            Chip("Поддержать", accent = true) { a.open(Updater.DONATE_URL) }
        }
    }
    Section("Обновления") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(status.ifEmpty { "—" }, color = C.muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Chip("Проверить") { tick++ }
        }
        update?.let { u -> BigButton("Скачать ${u.version}") { a.open(u.apkUrl ?: u.pageUrl) } }
    }
    Section("Спасибо") {
        Hint("ByeDPI — hufrea (GPLv3) · hev-socks5-tunnel — heiher (MIT) · ByeByeDPI — стратегии и тестовые сайты · " +
            "GeoHideDNS и dns.malw.link — hosts-списки · Zapret Manager — идея и оформление · Flowseal/tg-ws-proxy — идея Telegram через WebSocket. " +
            "Telegram — движок RTWP.")
    }
}

// ---------------- Компоненты ----------------

@Composable
private fun PageHeader(title: String, subtitle: String, back: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(12.dp))
                .clickable(onClick = back), contentAlignment = Alignment.Center
        ) { Icon(Icons.Filled.ArrowBack, "Назад", tint = C.text) }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = C.muted, fontSize = 13.sp)
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** Карточка раздела с оранжевой чертой у заголовка. */
@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(16.dp)).background(C.card)
            .border(1.dp, C.border, RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(18.dp).background(C.accentBright, RoundedCornerShape(2.dp)))
            Spacer(Modifier.width(10.dp))
            Text(title, color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        content()
    }
}

@Composable
private fun Group(title: String) {
    Text(
        title.uppercase(), color = C.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 8.dp)
    )
}

/** Строка меню как в боковой панели Zapret Manager: иконка, название, точка статуса. */
@Composable
private fun NavRow(icon: ImageVector, title: String, subtitle: String, active: Boolean, checked: Boolean?, onCheck: (Boolean) -> Unit = {}, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(14.dp)).background(C.card)
            .border(1.dp, if (active) C.accentBright.copy(alpha = 0.45f) else C.border, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(if (active) C.accent else C.card2),
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, tint = if (active) C.onAccent else C.muted, modifier = Modifier.size(20.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                if (active) { Spacer(Modifier.width(8.dp)); Dot(C.green, 8.dp) }
            }
            Text(subtitle, color = C.muted, fontSize = 12.sp, maxLines = 2)
        }
        if (checked != null) HubSwitch(checked, onCheck)
        else Icon(Icons.Filled.KeyboardArrowRight, null, tint = C.muted)
    }
}

@Composable
private fun Dot(color: Color, size: androidx.compose.ui.unit.Dp) = Box(Modifier.size(size).background(color, CircleShape))

@Composable
private fun HubSwitch(checked: Boolean, onChange: (Boolean) -> Unit) = Switch(
    checked = checked, onCheckedChange = onChange,
    colors = SwitchDefaults.colors(
        checkedThumbColor = Color.White, checkedTrackColor = C.accent, checkedBorderColor = C.accent,
        uncheckedThumbColor = C.muted, uncheckedTrackColor = C.card2, uncheckedBorderColor = C.border,
    )
)

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        HubSwitch(checked, onChange)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = C.text, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = C.muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Hint(text: String) = Text(text, color = C.muted, fontSize = 12.sp, lineHeight = 16.sp)

@Composable
private fun BigButton(text: String, danger: Boolean = false, secondary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val bg = when { !enabled -> C.card2; danger -> C.red; secondary -> C.card2; else -> C.accent }
    val fg = when { !enabled -> C.muted; danger -> Color.White; secondary -> C.text; else -> C.onAccent }
    Box(
        Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(12.dp)).background(bg)
            .then(if (secondary) Modifier.border(1.dp, C.border, RoundedCornerShape(12.dp)) else Modifier)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(text, color = fg, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
}

@Composable
private fun Chip(text: String, accent: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp)).background(if (accent) C.accent else C.card2)
            .border(1.dp, if (accent) C.accent else C.border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp)
    ) { Text(text, color = if (accent) C.onAccent else C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
}

/** Выбор одного варианта: «таблетки», выбранная — с оранжевой рамкой и галочкой. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Options(items: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { (id, title) ->
            val sel = id == selected
            Box {
                Box(
                    Modifier.padding(top = 4.dp, end = 4.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (sel) C.accent.copy(alpha = 0.30f) else C.card2)
                        .border(BorderStroke(if (sel) 2.dp else 1.dp, if (sel) C.accentBright else C.border), RoundedCornerShape(10.dp))
                        .clickable { onSelect(id) }.padding(horizontal = 14.dp, vertical = 9.dp)
                ) { Text(title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
                if (sel) Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-2).dp).size(18.dp).background(C.accent, CircleShape),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Filled.Check, null, tint = C.onAccent, modifier = Modifier.size(12.dp)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRow2(content: @Composable () -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

@Composable
private fun Field(value: String, label: String, number: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = C.accent, unfocusedBorderColor = C.border, focusedLabelColor = C.accentBright,
            unfocusedLabelColor = C.muted, cursorColor = C.accentBright, focusedTextColor = C.text, unfocusedTextColor = C.text,
        ),
        modifier = Modifier.fillMaxWidth()
    )
}
