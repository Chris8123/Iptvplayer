# Fernvio mit Home Assistant verbinden (ab 0.7.0)

Die App verbindet sich mit deinem MQTT-Broker (Mosquitto-Add-on, bei dir schon eingerichtet).
Home Assistant legt das Gerät danach **automatisch** an (MQTT Discovery). In der App wird kein Port geöffnet.

## 1. MQTT-Benutzer für die App anlegen

Am einfachsten ein eigener Home-Assistant-Benutzer nur für die App:

1. Einstellungen → Personen → Benutzer → **Benutzer hinzufügen**
2. Name z. B. `iptv`, sicheres Passwort, „Nur lokal anmelden“ an, **kein** Administrator.

Das Mosquitto-Add-on akzeptiert HA-Benutzer automatisch als MQTT-Login.
(Alternative: im Add-on unter Konfiguration → `logins` einen Eintrag anlegen.)

## 2. App einstellen

App → Zahnrad → **Smart Home → Verbindungsdaten**

| Feld | Wert |
|---|---|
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

Gerät **„Fernvio“** (bzw. dein Gerätename) unter Einstellungen → Geräte → MQTT:

| Entität | Funktion |
|---|---|
| `sensor.iptvplayer_status` | idle / playing / paused / buffering / error |
| `sensor.iptvplayer_channel` | aktueller Sender (Attribute: Nummer, Sendung, Lautstärke) |
| `sensor.iptvplayer_programme` | laufende Sendung (aus dem EPG) |
| `sensor.iptvplayer_title` | Film-/Folgentitel bei Filmen, Serien, Catch-up |
| `text.iptvplayer_select_channel` | Sender wählen: Nummer (`12`) oder Name (`ZDF`) |
| `select.iptvplayer_favourite_channel` | Favorit aus einer Liste wählen (ab 0.22.0, PIN-geschützte Sender fehlen dort) |
| `button.iptvplayer_play_pause`, `…_stop`, `…_next`, `…_previous` | Steuerung |
| `button.iptvplayer_play`, `…_pause` | nur starten bzw. nur anhalten, ohne umzuschalten (ab 0.22.0) |
| `binary_sensor.iptvplayer_visible` | an = App ist auf dem Bildschirm, nur dann wirken Befehle (ab 0.22.0) |
| `sensor.iptvplayer_next_programme`, `…_remaining`, `…_sleep` | nächste Sendung, Restzeit und Sleep-Timer in Minuten (ab 0.22.0) |
| `sensor.iptvplayer_dropped_frames`, `…_reconnects`, `…_buffer` | verlorene Bilder und Neuverbindungen seit dem Umschalten, Pufferstand in Sekunden; nur bei Live-TV (ab 0.23.3) |
| `sensor.iptvplayer_seamless_reconnects` | Neuverbindungen ohne sichtbaren Sprung seit dem Umschalten (ab 0.24.0) |
| `event.iptvplayer_notice_action` | jemand hat auf einen Hinweis geantwortet (ab 0.22.0, siehe Abschnitt 5a) |
| `number.iptvplayer_volume` | Lautstärke 0–100 % |
| `event.iptvplayer_reminder` | Erinnerung an eine gemerkte Sendung |
| `sensor.iptvplayer_progress` | Fortschritt in % (Film/Folge oder laufende Sendung); Position/Länge als Attribute am Sender-Sensor (ab 0.12.0) |
| `image.iptvplayer_logo` | Senderlogo bzw. Filmposter (ab 0.12.0) |
| `binary_sensor.iptvplayer_provider` | Verbindung zum Anbieter: an = zuletzt lief ein Stream, aus = zuletzt Fehler (ab 0.12.0) |
| `sensor.iptvplayer_watch_today` | Sehdauer heute in Minuten (ab 0.12.0) |
| `sensor.iptvplayer_favourite` | meistgesehener Sender der letzten 30 Tage (ab 0.12.0) |
| `notify.iptvplayer_notify` | Hinweis im Bild einblenden (ab 0.12.0, siehe Abschnitt 5a) |

Mit zwei Geräten (Handy + Fire TV) hängt HA beim zweiten `_2` an die Entitäts-IDs.

Befehle wirken nur, solange die App im Vordergrund läuft.

## 5. Erinnerungen

Im **TV-Guide** eine künftige Sendung wählen → **OK** → 🔔 (nochmal OK = entfernen).
Zwei Minuten vor Beginn zeigt die App einen Hinweis und sendet das Ereignis an Home Assistant.

Beispiel-Automation (Benachrichtigung aufs Handy):

