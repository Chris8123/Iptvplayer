# IPTV Player

IPTV-Client für Android-Handy und Amazon Fire TV, bedienbar mit der Fernbedienung.
Rust-Kern (Playlist, Xtream-API, EPG, VOD, Update, Home Assistant) über UniFFI, Oberfläche in
Kotlin/Jetpack Compose, Wiedergabe mit Media3/ExoPlayer. Neueste Version: siehe [Releases](../../releases/latest).

> **Hinweis:** Die App ist ein reiner Player. Sie enthält und vermittelt **keine** Sender, Filme oder
> Playlists. Nutze sie nur mit Playlists und Diensten, für die du die nötigen Rechte hast.

## Funktionen

- **Einrichtung** per M3U-Link oder Xtream-Zugang; Zugangsdaten verschlüsselt (Android Keystore)
- **Live-TV**: Gruppen ein-/ausblenden, Senderlogos, Favoriten, „Zuletzt gesehen“ (letzte 10 Sender), Kanalnummern, letzter Sender
- **Player**: Audiospur, Untertitel, **Lip-Sync** pro Sender oder für alle Sender, Bildformat, Sleep-Timer,
  Puffer-Profile, automatisches Wiederverbinden, adaptive Bitrate (HLS)
- **EPG / TV-Guide**: Jetzt/Danach, Raster, Catch-up (Archiv) bei unterstützten Anbietern
- **Filme & Serien** mit Fortsetzen und nächster Folge
- **Home Assistant** über MQTT: Steuerung, Status-Sensor, Sendungs-Erinnerungen
  ([Anleitung](docs/HOME-ASSISTANT-ANLEITUNG.md))
- **Selbst-Update** über GitHub Releases (siehe unten)

### Tasten im Player (Fire TV)

| Taste | Funktion |
|---|---|
| ▲ / ▼, CH+ / CH− | Sender wechseln |
| ◀ | Senderliste (dort ◀ ▶ = Gruppe) |
| ▶ | letzter Sender |
| OK | Info-Leiste, zweites OK = Senderliste |
| ☰ Menü | Ton, Untertitel, Lip-Sync, Favorit, Bildformat, TV-Guide, Sleep-Timer, Einstellungen |
| 0–9 | Kanalnummer |
| Zurück | Overlay schließen bzw. Player verlassen |

## Aufbau

```
rust/iptv-core/            Rust-Kern (UniFFI): m3u, xtream, epg, vod, store (SQLite), player, update, ha, antenna
  tests/                   Integrations- und Angriffstests (lokale Testserver)
  fuzz/                    cargo-fuzz-Ziele
rust/uniffi-bindgen/       Generator für die Kotlin-Bindings
rust/kotlin-bindings-test/ JVM-Test Kotlin ↔ Rust
android/                   Android-App (Kotlin, Compose, minSdk 25 = Fire OS 6+, nur ARM)
docs/                      Sicherheitsbericht (PENTEST.md), Home-Assistant-Anleitung
.github/workflows/         CI (Tests) und Release (signierte APK)
```

## Bauen und testen

Voraussetzungen: Android SDK 36 mit NDK 28.2.13676358, Rust (rustup) mit
`rustup target add aarch64-linux-android armv7-linux-androideabi` und `cargo install cargo-ndk`.

```sh
cd android && ./gradlew assembleRelease   # baut zuerst Rust-Kern + Bindings
cd rust && cargo test && cargo clippy --all-targets -- -D warnings
```

Lokal signiert der Release-Build mit `~/.android/debug.keystore` (derselbe Schlüssel wie die Releases),
in GitHub Actions mit dem Keystore aus den Secrets.

## App-Update

Die App sucht beim Start (höchstens alle 6 Stunden) und unter **Einstellungen → App → App-Update**
nach einem neueren Release in diesem Repository. Ist eines da, zeigt sie die Versionshinweise,
lädt die APK, prüft sie und öffnet den Android-Installer. Du bestätigst die Installation einmal,
die App wird ohne Datenverlust aktualisiert.

Geprüft wird vor der Installation:
1. nur HTTPS, nur dieses Repository (`Chris8123/Iptvplayer`), Weiterleitungen nur zu GitHub-Servern,
2. Größe und **SHA-256** der APK gegen die Datei `<apk>.sha256` im selben Release,
3. Paketname, höhere Versionsnummer und **Signatur-Zertifikat** gegen die installierte App.

Einmalig nötig: Erlaubnis „Unbekannte Apps installieren“ für den IPTV Player.
Die App öffnet die Einstellung selbst; auf dem Fire TV: *Einstellungen → Mein Fire TV →
Entwickleroptionen → Apps unbekannter Herkunft → IPTV Player*.

### Neues Release veröffentlichen

1. In `android/app/build.gradle.kts` `versionCode` erhöhen und `versionName` setzen (z. B. `0.9.1`), per PR nach `main`.
2. Auf GitHub *Releases → Draft a new release*, neuen Tag `v0.9.1` (Ziel `main`) anlegen, *Publish release*.
   (Alternativ den Tag per git pushen.)
3. Der Workflow **Release** baut und signiert die APK, prüft den Signatur-Fingerabdruck und hängt
   `iptv-player-0.9.1.apk` + `.sha256` an das Release. Danach melden sich die installierten Apps.

Einmalig dafür vier **Repository-Secrets** anlegen (*Settings → Secrets and variables → Actions →
New repository secret*): `SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`,
`SIGNING_KEY_PASSWORD`. Der Keystore selbst gehört **nie** ins Repository (`.gitignore` sperrt
`*.keystore`, `*.jks`, `*.p12`).

## Datenschutz

- Keine Werbung, kein Tracking, keine Analyse- oder Absturzdienste, kein Konto.
- Playlist-URL (mit Zugangsdaten) und MQTT-Passwort liegen nur auf dem Gerät, verschlüsselt mit dem Android Keystore;
  Backups der App-Daten sind abgeschaltet.
- Netzwerkverbindungen gehen nur an: deinen Playlist-/Xtream-Anbieter, die von ihm gelieferten Logo- und Stream-Adressen,
  die gewählte EPG-Quelle, optional deinen MQTT-Broker im Heimnetz und für Updates an GitHub (`api.github.com`,
  Download über GitHub-Server). GitHub sieht dabei wie bei jedem Webzugriff die IP-Adresse.

## Haftungsausschluss

Die Software wird ohne Gewährleistung bereitgestellt (siehe `LICENSE`). Für Inhalte der Playlists, Streams und
Programmführer sind allein deren Anbieter verantwortlich. Öffentliche EPG-Quellen wie epgshare01 oder open-epg
werden nur als Adresse vorgeschlagen; ihre Daten stammen von Dritten und sind nur für die private Nutzung gedacht.

## Lizenz

Copyright (c) 2026 Chris8123. **Alle Rechte vorbehalten** – der Code ist einsehbar, aber nicht frei lizenziert
(Details in `LICENSE`). Die enthaltenen Open-Source-Bibliotheken (Rust-Crates, AndroidX/Media3, Kotlin, OkHttp, JNA u. a.)
stehen unter ihren eigenen Lizenzen, überwiegend MIT und Apache-2.0, einzelne MPL-2.0, ISC, BSD-3-Clause, Unicode-3.0.
Die vollständigen Texte liegen in `android/app/src/main/assets/third_party_licenses.txt` und sind in der App unter
*Einstellungen → App → Open-Source-Lizenzen* abrufbar. Neu erzeugen (Rust-Teil): `cd rust && cargo about generate -m iptv-core/Cargo.toml about.hbs`.


