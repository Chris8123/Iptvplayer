# IPTV Player

Eigener IPTV-Client für Android-Handy und Amazon Fire TV (aktuell Version 0.7.1).
Rust-Kern (M3U, Xtream-API, EPG, VOD, Home Assistant/MQTT) über UniFFI, Oberfläche in Kotlin/Jetpack Compose,
Wiedergabe mit Media3/ExoPlayer.

| Phase | Inhalt | Stand |
|---|---|---|
| 1 | Grundgerüst, M3U, Gruppen ein-/ausblenden, Senderlogos | fertig |
| 2 | Live-TV-Player, Audiospur, Lip-Sync | fertig |
| 3 | EPG / TV-Guide | fertig |
| 4 | Filme und Serien (VOD) | fertig |
| 5 | Stabilität, Release-Build, Catch-up | fertig |
| 6 | Home Assistant über MQTT (Anleitung: `docs/HOME-ASSISTANT-ANLEITUNG.md`) | fertig |

Sicherheitsberichte aller Phasen: `PENTEST.md`.

> **Hinweis:** Die App ist ein reiner Player. Sie enthält und vermittelt **keine** Sender, Filme oder
> Playlists. Nutze sie nur mit Playlists und Diensten, für die du die nötigen Rechte hast.

```
rust/                      Rust-Kern (Cargo-Workspace)
  iptv-core/               M3U-Parser, Download, Gruppen-Sichtbarkeit, Logo-Cache (UniFFI)
    tests/net.rs           Netzwerk-Angriffstests (Redirects, gzip-Bombe, TLS, Timeouts)
    fuzz/                  cargo-fuzz-Ziele (m3u_parse, url_check)
  uniffi-bindgen/          Generator für die Kotlin-Bindings
  kotlin-bindings-test/    JVM-Test: Kotlin → Rust über die echten Bindings
android/                   Android-App (Kotlin, Jetpack Compose, minSdk 25 / Fire OS 6+)
PENTEST.md                 Sicherheitsbericht (alle Phasen)
docs/                      Anleitungen
```

## Voraussetzungen

- Android Studio (aktuell) mit SDK 36 und **NDK** (SDK Manager → SDK Tools → NDK)
- Rust: https://rustup.rs
- Einmalig:
  ```sh
  rustup target add aarch64-linux-android armv7-linux-androideabi
  cargo install cargo-ndk
  ```
- `ANDROID_NDK_HOME` setzen (oder `ndk.dir` wird von cargo-ndk über `ANDROID_HOME` gefunden).

## Bauen

```sh
cd android
./gradlew assembleDebug        # baut automatisch zuerst den Rust-Kern + Bindings
```
Die Gradle-Tasks `cargoNdkBuild` und `generateUniffiBindings` laufen vor jedem Build.
APK: `android/app/build/outputs/apk/debug/app-debug.apk`

Auf den Fire TV Stick: Entwickleroptionen → ADB-Debugging an, dann
`adb connect <IP-des-Sticks>` und `adb install -r app-debug.apk`.

## Tests

```sh
cd rust
cargo test                          # 83 Unit-, Netzwerk- und Fuzz-Tests
cargo clippy --all-targets -- -D warnings
cd kotlin-bindings-test && ./gradlew test   # Kotlin ↔ Rust (Linux; JNA lädt libiptv_core.so)
cd ../iptv-core/fuzz && cargo +nightly fuzz run m3u_parse -- -max_total_time=300
```

## Was Phase 1 kann

- M3U-URL eingeben (Warnung bei unverschlüsseltem `http://`), Playlist laden
- Gruppen und Kanäle anzeigen; Zwei-Spalten-Ansicht auf TV/Tablet, Liste→Detail auf dem Handy
- **Gruppen ein-/ausblenden** („Gruppen ein-/ausblenden“), dauerhaft gespeichert
- **Senderlogos** aus `tvg-logo`, geprüft und auf der Platte gecacht (7 Tage, max. 64 MB)
- Bedienung mit Fire-TV-Fernbedienung (D-Pad-Fokus sichtbar), Leanback-Launcher-Eintrag
- Playlist-URL (mit Zugangsdaten) verschlüsselt per Android Keystore gespeichert