```yaml
alias: Fernvio Erinnerung aufs Handy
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

## 5a. Hinweise im Bild (ab 0.12.0)

Ein Hinweis erscheint über dem laufenden Bild und verschwindet von selbst. Er nimmt
keinen Fokus, die Fernbedienung bedient weiter die App. Position und Größe stehen unter *Einstellungen → Smart Home → Hinweise im Bild*,
dort gibt es auch ein Beispiel. Bis zu drei Hinweise stehen untereinander. Hinweise erscheinen nur, wenn die App
sichtbar ist; mit `important` werden sie bis zu 30 Minuten lang nachgereicht.

Nur Text, z. B. „Waschmaschine fertig“:

```yaml
action: notify.send_message
target:
  entity_id: notify.iptvplayer_notify
data:
  message: Waschmaschine ist fertig
```

Mit Titel, Kamerabild und Anzeigedauer (3–120 s, Standard 10 s) geht es per MQTT als JSON:

```yaml
alias: Türklingel im Fernseher
triggers:
  - trigger: state
    entity_id: binary_sensor.tuerklingel
    to: "on"
actions:
  - action: mqtt.publish
    data:
      topic: iptvplayer/DEINE_GERAETE_ID/set/notify
      payload: >-
        {{ {"title": "Es klingelt", "message": "Haustür",
            "image": "http://192.168.1.10:8123" ~ state_attr('camera.haustuer', 'entity_picture'),
            "seconds": 20} | to_json }}
```

Ab 0.17.8 gibt es zusätzlich diese Felder:

| Feld | Wirkung |
|---|---|
| `label` | kleine Zeile in Akzentfarbe über dem Titel, z. B. `Küche` |
| `icon` | `bell` (Standard), `kitchen`, `washer`, ab 0.22.0 auch `heating`, `door`, `light`, `package`, `camera`, `warning` |
| `countdown` | Restzeit in Sekunden, wird als Ring live heruntergezählt. Nach `seconds` schrumpft die Karte ab 0.22.0 zur kleinen Zeile und bleibt bis zum Ablauf |
| `dismiss` | `true` blendet laufende Countdowns wieder aus, andere Hinweise bleiben stehen. Zusammen mit `id` nur diesen Hinweis |

Ab 0.22.0:

| Feld | Wirkung |
|---|---|
| `id` | Kennung. Ein neuer Hinweis mit gleicher Kennung ersetzt den alten an derselben Stelle. Ohne `id` gilt das für Hinweise mit gleichem Titel |
| `value`, `min`, `max`, `unit`, `current` | Wertanzeige mit Ring: Wert, Bereich (Standard 0 bis 100), Einheit und optional der Ist-Wert |
| `warning` | `true` zeigt den Hinweis in Warnfarbe und reicht ihn nach, falls die App gerade nicht sichtbar ist |
| `important` | `true` reicht den Hinweis nach, ohne Warnfarbe |
| `refresh` | Bild alle 2 bis 60 Sekunden neu laden, solange der Hinweis steht |
| `action` | Antwort anbieten: `{"id": "licht_an", "label": "Licht an"}`. Am Fernseher löst die Menütaste ☰ sie aus, am Handy das Antippen |

Ab 0.23.0:

| Feld | Wirkung |
|---|---|
| `intro` | Adresse eines animierten GIF, das einmal vor dem eigentlichen Bild läuft, z. B. der Rückblick von Frigate. Es gelten dieselben Regeln wie für `image` |
| `intro_frames` | nur die letzten 1 bis 12 Bilder zeigen (Standard 6). Frigate speichert etwa ein Bild pro Sekunde |
| `intro_ms` | Anzeigedauer je Bild, 100 bis 2000 ms (Standard 500) |

Person im Garten mit Frigate, 3 Sekunden Rückblick und danach das aktuelle Bild:

```yaml
alias: Person im Garten am Fernseher zeigen
mode: single
max_exceeded: silent
triggers:
  - trigger: mqtt
    topic: frigate/reviews
conditions:
  - "{{ trigger.payload_json.type in ['new', 'update'] }}"
  - "{{ trigger.payload_json.after.camera == 'garten' }}"
  - "{{ 'person' in trigger.payload_json.after.data.objects }}"
  - "{{ trigger.payload_json.type == 'new' or 'person' not in trigger.payload_json.before.data.objects }}"
actions:
  - delay: 1
  - action: notify.send_message
    target:
      entity_id: notify.iptvplayer_notify
    data:
      message: >-
        {% set r = trigger.payload_json.after %}
        {% set ha = 'http://192.168.1.10:8123' %}
        {{ {"id": "garten", "title": "Person im Garten", "icon": "camera", "seconds": 20,
            "intro": ha ~ "/api/frigate/notifications/" ~ r.id ~ "/review_preview.gif",
            "intro_frames": 3 + (now().timestamp() - r.start_time) | round(0) | int,
            "image": ha ~ state_attr("camera.garten", "entity_picture") ~ "&width=1280&height=720",
            "refresh": 2} | to_json }}
  - delay: 60
