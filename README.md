<div align="center">

<img src="docs/logo.png" width="160" alt="RT Hub"/>

# RT Hub

**Telegram, обход замедления YouTube и Discord и доступ к ИИ — в одном приложении для Android, без root**

[![Release](https://img.shields.io/github/v/release/Re-Ncon/RT-Hub?style=for-the-badge&color=F5A623)](https://github.com/Re-Ncon/RT-Hub/releases/latest)
![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-%2B%20C-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)
![License](https://img.shields.io/badge/license-GPLv3-blue?style=for-the-badge)

[**⬇ Скачать APK**](https://github.com/Re-Ncon/RT-Hub/releases/latest) · [**💛 Поддержать**](https://yoomoney.ru/to/4100119699007103)

</div>

---

<p align="center">
  <img src="docs/screenshots/home.jpg" width="200"/>
  <img src="docs/screenshots/telegram.jpg" width="200"/>
  <img src="docs/screenshots/dpi.jpg" width="200"/>
  <img src="docs/screenshots/dns.jpg" width="200"/>
</p>

RT Hub — панель в духе Zapret Manager, только для телефона. Внутри три модуля, каждый включается
отдельно. Работают они одновременно, внутри одного VPN: на Android может быть включён только один
VPN, поэтому я собрал всё в одно приложение, а не заставляю переключаться между тремя.

## Модули

### 📨 Telegram
Движок из моего [RTWP](https://github.com/Re-Ncon/RTWP): локальный MTProto-прокси `127.0.0.1:1444`,
трафик уходит как WebSocket — напрямую к Telegram или через Cloudflare, если прямой путь закрыт.
Один раз нажимаешь «Применить в Telegram» — дальше Telegram подключается сам, пока RT Hub работает.

### 🛠 Обход DPI — YouTube, Discord и другие замедленные сайты
Внутри [ByeDPI](https://github.com/hufrea/byedpi) и [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel), как в ByeByeDPI.
- Обход применяется **только к сайтам из списка** (YouTube, Discord, соцсети… список можно править).
  Остальные сайты идут как обычно — лишние приёмы обхода на некоторых операторах «замораживают» соединения.
- **Подбор стратегии:** 96 стратегий (60 из ByeByeDPI + мои) проверяются на тестовых сайтах и на тех
  серверах, к которым реально ходят приложения на твоём телефоне. Проверяю так, как это видит DPI:
  ClientHello как у Chrome и загрузка ответа целиком. Дальше — кнопка «Применить».
- **DNS выбирает рабочие адреса:** для сайтов из списка RT Hub проверяет адреса через ByeDPI и отдаёт
  приложениям только те, что проходят.

### 🌐 DNS и Hosts — доступ к ИИ
- **Hosts-списки** как в Zapret Manager: GeoHide EU / US и dns.malw.link. ChatGPT, Gemini, Claude и другие
  получают адреса прокси из списка, мёртвые серверы списка отсеиваются. Обновление раз в сутки (выключается).
- **DNS для остальных сайтов** — по DoH (Cloudflare, Google, Comss, GeoHide, Dagami или свой адрес),
  чтобы оператор не подменял ответы.
- **Российские сайты (.ru, .su, .рф)** — через Яндекс DNS, DNS провайдера или тоже по DoH.
- Если DNS-сервис недоступен, запросы уходят обычным путём — интернет не пропадает.

## Как это устроено

```mermaid
flowchart LR
    APP["📱 Приложения"] --> TUN
    TG["Telegram"] -- "127.0.0.1:1444" --> ENG["Движок RTWP"] --> WS["WebSocket /<br/>Cloudflare"]
    subgraph HUB["RT Hub (один VPN)"]
        TUN["tun"] --> DNS{"DNS-запрос?"}
        DNS -- да --> RES["Hosts-список /<br/>DoH / Яндекс"]
        DNS -- нет --> HEV["hev-socks5-tunnel"] --> BD["ByeDPI<br/>(обход по списку)"]
        ENG
    end
    BD --> NET["🌍 Интернет"]
    RES --> NET
```

## Установка

1. Скачай `RT-Hub-vX.Y.Z.apk` со страницы [релизов](https://github.com/Re-Ncon/RT-Hub/releases/latest) и установи.
2. Включи нужные модули и нажми **«Запустить»**. Для DNS и обхода DPI Android попросит разрешение на VPN — нажми «ОК».
3. **Telegram:** в модуле Telegram нажми «Применить в Telegram» и подключи прокси.
4. **YouTube / Discord:** зайди в «Обход DPI» → «Подбор стратегии» → «Проверить стратегии»
   (перед этим открой YouTube или Discord, чтобы RT Hub знал их серверы) и примени лучшую.

## Что проверено

| Оператор | Telegram | YouTube (приложение и браузер) | ИИ через hosts |
|---|---|---|---|
| Tele2 | ✅ | ✅ стратегия `-o1 -f-1 -r-5+se -a1`, QUIC не блокировать | ⚠️ зависит от живости прокси GeoHide / malw |
| МТС, Билайн | ✅ (как в RTWP) | не проверял | ⚠️ |
| МегаФон | ❌ (как в RTWP) | не проверял | ⚠️ |

## Частые вопросы

**Почему ИИ иногда не открывается?** Hosts-списки ведут на прокси-серверы GeoHide и dns.malw.link.
Если они лежат, обойти это через DNS нельзя. RT Hub сам проверяет серверы и не отдаёт мёртвые;
кнопка «Проверить ИИ-сервисы» пишет в лог, какие серверы сейчас живы.

**Что за «Блокировать QUIC»?** По умолчанию выключено. На Tele2 приложение YouTube работает как раз
по QUIC: TCP к его API режется по имени сайта, а QUIC — нет. Включай, только если на твоём операторе
наоборот.

**Можно вместе с другим VPN?** Нет — Android держит только один VPN. Модуль Telegram при этом работает
и без VPN.

**Нужен root?** Нет.

## Сборка

JDK 17+, Android SDK, NDK 27.3.13750724.

```
./gradlew assembleRelease
```

Нативные библиотеки (ByeDPI, hev-socks5-tunnel) собирает задача `buildNative` через ndk-build. Она
копирует исходники во временную папку, потому что make из NDK не понимает кириллицу в пути проекта.
Подробности — в [docs/DEVLOG.md](docs/DEVLOG.md).

## Спасибо

- [ByeDPI](https://github.com/hufrea/byedpi) — hufrea (GPLv3)
- [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) — heiher (MIT)
- [ByeByeDPI](https://github.com/romanvht/ByeByeDPI) — стратегии и тестовые сайты (GPLv3)
- [GeoHideDNS](https://github.com/Internet-Helper/GeoHideDNS) и dns.malw.link — hosts-списки
- [Zapret Manager](https://github.com/StressOzz/Zapret-Manager) — идея и оформление
- [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) — идея Telegram через WebSocket

## Лицензия

[GPLv3](LICENSE). hev-socks5-tunnel внутри — MIT.
