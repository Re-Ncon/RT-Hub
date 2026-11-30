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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rtwp.hub.dns.DnsCheck
import com.rtwp.hub.dns.DnsProviders
import com.rtwp.hub.engine.AppLog
import com.rtwp.hub.engine.Diagnostics
import com.rtwp.hub.engine.Level
import com.rtwp.hub.engine.ProxyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent { HubTheme { Screen() } }
    }
}

private val Brand = Color(0xFF0A4280)
private val BrandLight = Color(0xFF7FB2F0)
private val Green = Color(0xFF34C759)

@Composable
fun HubTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(primary = BrandLight, primaryContainer = Color(0xFF123A66))
    else lightColorScheme(primary = Brand, primaryContainer = Color(0xFFD6E6FA))
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun Screen() {
    val ctx = LocalContext.current
    val settings = remember { Settings(ctx) }
    val st by HubService.state.collectAsState()
    val logs by AppLog.lines.collectAsState()

    var tgOn by remember { mutableStateOf(settings.tgEnabled) }
    var dnsOn by remember { mutableStateOf(settings.dnsEnabled) }
    var provider by remember { mutableStateOf(settings.dnsProvider) }
    var customUrl by remember { mutableStateOf(settings.dnsCustomUrl) }
    var port by remember { mutableStateOf(settings.port.toString()) }
    var useCf by remember { mutableStateOf(settings.useCloudflare) }
    var useDoh by remember { mutableStateOf(settings.useDoh) }
    var cfDomain by remember { mutableStateOf(settings.customCfDomain) }
    var secret by remember { mutableStateOf(settings.secret) }
    var errorsOnly by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var activeConns by remember { mutableIntStateOf(0) }
    var dnsCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(st.running) {
        while (st.running) {
            activeConns = ProxyEngine.activeConnections()
            dnsCount = HubService.dnsAnswered()
            delay(1000)
        }
    }

    var update by remember { mutableStateOf<Release?>(null) }
    var updateStatus by remember { mutableStateOf("") }
    var checkTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(checkTick) {
        updateStatus = "Проверяю…"
        val res = withContext(Dispatchers.IO) { runCatching { Updater.check() } }
        update = res.getOrNull()
        updateStatus = when {
            res.isFailure -> "Не удалось проверить обновления"
            update == null -> "Последняя версия"
            else -> ""
        }
    }

    // Разрешение на VPN нужно только модулям с tun (DNS)
    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) HubService.apply(ctx)
        else Toast.makeText(ctx, "Без разрешения на VPN модуль DNS не работает", Toast.LENGTH_LONG).show()
    }

    fun startOrApply() {
        if (settings.dnsEnabled) {
            val i = VpnService.prepare(ctx)
            if (i != null) { vpnLauncher.launch(i); return }
        }
        HubService.apply(ctx)
    }

    /** Настройка поменялась: если сервис работает — применяем сразу. */
    fun changed() { if (st.running) startOrApply() }

    fun open(url: String) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {
            Toast.makeText(ctx, "Нет браузера", Toast.LENGTH_SHORT).show()
        }
    }

    fun applyInTelegram() {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(settings.tgLink())))
        } catch (e: ActivityNotFoundException) {
            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(settings.httpsLink()))) } catch (_: Exception) {
                Toast.makeText(ctx, "Telegram не найден", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun copy(text: String, what: String) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(what, text))
        Toast.makeText(ctx, "$what скопирован", Toast.LENGTH_SHORT).show()
    }

    fun background(task: () -> Unit) {
        if (busy) return
        busy = true
        Thread { try { task() } finally { busy = false } }.start()
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // --- Заголовок ---
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
                    Image(painterResource(R.mipmap.ic_launcher_fg), null, Modifier.requiredSize(64.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("RT Hub", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                    Text(
                        "Telegram, DNS и обход блокировок в одном месте",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            update?.let { u ->
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Доступна версия ${u.version}", fontWeight = FontWeight.SemiBold)
                        if (u.notes.isNotBlank()) Text(u.notes.take(400), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { open(u.apkUrl ?: u.pageUrl) }) { Text("Скачать APK") }
                    }
                }
            }

            // --- Статус ---
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(12.dp).background(if (st.running) Green else Color(0xFF8E8E93), CircleShape))
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(if (st.running) "Работает" else "Остановлено", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                            Text(
                                if (st.running) listOfNotNull(
                                    "Telegram".takeIf { st.telegram },
                                    "DNS: ${st.dnsName}".takeIf { st.dns },
                                ).joinToString(" · ")
                                else "Включи нужные модули и нажми «Запустить»",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (st.running) HubService.stop(ctx)
                            else if (!tgOn && !dnsOn) Toast.makeText(ctx, "Включи хотя бы один модуль", Toast.LENGTH_SHORT).show()
                            else startOrApply()
                        },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        colors = if (st.running) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        else ButtonDefaults.buttonColors()
                    ) { Text(if (st.running) "Остановить" else "Запустить", fontSize = 17.sp) }
                }
            }

            // --- Модуль Telegram ---
            ModuleCard(
                title = "Telegram",
                subtitle = "Прокси через WebSocket и Cloudflare (движок RTWP)",
                checked = tgOn,
                active = st.telegram,
                status = if (st.telegram) "127.0.0.1:${settings.port} · соединений: $activeConns" else null,
                onToggle = { tgOn = it; settings.tgEnabled = it; changed() },
            ) {
                OutlinedButton(
                    onClick = { applyInTelegram() }, enabled = st.telegram,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Применить в Telegram") }
                Text(
                    "Один раз добавь прокси в Telegram этой кнопкой — дальше он подключается сам, пока RT Hub работает.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SwitchRow("Защищённый DNS (DoH)", "Адреса серверов через 1.1.1.1 / 8.8.8.8 по HTTPS", useDoh) {
                    useDoh = it; settings.useDoh = it
                }
                SwitchRow("Обход через Cloudflare", "Если прямое подключение к Telegram заблокировано", useCf) {
                    useCf = it; settings.useCloudflare = it; changed()
                }
                if (useCf) OutlinedTextField(
                    value = cfDomain,
                    onValueChange = { cfDomain = it.trim(); settings.customCfDomain = cfDomain },
                    label = { Text("Свой CF-воркер: имя.workers.dev или домен") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { v ->
                        port = v.filter(Char::isDigit).take(5)
                        port.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { settings.port = it }
                    },
                    label = { Text("Порт (1024–65535)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Секрет", style = MaterialTheme.typography.labelMedium)
                Text(secret, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { settings.regenerateSecret(); secret = settings.secret; changed() }) { Text("Новый секрет") }
                    OutlinedButton(onClick = { copy(settings.httpsLink(), "Ссылка") }) { Text("Ссылка") }
                }
                if (st.running) TextButton(onClick = { startOrApply() }) { Text("Применить порт и CF-домен") }
                OutlinedButton(
                    onClick = { background { Diagnostics.run(settings.customCfDomain) } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Идёт проверка…" else "Диагностика сети") }
            }

            // --- Модуль DNS ---
            ModuleCard(
                title = "DNS для ИИ",
                subtitle = "ChatGPT, Gemini, Claude и др. через DNS-сервис (работает как VPN)",
                checked = dnsOn,
                active = st.dns,
                status = if (st.dns) "${st.dnsName} · ответов: $dnsCount" else null,
                onToggle = { dnsOn = it; settings.dnsEnabled = it; changed() },
            ) {
                DnsProviders.all.forEach { p ->
                    RadioRow(p.title, p.note, provider == p.id) {
                        provider = p.id; settings.dnsProvider = p.id; changed()
                    }
                }
                RadioRow("Свой DoH-адрес", "https://сервер/dns-query", provider == DnsProviders.CUSTOM) {
                    provider = DnsProviders.CUSTOM; settings.dnsProvider = DnsProviders.CUSTOM
                }
                if (provider == DnsProviders.CUSTOM) {
                    OutlinedTextField(
                        value = customUrl,
                        onValueChange = { customUrl = it.trim(); settings.dnsCustomUrl = customUrl },
                        label = { Text("https://…/dns-query") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (st.running) TextButton(onClick = { changed() }) { Text("Применить адрес") }
                }
                OutlinedButton(
                    onClick = { val url = settings.dnsUrl(); background { DnsCheck.run(url) } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Идёт проверка…" else "Проверить выбранный DNS") }
                Text(
                    "Если в настройках телефона задан «Частный DNS» с именем сервера — он перекрывает этот модуль. " +
                        "Поставь там «Автоматически» или «Выкл».",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // --- Модуль обхода DPI ---
            ModuleCard(
                title = "Обход DPI",
                subtitle = "YouTube, Discord (движок ByeDPI) — скоро",
                checked = false,
                active = false,
                status = null,
                enabled = false,
                onToggle = {},
            ) {}

            // --- Лог ---
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Лог", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        FilterChip(selected = errorsOnly, onClick = { errorsOnly = !errorsOnly }, label = { Text("Только ошибки") })
                    }
                    val shown = logs.filter { !errorsOnly || it.level >= Level.WARN }.takeLast(150)
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = 80.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small)
                            .padding(8.dp)
                    ) {
                        if (shown.isEmpty()) Text("Пусто", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        shown.asReversed().forEach { l ->
                            Text(
                                l.format(), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                                color = when (l.level) {
                                    Level.ERROR -> MaterialTheme.colorScheme.error
                                    Level.WARN -> Color(0xFFE0A000)
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { copy(logs.joinToString("\n") { it.format() }, "Лог") }) { Text("Копировать") }
                        OutlinedButton(onClick = { AppLog.clear() }) { Text("Очистить") }
                    }
                }
            }

            // --- О проекте ---
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("О проекте", fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { open(Updater.REPO_URL) }) { Text("GitHub") }
                        Button(onClick = { open(Updater.DONATE_URL) }) { Text("Поддержать") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            updateStatus, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { checkTick++ }) { Text("Проверить обновления") }
                    }
                }
            }
        }
    }
}

/** Карточка модуля: переключатель, статус и раскрывающиеся настройки. */
@Composable
private fun ModuleCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    active: Boolean,
    status: String?,
    onToggle: (Boolean) -> Unit,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).background(
                        when { active -> Green; checked -> Color(0xFFE0A000); else -> Color(0xFF8E8E93) }, CircleShape
                    )
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).padding(end = 8.dp).clickable(enabled = enabled) { expanded = !expanded }) {
                    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (status != null) Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled)
            }
            if (enabled) {
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Скрыть настройки" else "Настройки") }
                if (expanded) {
                    HorizontalDivider()
                    content()
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun RadioRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