```

Heizung mit Ring:

```yaml
action: notify.send_message
target:
  entity_id: notify.iptvplayer_notify
data:
  message: >-
    {{ {"id": "heizung", "title": "Wohnzimmer", "icon": "heating",
        "value": state_attr("climate.wohnzimmer", "temperature"),
        "current": state_attr("climate.wohnzimmer", "current_temperature"),
        "min": 5, "max": 30, "unit": "°C", "seconds": 4} | to_json }}
```

Auf eine Antwort reagieren:

```yaml
triggers:
  - trigger: state
    entity_id: event.iptvplayer_notice_action
    not_from: unavailable
conditions:
  - "{{ trigger.to_state.attributes.action == 'licht_an' }}"
actions:
  - action: light.turn_on
    target:
      entity_id: light.flur
```

Das JSON kann auch als `message` von `notify.send_message` geschickt werden, dann ist keine Geräte-ID nötig:

```yaml
action: notify.send_message
target:
  entity_id: notify.iptvplayer_notify
data:
  message: >-
    {{ {"title": "Alexa-Timer", "label": "Küche", "message": "läuft gleich ab",
        "icon": "kitchen", "countdown": 120, "seconds": 10} | to_json }}
```

Die Geräte-ID steht in den Topics des Geräts unter Einstellungen → Geräte → MQTT → „MQTT-Info“.

Regeln für das Bild:
- nur `http://` oder `https://` ohne Benutzer/Passwort in der Adresse,
- das Bild muss vom **selben Rechner wie der MQTT-Broker** kommen (beim Mosquitto-Add-on also von Home Assistant selbst,
  z. B. über `/api/camera_proxy/…`). Andere Adressen lehnt die App ab, auch andere Geräte im Heimnetz,
- keine Weiterleitungen, max. 2 MB, PNG/JPEG/GIF/WebP bis 4096 × 4096 Pixel,
- `https` nur mit gültigem Zertifikat. Für selbst signierte Zertifikate die `http`-Adresse im Heimnetz nehmen.

`entity_picture` einer Kamera enthält ein kurzlebiges Zugriffs-Token. Damit ist kein
Langzeit-Token in der Automation nötig.

## 5b. Als Mediaplayer in Home Assistant (ab 0.12.0)

Per MQTT Discovery kann die App selbst keinen `media_player` anlegen, das unterstützt
Home Assistant nicht. Mit dem eingebauten **Universal Media Player** werden die Entitäten zu
einem Mediaplayer zusammengefasst. Das kommt in die `configuration.yaml`, danach HA neu starten:

```yaml
media_player:
  - platform: universal
    name: Fernvio
    unique_id: iptvplayer_universal
    state_template: >-
      {% set s = states('sensor.iptvplayer_status') %}
      {{ {'playing': 'playing', 'buffering': 'buffering', 'paused': 'paused'}.get(s, 'idle') }}
    attributes:
      volume_level: sensor.iptvplayer_channel|volume_level
      media_title: sensor.iptvplayer_channel|media_title
      source: sensor.iptvplayer_channel|favourite
      source_list: select.iptvplayer_favourite_channel|options
      app_name: sensor.iptvplayer_channel
      media_position: sensor.iptvplayer_channel|position
      media_duration: sensor.iptvplayer_channel|duration
    commands:
      media_play_pause:
        action: button.press
        target: { entity_id: button.iptvplayer_play_pause }
      media_play:
        action: button.press
        target: { entity_id: button.iptvplayer_play }
      media_pause:
        action: button.press
        target: { entity_id: button.iptvplayer_pause }
      select_source:
        action: select.select_option
        target: { entity_id: select.iptvplayer_favourite_channel }
        data: { option: "{{ source }}" }
      media_stop:
        action: button.press
        target: { entity_id: button.iptvplayer_stop }
      media_next_track:
        action: button.press
        target: { entity_id: button.iptvplayer_next }
      media_previous_track:
        action: button.press
        target: { entity_id: button.iptvplayer_previous }
      volume_set:
        action: number.set_value
        target: { entity_id: number.iptvplayer_volume }
        data: { value: "{{ (volume_level * 100) | round(0) }}" }
```

Bis 0.21.0 schalteten `media_play` und `media_pause` beide nur um. Wer den Block schon benutzt, ersetzt ihn durch diesen.

Das Senderlogo
zeigt eine Bild-Karte mit `image.iptvplayer_logo` neben der Mediaplayer-Karte, den Fortschritt
`sensor.iptvplayer_progress` (z. B. als Balken-Karte).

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
