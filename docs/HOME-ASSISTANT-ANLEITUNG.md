# IPTV Player mit Home Assistant verbinden (ab 0.7.0)

Die App verbindet sich mit deinem MQTT-Broker (Mosquitto-Add-on, bei dir schon eingerichtet).
Home Assistant legt das Gerät danach **automatisch** an (MQTT Discovery). In der App wird kein Port geöffnet.

## 1. MQTT-Benutzer für die App anlegen

Am einfachsten ein eigener Home-Assistant-Benutzer nur für die App:

1. Einstellungen → Personen → Benutzer → **Benutzer hinzufügen**
2. Name z. B. `iptv`, sicheres Passwort, „Nur lokal anmelden“ an, **kein** Administrator.

Das Mosquitto-Add-on akzeptiert HA-Benutzer automatisch als MQTT-Login.
(Alternative: im Add-on unter Konfiguration → `logins` einen Eintrag anlegen.)

## 2. App einstellen

App → Zahnrad → **Smart Home → Home Assistant (MQTT)**

| Feld | Wert |
|---|---|
| Verbindung | an |
| Broker | IP deines Home Assistant, z. B. `192.168.1.10` (oder `homeassistant.local`) |
| Port | `1883` (ohne TLS) bzw. `8883` (mit TLS) |
| Benutzer / Passwort | aus Schritt 1 |
| Gerätename | z. B. `Fire TV Wohnzimmer` oder `Handy` |

„Speichern und verbinden“ → Status zeigt **„Verbunden mit …“**.

Nur Adressen im Heimnetz sind erlaubt (192.168.x.x, 10.x.x.x, 172.16–31.x.x, IPv6 fd…/fe80…).

## 3. Optional, empfohlen: TLS

Ohne TLS sind Passwort und Befehle im WLAN mitlesbar. Mit dem Mosquitto-Add-on:

1. Zertifikat in `/ssl` ablegen (z. B. `fullchain.pem` und `privkey.pem`), im Add-on `certfile`/`keyfile` eintragen, Add-on neu starten → Port **8883**.
2. In der App:
   - **„TLS, gültiges Zertifikat“**, wenn es ein öffentliches Zertifikat ist (z. B. Let's Encrypt mit passendem Namen).
   - **„TLS, Fingerabdruck“** für ein selbst signiertes Zertifikat. Fingerabdruck im Terminal-Add-on ermitteln:
     `openssl x509 -in /ssl/fullchain.pem -noout -fingerprint -sha256`
     Den Wert (mit oder ohne Doppelpunkte) in die App kopieren. Nach einem neuen Zertifikat muss er neu eingetragen werden.

## 4. Was in Home Assistant erscheint

Gerät **„IPTV Player“** (bzw. dein Gerätename) unter Einstellungen → Geräte → MQTT:

| Entität | Funktion |
|---|---|
| `sensor.iptvplayer_status` | idle / playing / paused / buffering / error |
| `sensor.iptvplayer_channel` | aktueller Sender (Attribute: Nummer, Sendung, Lautstärke) |
| `sensor.iptvplayer_programme` | laufende Sendung (aus dem EPG) |
| `sensor.iptvplayer_title` | Film-/Folgentitel bei Filmen, Serien, Catch-up |
| `text.iptvplayer_select_channel` | Sender wählen: Nummer (`12`) oder Name (`ZDF`) |
| `button.iptvplayer_play_pause`, `…_stop`, `…_next`, `…_previous` | Steuerung |
| `number.iptvplayer_volume` | Lautstärke 0–100 % |
| `event.iptvplayer_reminder` | Erinnerung an eine gemerkte Sendung |

Mit zwei Geräten (Handy + Fire TV) hängt HA beim zweiten `_2` an die Entitäts-IDs.

Befehle wirken nur, solange die App im Vordergrund läuft.

## 5. Erinnerungen

Im **TV-Guide** eine künftige Sendung wählen → **OK** → 🔔 (nochmal OK = entfernen).
Zwei Minuten vor Beginn zeigt die App einen Hinweis und sendet das Ereignis an Home Assistant.

Beispiel-Automation (Benachrichtigung aufs Handy):

```yaml
alias: IPTV Erinnerung aufs Handy
triggers:
  - trigger: state
    entity_id: event.iptvplayer_reminder
actions:
  - action: notify.mobile_app_DEIN_HANDY
    data:
      title: "Gleich im TV"
      message: >-
        {{ trigger.to_state.attributes.title }} auf {{ trigger.to_state.attributes.channel }}
        um {{ trigger.to_state.attributes.start | timestamp_custom('%H:%M') }}
```

Weitere Ideen: Licht dimmen, wenn `sensor.iptvplayer_status` auf `playing` geht; per Sprachassistent
`text.set_value` mit `ZDF` auf `text.iptvplayer_select_channel`.

## 6. Optional: Rechte einschränken (ACL)

Wer im Broker unter `iptvplayer/…/set/` schreiben darf, kann den Player steuern. Wenn du ACLs im
Mosquitto-Add-on nutzt, reicht für den App-Benutzer:

```
user iptv
topic readwrite iptvplayer/#
topic write homeassistant/#
```

## Fehlermeldungen

| Meldung | Ursache |
|---|---|
| Broker liegt nicht im Heimnetz | öffentliche Adresse eingetragen → lokale IP nehmen |
| Benutzername/Passwort falsch | Login aus Schritt 1 prüfen |
| Broker lehnt ab (Port prüfen) | falscher Port / Add-on läuft nicht |
| TLS: Zertifikat passt nicht zum Fingerabdruck | Fingerabdruck neu ermitteln |
| TLS-Fehler | TLS gewählt, Broker aber ohne TLS (oder umgekehrt) |