## Was Phase 2 (Player) kann

Media3/ExoPlayer, Stream-Prüfung im Rust-Kern (`rust/iptv-core/src/player.rs`).

| Taste (Fire TV) | Funktion |
|---|---|
| ▲ / ▼, CH+ / CH− | Sender wechseln (innerhalb der Gruppe, umkehrbar im Menü) |
| ◀ | Senderliste am linken Rand (dort ◀ ▶ = Gruppe wechseln) |
| ▶, Letzter-Kanal-Taste | zurück zum letzten Sender (auch im Menü) |
| OK | Info-Leiste (Nummer, Logo, Uhrzeit, HD/FHD, Lip-Sync, Sleep); zweites OK öffnet die Senderliste |
| ☰ Menü | Audiospur, Untertitel, Lip-Sync (±20 ms, pro Sender gespeichert), Favorit, Bildformat (Einpassen/Zoom/Strecken), Sleep-Timer, Stream-Infos, Hardware/Software-Decoder, Puffer-Profil, Kanalwechsel umkehren, letzter Sender beim Start |
| 0–9 | Kanalnummer eingeben (durchgehende Nummerierung über sichtbare Gruppen) |
| Zurück | Overlay schließen bzw. Player verlassen |

Stabilität: Puffer-Profile (Schnell/Ausgewogen/Stabil), automatisches Wiederverbinden mit wachsender
Pause (auch bei hängendem oder beendetem Stream), adaptive Bitrate bei HLS, HLS-Rückfall für Streams ohne Dateiendung.
Favoriten erscheinen als eigene Gruppe „★ Favoriten“. Nach dem Schließen des Players zeigt die Übersicht die Gruppe des laufenden Senders, markiert ihn (▶) und setzt den Fokus darauf. Auf dem Handy: Tippen zeigt Bedienknöpfe.

Gebaut wird nur für ARM (`arm64-v8a`, `armeabi-v7a`), passend für Handys und alle Fire-TV-Sticks.

## Was Phase 3 (EPG) kann

- Programmführer aus Xtream `xmltv.php` bzw. `url-tvg` der M3U, Streaming-Parser im Rust-Kern (`epg.rs`), gzip automatisch
- Gespeichert in `playlist.db.epg`: nur Sender sichtbarer Gruppen + Favoriten, 2 h zurück bis 4 Tage voraus
- Lädt automatisch, wenn älter als 12 h, und nach „Aktualisieren“ – im Hintergrund, die Liste bleibt bedienbar
- Jetzt/Danach mit Fortschrittsbalken in Senderliste, Player-Senderliste und Info-Leiste (mit Beschreibung)
- TV-Guide-Raster: aus der Übersicht (Kalender-Symbol) oder im Player (Guide-Taste / Menü → TV-Guide);
  ▲▼ Sender, ◀▶ Sendungen/Zeit, OK spielt ab, Zurück schließt
- Übersicht: Länderpräfix und Qualität (4K/UHD/HD) als Kennzeichen, Trenner-Einträge („#####“) werden beim Import entfernt

Noch nicht: VOD (Phase 4).

## App-Update über GitHub Releases (ab 0.8.0)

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

1. In `android/app/build.gradle.kts` `versionCode` erhöhen und `versionName` setzen (z. B. `0.8.1`).
2. Committen, dann Tag pushen: `git tag v0.8.1 && git push origin v0.8.1`.
3. Der Workflow **Release** (`.github/workflows/release.yml`) baut die APK, signiert sie, prüft den
   Signatur-Fingerabdruck, erzeugt `iptv-player-0.8.1.apk` + `.sha256` und legt das Release an.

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
