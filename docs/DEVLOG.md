# RT Hub — журнал разработки

Всё, что важно знать, чтобы продолжить работу без истории чата. Последнее обновление: 2026-11-30.

## Что это

RT Hub — Android-приложение-панель (Kotlin, Compose, без root) «как zapret manager»: модули обхода
блокировок в одном приложении. На Android может работать только один VPN, поэтому все модули
живут внутри одного `VpnService`, а не запускают сторонние программы.

Предыдущий проект — RTWP (`../fork-reTGWSPX`, https://github.com/Re-Ncon/RTWP), его журнал
`fork-reTGWSPX/docs/DEVLOG.md` — там проверенные выводы о блокировках у операторов.

- Пакет: `com.rtwp.hub`, версия 0.1.0 (versionCode 1). Лицензия GPLv3 (движок взят из RTWP).
- Репозиторий: планируется `Re-Ncon/RT-Hub` (публичный). **Пока не создан** — создавать и пушить
  только по команде пользователя. `rthub.repo` в `gradle.properties` уже указывает туда (кнопка
  GitHub и проверка обновлений).
- Логотип: синяя улитка-спираль, исходник `docs/logo.png` (из `fork-reTGWSPX/лого 3.png`).
  Иконки собраны скриптом из PNG: адаптивная (белый фон + `ic_launcher_fg`), monochrome,
  значок уведомления `drawable-*/ic_stat_hub.png`.

## Сборка

Как у RTWP: JDK 21 Temurin, AGP 8.7.3, Gradle 8.11.1, Kotlin 2.1.0, compileSdk 35, minSdk 24.
Запускать из PowerShell:

```
$env:JAVA_HOME='C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot'; .\gradlew.bat assembleRelease
```

- Подпись: `rthub-release.jks` (alias `rthub`) + пароли в `local.properties` (`HUB_*`), оба в
  .gitignore. **Не терять** — иначе обновления не встанут поверх.
- В `local.properties` `sdk.dir` должен быть с двойными обратными слэшами (`C\:\\Users\\...`),
  иначе Gradle падает с «Синтаксическая ошибка в имени файла».
- NDK пока не установлен (понадобится для ByeDPI и tun2socks).

## Устройство кода (`app/src/main/java/com/rtwp/hub`)

| Файл | Что делает |
|---|---|
| `HubService.kt` | единственный сервис (VpnService + foreground). `apply()` синхронизирует модули с настройками: запускает/останавливает движок Telegram, поднимает/закрывает tun для DNS |
| `MainActivity.kt` | панель: статус + «Запустить/Остановить», карточки модулей (переключатель, статус, «Настройки»), лог, о проекте |
| `Settings.kt` | SharedPreferences `hub`: модули, порт (по умолчанию **1444**, чтобы не конфликтовать с RTWP на 1443), секрет, DNS-сервис |
| `engine/*` | движок RTWP без изменений (кроме имени пакета) |
| `dns/DnsProviders.kt` | готовые DNS: Comss, XBox, GeoHide, Cloudflare, Google — DoH-адрес + обычные IP |
| `dns/DohClient.kt` | DoH RFC 8484 (POST) на HTTP/1.1 keep-alive, пул 4 соединения; IP DoH-сервера через DoH 1.1.1.1 |
| `dns/DnsTun.kt` | разбор tun: IPv4/UDP:53 → ответ; кэш 60 с; цепочка DoH → обычный DNS сервиса → DNS сети |
| `dns/UdpDns.kt` | обычный DNS по UDP (запасной путь) |
| `dns/DnsCheck.kt` | кнопка «Проверить ИИ-сервисы»: адреса chatgpt.com / gemini / claude.ai + доступен ли сервер (TCP 443) |
| `dns/HostsList.kt` | hosts-списки как в Zapret Manager: GeoHide EU/US (github Internet-Helper/GeoHideDNS), dns.malw.link (github StressOzz/Zapret-Manager). Домены из списка отвечаем сами, проверяем все серверы списка и выдаём только рабочие |

VPN модуля DNS: адрес `10.111.222.1/32`, DNS-сервер `10.111.222.2`, маршрут только на него (/32),
MTU 4000, само приложение исключено из VPN (`addDisallowedApplication`), поэтому его сокеты идут
мимо tun и `protect()` не нужен. Android при этом добавляет `::/0 unreachable` (IPv6 внутри VPN
закрыт) — приложения переходят на IPv4.

Telegram пока работает как в RTWP: прокси `127.0.0.1:1444` + dd-секрет, добавляется в Telegram
кнопкой «Применить в Telegram». Loopback через VPN не идёт, конфликтов нет.

## Проверено (2026-11-30, Samsung, Tele2 4G)

- Оба модуля одновременно: Telegram подключился через CF http (2 активных соединения), DNS через
  DoH Comss отвечает (ping chatgpt.com / claude.ai / ya.ru резолвятся).
- На домашнем Wi-Fi пользователя: провайдер **перехватывает весь UDP:53** (отвечает даже IP,
  который не DNS-сервер) и режет DoH к dns.comss.one / dns.geohide.ru по SNI. Поэтому нужна
  цепочка с DNS сети в конце, иначе пропадает интернет.
- Открывается ли ChatGPT через Comss — **ещё не проверено** в браузере. Comss вернул для chatgpt.com
  `8.6.112.0` (у Google `8.6.112.5` / `8.47.69.5`) — непонятно, подмена это или нет.

## DNS для ИИ: что выяснили (30.11.2026)

- **Comss** с 18.11 для Gemini отдаёт настоящие адреса Google (`gemini-pool.comss.one` → 142.251.x) — Gemini не пускает.
- **XBox DNS** с октября отвечает `0.0.0.0` на всё, кроме Xbox Live.
- **GeoHide** DoH (`geohide.ru/dns-query`) на Tele2 не подключается; обычный DNS 193.233.112.88 отвечает.
- **Dagami** DoH работает, но его прокси 179.254.186.80 не принимает соединения (Tele2 и домашний Wi-Fi).
- Рабочий путь — **hosts-список GeoHide EU** (режим по умолчанию) + Cloudflare DoH для остальных сайтов:
  9 из 19 серверов списка отвечают с Tele2, ChatGPT/Gemini/Claude получают рабочие адреса.
- При смене DNS tun пересоздаётся — иначе кэш Android ещё долго отдаёт старые ответы.
- Проверка доступности с телефона через `toybox nc` ненадёжна (зависает) — проверять кнопкой в приложении.

## Оформление

Под Zapret Manager (у пользователя он на роутере Cudy WR3000S): всегда тёмная тема, акцент #F5A623,
главная — группы «Обход блокировок / Сеть / Сервис» как боковое меню, у модулей точка статуса и
переключатель; страницы модулей — карточки с оранжевой чертой у заголовка, выбор вариантов
«таблетками» с галочкой.

## Решения, согласованные с пользователем

- Telegram: сейчас через прокси-ссылку (вариант А), прозрачный режим через VPN — потом (вариант Б,
  вместе с ByeDPI, когда в проекте появятся NDK и tun2socks).
- DNS-список: GeoHide, Comss, XBox, Cloudflare/Google + свой адрес.
- Репозиторий — позже, по команде.

## Дальше

1. Обход DPI на ByeDPI (C, GPLv3, NDK, как в ByeByeDPI): ByeDPI как локальный SOCKS5 +
   hev-socks5-tunnel (tun2socks) для выбранных приложений (YouTube, Discord, браузеры).
   Нужно установить NDK через sdkmanager.
2. Прозрачный Telegram: в том же tun2socks перехватывать TCP к адресам Telegram и отдавать в движок
   (obfuscated2 без секрета, DC по IP назначения).
3. Проверить DNS-модуль на Билайне (Xiaomi) и ChatGPT в браузере.
4. README от первого лица, первый релиз — по команде.
