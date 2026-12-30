# Intercom Baby Monitor

A [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) plugin that turns a kiosk into a baby monitor. Listeners on the network hear the room without an intercom call, so the kiosk keeps its screensaver, Now Playing and its music at full volume, and its intercom stays free for calls.

## Listening

[Intercom Satellite](https://github.com/meiser79/intercom-satellite) for Android listens with this plugin: where it runs, the kiosk's menu in the app starts listening. Any other client can listen too, see [Protocol](#protocol).

Another kiosk with this plugin can listen as well, one room at a time: choose the room under **Listen to** in its plugin settings or in Home Assistant, or run the plugin's action **Listen**:

- From a dashboard button: `ks://plugin/intercom-babymonitor/listen/Kids%20Room` listens to the kiosk named *Kids Room* at once; `ks://plugin/intercom-babymonitor/listen` and `ks://plugin/intercom-babymonitor/stop` open the list of kiosks and stop listening.
- From the kiosk drawer, a gesture or a button in Home Assistant, once enabled on the plugin's page: **Listen** opens the list of kiosks, **Stop** stops listening. The list follows kiosks coming and going while it is open.

The room plays on that kiosk at the room volume, and an indicator in its top right corner, below *Baby monitor* while that kiosk is listened to as well, shows the room and whether it is quiet or makes a sound. Hold its **Talk** button to talk back into the room with this kiosk's microphone, raised to a clear level like the room. The alarm sounds on it, with the indicator in red, when the room's plugin stops, its microphone is muted or paused, or a link that was up stays lost for 20 seconds; it sounds until someone touches the indicator. A touch without an alarm stops listening.

## How it works

- The plugin taps the kiosk's microphone after its echo cancellation and noise suppression, only while someone listens.
- Each listener has its own voice-operated gate on the kiosk: while the room is quiet, nothing is sent, so a listener on battery can sleep through the night.
- When the room makes a sound above the listener's threshold, the listener gets the audio, starting a second before the sound.
- What listeners hear is raised to a clear level, by up to the *Room gain*, and turned down at once for a loud sound so it does not clip. The gate and the levels see the room as it is, so the kiosk's microphone gain can stay where its wake word wants it.
- A listener can talk back into the room.
- If the kiosk's microphone is muted or stops, every listener is told at once.
- While anyone listens, the kiosk shows *Baby monitor* with a pacifier in the top right corner, over the screensaver and Now Playing.
- The plugin announces its port over mDNS as `_intercom-bm._tcp`, with the kiosk's name, so other kiosks can listen to it.
- Away from home, a listener can come through the [Intercom Gateway](https://github.com/meiser79/intercom-gateway)'s relay. The gateway finds the plugin by that announcement and lets listeners through to that port of this kiosk only. Such a listener asks for G.722, a quarter of the data.

## Home Assistant

Through the kiosk's ESPHome device:

| Entity | |
| --- | --- |
| Sound | Binary sensor: on while any listener's gate is open |
| Listeners | Sensor: how many listen now |
| Listen to | Select: the room this kiosk listens to, or *Off* |

## Setup

1. Enable the intercom on the kiosk, so it has an intercom key.
2. Install the plugin, paste the intercom key from **Settings > Intercom** into **Intercom key** and turn on **Allow listening**.

| Setting | Default | |
| --- | --- | --- |
| Language | English | The language of what the plugin shows on the kiosk: English or Deutsch. The Plugin Manager and Home Assistant stay in English |
| Allow listening | off | While it is off, the plugin opens no port |
| Intercom key | empty | The kiosk's intercom key. Without it, nobody can listen |
| Port | 2360 | The port listeners connect to |
| Encrypt | off | Listeners connect with TLS. Listeners, and kiosks listening to this one, must be set the same way |
| Room gain | 12 dB | How much the room, and this kiosk's voice when it talks back, is raised at most, 0 to 24 dB. Turn it down on a kiosk whose room comes too loud |
| Talk-back volume | 50 % | How loud a listener's voice plays, as a share of the kiosk's volume. The intercom's volume does not apply |
| Listen to | Off | Another kiosk whose room this kiosk plays. It lists the kiosks found on the network with this plugin and **Allow listening** on. It needs the same intercom key; **Allow listening** need not be on here |
| Room volume | 100 % | How loud the room listened to plays, as a share of the kiosk's volume |

Kiosk Satellite does not give plugins its intercom key, so it is pasted into the plugin once. After the intercom key changes, paste the new one.

## Privacy and security

- Listening is off until **Allow listening** is turned on, on the kiosk itself or in Remote Admin.
- Every connection needs a token signed with the kiosk's intercom key, valid for one minute and only once.
- The kiosk shows the indicator for as long as anyone listens.
- With **Encrypt** on, listeners connect with TLS, like intercom calls with **Encrypt communications**: the kiosk has a self-signed certificate of its own, and listeners take it without a check, as kiosks take each other's. TLS keeps the room from being overheard; the intercom key's token decides who may listen. Without it the audio travels unencrypted on the home network; through the Intercom Gateway's relay it is encrypted from the gateway onwards.

## Protocol

**mDNS:** `_intercom-bm._tcp` with the kiosk's name as the service name and in the TXT record `name`, `version`, and `tls`: `1` with **Encrypt** on, else `0`. A room the Intercom Gateway's relay announces for a listener far away carries `relay=1`; a kiosk listening to it asks for G.722.

**TLS:** with **Encrypt** on, the port takes only TLS, for the identity and the WebSocket alike, with the kiosk's self-signed certificate. Listeners take it without a check.

`GET /babymonitor/identity` answers `{"version", "key", "listeners", "tls"}`, where `key` is the first eight hex digits of the SHA-256 of the intercom key, so a listener sees a wrong key before it connects. At most one request a second per address.

`/babymonitor/listen?token=` is a WebSocket. The token has the format of the Kiosk Satellite intercom's: a base64url JSON payload `{"intercom": "babymonitor", "from", "n", "exp"}` and its HMAC-SHA256 with `"intercom:" + key`, joined by a dot. It expires within 90 seconds and is taken once.

From the plugin:

| Message | |
| --- | --- |
| `{"type": "hello", "version", "codec", "aboveFloorDb"}` | First. `codec` is `pcm16`, or `g722` for a listener that asked for it |
| `{"type": "gate", "open"}` | The listener's gate opened or closed |
| Binary | 80 ms of 16 kHz mono PCM16, only while the gate is open, starting with the second before it opened |
| `{"type": "level", "db", "floor", "threshold", "open"}` | Twice a second while levels are on |
| `{"type": "paused", "reason"}`, `{"type": "resumed"}` | The kiosk's microphone stopped delivering (`muted`, `paused`, or a close reason such as `permission`) or is back |

WebSocket pings every 15 seconds; a listener silent for 45 seconds is dropped.

From a listener:

| Message | |
| --- | --- |
| `{"type": "gate", "aboveFloorDb", "always"}` | The threshold above the room's floor, 3 to 40 dB, default 12, and whether the room is sent continuously |
| `{"type": "levels", "on"}` | Levels on or off, for example only while a meter shows |
| `{"type": "talk", "on"}` and binary frames | Talking back: the kiosk plays 16 kHz mono PCM16 at the talk-back volume and sends no room meanwhile |

**G.722:** a listener that offers the WebSocket subprotocol `intercom-g722` gets the room as ITU-T G.722 at 64 kbit/s, two samples a byte, and sends its voice the same way. It is what the Intercom Gateway's relay carries for intercom calls.

## Build

```sh
python3 tools/test.py
python3 tools/build.py
```

Releases are built by GitHub Actions from a published release.
