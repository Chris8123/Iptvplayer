<div align="center">

<img src="docs/images/logo.png" alt="Fernvio Logo" width="128">

# Fernvio

**Live-TV, Programmführer, Filme und Serien für Android und Fire TV, bedienbar mit der Fernbedienung.**

[![Release](https://img.shields.io/github/v/release/Chris8123/Iptvplayer?style=flat-square&color=ff6a3d)](../../releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/Chris8123/Iptvplayer/ci.yml?branch=main&style=flat-square&label=CI)](../../actions/workflows/ci.yml)
![Plattform](https://img.shields.io/badge/Android%206%2B%20%C2%B7%20Fire%20TV-3ddc84?style=flat-square)
![Rust](https://img.shields.io/badge/Kern-Rust-dea584?style=flat-square)
![Kotlin](https://img.shields.io/badge/UI-Kotlin%20%2B%20Compose-7f52ff?style=flat-square)
![Lizenz](https://img.shields.io/badge/Lizenz-Alle%20Rechte%20vorbehalten-555?style=flat-square)

[Download](../../releases/latest) · [Funktionen](#funktionen) · [Designs](#designs) · [Screenshots](#screenshots) · [Home Assistant](docs/HOME-ASSISTANT-ANLEITUNG.md) · [Sicherheit](docs/PENTEST.md)

</div>

> **Hinweis:** Die App ist ein reiner Player. Sie enthält und vermittelt **keine** Sender, Filme oder
> Playlists. Nutze sie nur mit Playlists und Diensten, für die du die nötigen Rechte hast.

## Designs

Vier umschaltbare Designs unter *Einstellungen → App → Design*: **Klassisch dunkel** (Standard), **Cinema**, **Hell** und **Pro**.
Die Bilder sind Design-Vorschauen (Mockups mit Beispieldaten), keine Bildschirmfotos.

| Cinema | Hell | Pro |
|---|---|---|
| [![Cinema](docs/images/design-cinema.jpg)](docs/images/design-cinema.jpg) | [![Hell](docs/images/design-hell.jpg)](docs/images/design-hell.jpg) | [![Pro](docs/images/design-pro.jpg)](docs/images/design-pro.jpg) |
| OLED-Schwarz, oranger Akzent | Helles Apple-Design, blauer Akzent | Dicht und kompakt, Teal-Akzent |

## Screenshots

Alle Bilder sind Vorschauen mit Beispieldaten (keine echten Bildschirmfotos). Die Senderliste, der Player mit Info-Leiste, der TV-Guide, Filme und die Einstellungen stehen im Cinema-Design unter [Designs](#designs).

### Home Assistant

| Hinweise im Bild | Gerät in Home Assistant |
|---|---|
| [![Hinweise im Bild](docs/images/ha-hinweise.jpg)](docs/images/ha-hinweise.jpg) | [![Fernvio in Home Assistant](docs/images/ha-geraet.jpg)](docs/images/ha-geraet.jpg) |
| Countdown mit Ring, Kamerabild mit Rückblick und Antwort per Fernbedienung, kompakte Zeile | Steuerung, Sensoren und Medienplayer des Geräts ([Anleitung](docs/HOME-ASSISTANT-ANLEITUNG.md)) |

## Funktionen

**Einrichtung**
- Quelle wählen: M3U-Link, M3U-Datei (Speicher/USB) oder Xtream-Zugang, mehrere Playlists verwalten und direkt in der Senderliste wechseln
- **Alle Playlists zusammen** anzeigen: Gruppen bleiben je Playlist getrennt („ON › Deutschland“), Favoriten und Zuletzt gesehen gelten gemeinsam
- **Automatisch umschalten** (abschaltbar, ab Werk aus): Hakt ein Sender, läuft derselbe Sender aus einer anderen Playlist weiter
- Zugangsdaten verschlüsselt (Android Keystore), Senderliste, EPG und Filme laden beim Start im Hintergrund nach
- **Sechs Sprachen** (Deutsch, Englisch, Türkisch, Spanisch, Russisch, Albanisch): folgt der Systemsprache (sonst Englisch), wählbar unter *Einstellungen → App → Sprache* (auch die Meldungen des Rust-Kerns und die Home-Assistant-Entitätsnamen). Türkisch, Spanisch, Russisch und Albanisch sind maschinell übersetzt; neue Texte immer in allen Sprachen (`values-*/strings.xml` und `rust/iptv-core/src/lang_tr.rs`)

**Live-TV**
- Gruppen ein-/ausblenden und **in eigener Reihenfolge** sortieren, Senderlogos, Favoriten (verschiebbar), „Zuletzt gesehen“, Kanalnummern, Start mit letztem Sender
- Info-Leiste im Player mit Jetzt/Danach, Fortschritt und den zuletzt gesehenen Sendern
- **Sendersuche** über alle sichtbaren Gruppen; eigene Sendernummern aus der Playlist (`tvg-chno`) haben Vorrang
- Suche, Menüs und Listen schließen sich nach kurzer Zeit von selbst

**Player**
- Audiospur, Untertitel, **Lip-Sync** (pro Sender oder global), Bildformat, Sleep-Timer, Puffer-Profile
- **Timeshift**: Pause und Zurückspulen bei Live-Sendern
- **Bildfrequenz-Anpassung** am Fernseher (z. B. 50 Hz bei deutschen Sendern), im Player-Menü abschaltbar
- Medientasten, Kopfhörer und Systemsteuerung (MediaSession); am Handy **Bild-in-Bild** beim Verlassen der App, Übersichten auch im Hochformat
- Automatisches Wiederverbinden, adaptive Bitrate (HLS), Surround-Durchleitung, MP2-Ton per eingebautem Software-Decoder

**EPG und Archiv**
- TV-Guide als Raster, Jetzt/Danach, eigene EPG-Quelle, Catch-up bei unterstützten Anbietern (Xtream und M3U mit `catchup`-Angaben)
- Laufende Sendung **von vorn** starten, wenn der Sender ein Archiv hat
- Sendungs-Erinnerung mit Pop-up und „Jetzt umschalten“

**Filme und Serien**
- Poster-Raster, Suche in der Kategorie, Weiterschauen, automatisch nächste Folge

**Home Assistant (MQTT)**
- Steuerung, Status-, Fortschritts- und Anbieter-Sensoren, Sehdauer pro Tag, Lieblingssender
- Hinweise im Bild im Look der Info-Leiste: Werte mit Ring, Countdown, Kamerabild mit kurzem Rückblick (z. B. Frigate), Antwort per Fernbedienung, bis zu drei untereinander, Position und Größe wählbar
- Favoriten als Auswahlliste, Medienplayer-Gerät ([Anleitung](docs/HOME-ASSISTANT-ANLEITUNG.md))

**Medien (Fotos, Videos, Musik)**
- Eigener Reiter *Medien*: Quellen sind ein Ordner (Systemauswahl), Gerätespeicher und USB-Laufwerke direkt oder eine **Netzwerkfreigabe (Samba/SMB)** im Heimnetz; Zugangsdaten verschlüsselt im Keystore
- Dateibrowser mit Ordnern und **Vorschaubildern** (Fotos, RAW-Vorschau, Videobilder, Cover), Raster oder Liste, Sortierung, Position im Ordner wird beim Zurückgehen gemerkt
- **Bilder**: JPEG, PNG, GIF (animiert), WebP, BMP, HEIC/HEIF und AVIF (je nach Gerät), TIFF, ICO, TGA, QOI, PNM, HDR sowie RAW (DNG, CR2/CR3, NEF, ARW, ORF, RW2, RAF u. a. über die eingebettete Vorschau); Zoom, Verschieben, Drehen, Diashow, Details
- **Video und Audio**: MP4, MKV, WebM, AVI, MOV, TS, FLV, MPEG, OGG, MP3, FLAC, WAV, AAC, M4A, Opus u. a. (Umfang von Media3 und den Decodern des Geräts); Audiospur, Untertitel (eingebettet und Dateien neben dem Video: SRT, VTT, ASS/SSA, TTML), Geschwindigkeit, Bildgröße, Wiederholen, Zufall, Warteschlange, **Wiedergabelisten**, **Position wird gemerkt**, Zuletzt wiedergegeben
- Bedienung mit der Fernbedienung: ◀▶ spulen (wird bei Dauerdruck schneller), OK Pause und Leiste, Medientasten

**Sicherung**
- Playlist-Zugänge, Favoriten, Gruppen, Zuletzt gesehen, Weiterschauen und Einstellungen als **verschlüsselte Datei** (`.fvbak`, Argon2id + XChaCha20-Poly1305, Passwort wird nie gespeichert) in eine Datei oder auf eine **Samba-Freigabe** (SMB 2/3, signiert) sichern; beim ersten Start oder in den Einstellungen wiederherstellen

**Sonstiges**
- Selbst-Update über GitHub Releases mit Prüfsumme und Signaturvergleich
- Absturzprotokoll nur auf dem Gerät, ohne Adressen, unter *Einstellungen → App*
- Keine Werbung, kein Tracking, kein Konto

### Tasten im Player (Fire TV)

| Taste | Funktion |
|---|---|
| ▲ / ▼, CH+ / CH− | Sender wechseln |
| ◀ | Senderliste (dort ◀ ▶ = Gruppe) |
| ▶ | letzter Sender |
| OK | Info-Leiste, zweites OK = Senderliste |
| Play/Pause | Timeshift starten bzw. fortsetzen |
| ☰ Menü | Ton, Untertitel, Lip-Sync, Favorit, Bildformat, TV-Guide, Sleep-Timer, Einstellungen |
| 0–9 | Kanalnummer |
| Zurück | Overlay schließen bzw. Player verlassen |

## Installation

1. Die neueste APK (`iptv-player-<version>.apk`, der Dateiname bleibt aus Kompatibilitätsgründen) aus den [Releases](../../releases/latest) laden (die Datei `.sha256` daneben enthält die Prüfsumme). Feste Adresse für die neueste Version, z. B. für die App Downloader am Fire TV: `https://github.com/Chris8123/Iptvplayer/releases/latest/download/fernvio-latest.apk`.
2. Auf dem Gerät öffnen und die Installation bestätigen. Einmalig nötig: Erlaubnis „Unbekannte Apps installieren“.
   Fire TV: *Einstellungen → Mein Fire TV → Entwickleroptionen → Apps unbekannter Herkunft*.
3. Die App fragt nach deiner Quelle (M3U, Datei oder Xtream). Spätere Versionen aktualisiert die App selbst, siehe [App-Update](#app-update).

## Aufbau

```
rust/iptv-core/            Rust-Kern (UniFFI): m3u, xtream, epg, vod, store (SQLite), player, update, ha, catrun, media, backup, smb, mp2, lang
  tests/                   Integrations- und Angriffstests (lokale Testserver)
  fuzz/                    cargo-fuzz-Ziele
rust/uniffi-bindgen/       Generator für die Kotlin-Bindings
rust/kotlin-bindings-test/ JVM-Test Kotlin ↔ Rust
android/                   Android-App (Kotlin, Compose, minSdk 25 = Fire OS 6+, nur ARM)
docs/                      Sicherheitsbericht (PENTEST.md), Home-Assistant-Anleitung, Design-Vorschauen (images/)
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

Die App sucht bei jedem Öffnen (höchstens alle 30 Minuten) und unter **Einstellungen → App → App-Update**
nach einem neueren Release in diesem Repository. Ist eines da, zeigt sie die Versionshinweise,
lädt die APK, prüft sie und öffnet den Android-Installer. Du bestätigst die Installation einmal,
die App wird ohne Datenverlust aktualisiert.

Geprüft wird vor der Installation:
1. nur HTTPS, nur dieses Repository (`Chris8123/Iptvplayer`), Weiterleitungen nur zu GitHub-Servern,
2. Größe und **SHA-256** der APK gegen die Datei `<apk>.sha256` im selben Release,
3. Paketname, höhere Versionsnummer und **Signatur-Zertifikat** gegen die installierte App.

Einmalig nötig: Erlaubnis „Unbekannte Apps installieren“ für Fernvio.
Die App öffnet die Einstellung selbst; auf dem Fire TV: *Einstellungen → Mein Fire TV →
Entwickleroptionen → Apps unbekannter Herkunft → Fernvio*.

### Neues Release veröffentlichen

1. In `android/app/build.gradle.kts` `versionCode` erhöhen und `versionName` setzen (z. B. `0.18.1`), per PR nach `main`.
2. Auf GitHub *Releases → Draft a new release*, neuen Tag `v0.18.1` (Ziel `main`) anlegen, *Publish release*.
3. Der Workflow **Release** baut und signiert die APK, prüft den Signatur-Fingerabdruck und hängt
   `iptv-player-0.18.1.apk` + `.sha256` an das Release. Danach melden sich die installierten Apps.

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