<p align="center">
  <img src="app/src/main/assets/web/shared/app-icon-ios.webp" width="120" alt="OverDrive Logo">
</p>

<h1 align="center">OverDrive</h1>
<p align="center">Advanced Sentry Mode for BYD Vehicles</p>
<p align="center">
  <a href="https://github.com/yash-srivastava/Overdrive-release/releases/latest">Download</a> •
  <a href="https://www.overdrive.qd.je">Website</a> •
  <a href="https://discord.gg/PZutk9fg4h">Discord</a> •
  <a href="#features">Features</a> •
  <a href="https://www.overdrive.qd.je/guide/">Setup Guide</a> •
  <a href="#home-assistant-integration">Home Assistant</a> •
  <a href="#translations">Translate</a>
</p>

Free, open-source dashcam and sentry mode app built specifically for BYD vehicles with DiLink v3. All data stays on your device — no cloud, no accounts, no subscriptions.

---

<p align="center">
  <a href="https://www.youtube.com/watch?v=MSgcZPENKfs">
    <img src=".github/assets/overdrive-demo.gif" alt="Click to Watch OverDrive Demo" width="100%">
  </a>
  <br>
  <sub>▶ Click to watch the full video on YouTube</sub>
</p>

---


## Quick Start (Use Pre-built APK)

Download the latest APK from [GitHub Releases](https://github.com/yash-srivastava/Overdrive-release/releases/latest) and install it directly on your BYD head unit.

### 1. Prerequisites
- Ensure **Wireless ADB** is enabled on your device before launching the app.
- **Installed but no icon (Atto 3 EVO and other head units with driver profiles):** OverDrive was installed for another user. Run `adb shell am get-current-user` to get your user number (for example 13), then `adb shell pm install-existing --user 13 com.overdrive.app`.

### 2. Initial Configuration
1. **Authorize ADB:** On first launch, accept the ADB authentication prompt on your device screen.
2. **Background Persistence:** In Settings, ensure the **"Disable Autostart"** toggle is **unchecked**. This is critical for reliable background operation. On firmware with the BYD auto-start dialog, the setup guide's opt-in automatic recheck verifies the switch after an update (one pass, at most three attempts per install, when parked with the screen on). The WebUI dashboard shows the last observed switch state and time, not a live firmware reading. An unverified state may require an in-car check.

3. In **Vehicle Setup**, ATTO 2 DM-i owners can select **Active (7.8 kWh)** or **Boost (18.0 kWh)**. The trim sets the battery capacity, and both use the existing ATTO 2 artwork.

> ⚠️ **CRITICAL: Hard Reboot Required**
> After the first installation and initial run, you must hard reboot the device:
> Press and hold the **Volume Down** button for 5 seconds. Wait for the system to fully restart.
> This step is necessary to finalize the installation.

### 3. Network & Tunnel Setup

Enable your preferred tunnel (Zrok, Cloudflared or Tailscale).

### Telegram Notifications Setup
1. Message [@BotFather](https://t.me/BotFather) on Telegram → `/newbot` → follow prompts → get your bot token
2. Message [@userinfobot](https://t.me/userinfobot) → `/start` → copy your Chat ID
3. In OverDrive: Settings → Notifications → enter bot token & chat ID

---

## Why OverDrive?

| Feature | OverDrive | Other Apps |
|---|---|---|
| CPU Usage | **<28%** | 70–90% |
| Proximity Recording | ✅ Market First | ❌ |
| Real-time Performance Monitor | ✅ Built-in | ❌ |
| ISP Blocklist Bypass | ✅ Via BYD SIM | ❌ Requires WiFi Hotspot |
| Remote Access | 4 methods (LAN, Cloudflared, Zrok, Tailscale), plus WireGuard for private services | Usually 1 (if any) |
| ADB Shell Runner | ✅ | ❌ |
| Telegram Notifications | ✅ Free | Paid or None |
| Data Privacy | 100% On-Device | Often Cloud-Required |
| Price | **Free Forever** | $5–50/month |

## Features

- **Optimized Recording Pipeline** — <28% CPU, ~150MB memory, <3s boot time
- **Proximity Recording (Market First)** — Uses BYD's 8 parking radar sensors to trigger recording only when objects approach. Configurable trigger levels, pre-event buffer, and 500ms debouncing.
- **Advanced Sentry Mode** — 24/7 surveillance with motion detection and AI object recognition
- **Parked Impact Detection** — Confirmed accelerometer impacts can start or extend a sentry event recording (or be captured in continuous mode), with optional BYD Cloud flash-lights or horn-and-lights deterrence.
- **Real-time Performance Monitor** — CPU, GPU, memory usage, and battery voltage dashboard
- **DiLink 5 walk-away after switch-off** — If the car restarts Bluetooth, a recently nearby phone can still qualify for locking when it reconnects farther away.
- **Bluetooth departure confirmation** can require repeated weak phone signals before a disconnect counts toward locking. Available on all cars that report connected phone signal strength. Enable it in Remote Access after calibrating Near and Away.
  On DiLink 5, a brief signal rebound can still count after repeated weak readings. A strong return cancels this evidence.
  With automatic locking and departure confirmation enabled on DiLink 5, a phone moving out of Near can start a Bluetooth LE scan for up to 45 seconds. A weakening signal from that phone can help confirm a disconnect just short of Away.
- **Manual Wi-Fi connection** — With Wi-Fi on, join an existing saved network visible in cached Wi-Fi scan results from the WebUI dashboard (except in DiLink 5 mode). The network stays saved and can auto-join; switching can interrupt remote access and, on some firmware, BYD cloud services.
- **Tyre telemetry** — Dashboard shows each wheel's pressure in the selected unit and temperature in °C when available.
- **Climate preconditioning presets** — Create named dashboard Quick Controls for a target cabin temperature, airflow direction, fan speed and run time, with optional driver and passenger seat heating. Edit saved climate presets in Key Mapping without deleting the dashboard button.
- **Startup assistance** is under Sentry → General in Advanced mode. The parked options are off by default. OverDrive watches the selected switches for up to 90 seconds after power-on. It only requests a change if the switch is active and the car reports P and 0 km/h. Moving or leaving P ends the check. Each switch gets at most one request per ignition, even if the service restarts. Check the result on the vehicle display before driving.
  - **Speed-limit warning (SLW)** is available on compatible firmware. On DiLink 5, confirm a Sealion 7 in Settings to use its full profile. Existing Sealion 7 and D50F settings remain separate.
  - **Lane departure assist (LDA) and child presence detection (CPD)** require a manually selected Seal U DM-i in Default mode and compatible firmware. CPD also requires the car to report the equipment as installed. Delayed CPD is preserved. Disabling LDA can remove steering assistance and lane warnings. Disabling CPD can silence alerts for a child left in the car.
- **Saved seat positions** — On the Sealion 7 in DiLink 5 mode, view and save the current driver seat and side mirror positions. Movement from saved positions is unavailable on this model.
- **ISP Blocklist Bypass** — Browse via BYD's built-in SIM card without a dedicated hotspot
- **ADB Shell Runner** — Built-in terminal for running commands, checking processes, and viewing logs
- **Telegram Notifications** — Instant alerts for motion detection, recording events, and low battery
- **Recording Library** — Calendar view for browsing and managing recordings. Clips are marked watched after 2.5 seconds of playback or when a shorter clip is played through. Events also offers **Mark all watched** to mark every indexed recording regardless of the current page or active filters. Watched badges are saved on the car and refreshed when the Events list becomes visible again, when a page is restored, or after a reconnect, including when switching between LAN and remote access. In List view, the player can continue to newer or older clips after each one ends (off by default). Playlist settings can independently skip powered-on `dvr_*`, powered-off `dvr_p*`, `event_*`, `cam_*`, or watched clips without hiding them from the list. With **Mark skipped clips watched at the end**, the kinds of clips the playlist skips are marked watched too, once nothing else is left unwatched. Enable **Play only marked Sentry moments** to skip unmarked gaps in Sentry clips with detection ranges (including the event-start and deterrent markers with brief context); playing them all marks the clip watched. Other clips and clips without usable detections play in full. Resume unwatched starts at the oldest matching unwatched clip when reviewing newer clips (the newest when reviewing older clips), across all pages of the active filters. The shared Events and Parking clip player supports 0.1×–10.0× playback speed: use the slider, −/+ buttons or [ / ] shortcuts for 0.1× steps, or tap a preset. In browser fullscreen, Playlist settings and the keyboard shortcut reference (where available) sit above the playback controls without reducing the space reserved for the picture.
  - For paired events, choose the 360° recording, a windshield recording or the whole event. **Save excerpt** copies a selected interval to Replays while parked. A grid copy can include footage from the previous keyframe. Choosing a single camera requires a compatible recording and re-encodes the selected tile. Download the saved file from Replays.

### SafeKeep backups

SafeKeep can upload fresh, resumable queued clips during healthy Sentry recording, subject to the
existing upload rules and limits. Unconfirmed motion candidates alone do not pause media uploads.
Media waits up to about 10 seconds after event start, while the event remains active; pre-record
flushes, recorder close/finalization, lag, muxer backlog or dropped entries pause uploads until
recovery. While queued work waits on the recorder or an active event, SafeKeep rechecks about
every 5 seconds for the first 2 minutes, then at its normal pace. Short recorder holds keep an
existing upload open for up to 30 seconds before retrying.
Card reads are slowed during recording or active events. Media resumes that need to
re-read confirmed bytes and whole-file uploads (including plain WebDAV) wait until the event ends.
Small metadata remains exempt from event-only holds, not recorder backpressure. Active events
prevent starting a second upload worker. In continuous Sentry, the event-active signal stays true
throughout the park, so healthy fresh resumable uploads may run throughout that period, while
media resumes and whole-file uploads wait for continuous recording to end.

In **SafeKeep → storage destination → Edit → Folder layout**, select **Flat media** to keep
new media uploads directly in `Dashcam`, `Recordings` and `Events`, without date or event
subfolders. Readable and Compact layouts retain their existing defaults. Previously queued
paths and uploaded files are not moved; late sidecars stay beside their clip. Trips and settings
keep their existing readable paths in Flat media mode.

Under **SafeKeep → What & when → Events & saved clips → Include**, turn off **Sentry event thumbnails**
to omit event photos from new uploads to the rule's destinations. The option is on by
default. Sentry videos and timeline metadata are still backed up according to the rule.
Local thumbnails and files already uploaded are not deleted by this setting.

In **SafeKeep → storage destination → Edit**, enable **Videos only** to omit JSON, SRT and
photo sidecars from new media queue entries for that destination, including manual uploads
and backfill. It is off by default. Local files, already queued or uploaded files, and the
separate trip and settings backups are unchanged. Encrypted video uploads remain encrypted.

In the web Events list, select one or more recordings and choose **Add to SafeKeep queue**
to request manual uploads, including the paired windshield videos of grouped events. SafeKeep
must be enabled with storage connected. These requests use the existing manual-upload rules
without authorizing mobile data; the safety limits still apply. The selection stays available
for retry if any request fails.

When SafeKeep is enabled, the web Dashboard shows its status, queued backups and
live transfer progress in a reorderable card. Select its SafeKeep button to open
the full backup page. The card is hidden and stops polling when SafeKeep is off.
Queued backups waiting for connectivity are re-planned when the active network route changes;
local-network destinations still need a reachable local route or VPN. When a destination can't be
reached, SafeKeep waits longer between tries, up to 10 minutes. It tries again at once when the
network changes or when you start an upload yourself. The Dashboard and SafeKeep page
distinguish a connection problem from a generic retry wait. If the storage refuses a
connection, check its address, listening port and firewall from the head unit.
If an SFTP server refuses the login, queued backups stay and SafeKeep tries again after an hour.
A successful connection test starts them sooner. If the login is still refused then, you get a
notification. The Dashboard and SafeKeep page show when the next try is due.

### SafeKeep SMB backups

In SafeKeep, add **SMB / Windows share** and enter the server address, share name, optional folder,
and account credentials. The default port is 445. SMB2/3 requires signing; use a trusted LAN or VPN,
not an Internet-exposed SMB port. SafeKeep can resume interrupted uploads and restore supported backup
files from the share. Optional age encryption protects backup contents independently of SMB signing.
If Save & test fails, the detailed SMB error identifies the failed connection or test step and,
when available, the SMB status or exception type. A Windows share name is the published network
name (for example, `BYD`), not its local drive path (for example, `G:\BYD`).

For SMB, SFTP, WebDAV and S3-compatible storage, open the storage entry's **Edit → Edit server connection**
to change its address, account or folder. Save any other edits first, then re-enter the credentials.
The new connection is tested before replacing the old one, even if uploads are disabled. An SSH host
key or TLS certificate pin is kept only for the same server address and port or URL origin; confirm
any newly presented fingerprint against your server. Pending uploads for enabled, routed storage keep
their local pins and restart at the new destination, while completed upload history is discarded.
Disabling storage still drops its pending queue. Old upload sessions are cleaned up on a best-effort
basis. Backup rules, retention, encryption and custom names stay in place; the default name follows
the new address. Files already uploaded are not deleted. For a password change on the same account and server, use the existing
credentials fields in Edit instead.

### DVR frame rate

In **Settings → Recording → Dashcam**, choose a fixed 15 or 30 FPS for the
OEM DVR, independent of the **Quality** tab's Camera FPS while driving.
Choose **Follow** to track the recording frame rate instead. The Follow note
shows the effective encode rate, which may differ from the requested rate.

### Combined Live View (All + DVR)

On vehicles with an OEM DVR camera configured, the Cameras card in Live View
shows **All + DVR** (view 9). It combines the DVR with the four AVM cameras
when simultaneous camera access has been confirmed. If the chip shows an
information icon, tap it to see why the combined view is unavailable.

On legacy AVMCamera vehicles such as DiLink 3, an unverified result can be
checked by enabling **Test dual-camera support on next boot** in
Diagnostics > Camera probe and saving the OEM dashcam settings. Restart
while parked with ACC confirmed off and reload Live View after the check.
The check is optional and can interrupt recording; it may be deferred if a
camera pipeline is already active or ACC-off cannot be confirmed. If only
single-client support is detected, continue using All Cameras and DVR
separately. Working individual feeds do not establish simultaneous support.

## Remote Access

OverDrive offers four ways to reach the dashboard: locally over LAN, or
remotely through Cloudflared, Zrok, or Tailscale. WireGuard is an additional
private-network tunnel primarily intended for services such as MQTT; publishing
the dashboard over WireGuard is optional and disabled by default.

| Connection | Best suited for | Dashboard access |
|---|---|---|
| LAN | Devices on the same WiFi network | Available at the car's LAN address |
| Cloudflared | Remote access over the internet | Available through the Cloudflare HTTPS tunnel |
| Zrok | Remote access over the internet | Available through the zrok HTTPS share |
| Tailscale | Devices connected to the same tailnet | Available through Tailscale |
| WireGuard | The car reaching services on a private network (such as MQTT) | Off by default; enable dashboard access in WireGuard settings if needed |

When a recording takes more than three seconds to load its metadata, the web player can switch to segmented playback. **Retry** opens the original MP4. Both options use the recording's original bitrate.

### Local Network (LAN)
Access at `http://<car-ip>:8080` when on the same WiFi. Zero setup, fastest streaming.

### Cloudflare Tunnel
Access from anywhere via `https://<random>.trycloudflare.com`. No port forwarding, HTTPS by default. Video streaming can be slow due to Cloudflare limitations.

**Paid version (named tunnel on your own domain):**
Instead of a random `trycloudflare.com` URL, you can run a named tunnel on a domain managed in your Cloudflare account, e.g. `https://car.example.com`.

1. In the [Cloudflare Zero Trust dashboard](https://one.dash.cloudflare.com/), go to **Networks → Tunnels & Mesh → Create a tunnel** and choose **Cloudflared**
2. Copy the tunnel token.
3. Under **Public Hostname**, add your hostname (e.g. `car.example.com`) with service `http://127.0.0.1:8080`
4. In OverDrive: Daemons → Cloudflared settings → enable **Cloudflare Paid Version** → paste the token → save
5. Start the Cloudflared daemon. The URL shown is your configured hostname

### Zrok Tunnel (Recommended)
Free, open-source tunneling with no bandwidth limits at `https://<your-share>.share.zrok.io`. Best for video streaming.

**Quick Zrok setup:**
1. Sign up at [zrok.io](https://zrok.io)
2. Get your invite token from email
3. Enter token in OverDrive settings
4. Done — tunnel URL is auto-generated

### Tailscale Tunnel
Free, with no bandwidth limits. Connect from any device connected to tailscale.

**Quick Tailscale setup:**
1. Sign up at [tailscale.com](https://tailscale.com/)
2. Open tailscale settings in Overdrive
3. Generate a login URL and login
4. Optionally, disable key expiry in tailscale if you would not like to log in every 6 months

#### Tailscale proxy
With tailscale enabled, the tailscale proxy can be enabled from the tailscale settings.
This allows accessing an MQTT server through tailscale without port forwarding.
This can be accessed via the tailscale IP or a subnet that has been advertised on tailscale.

### WireGuard Tunnel
For home networks that already run a WireGuard server (OPNsense, pfSense, Fritz!Box, MikroTik, wg-easy, …). The car dials out to your server, so nothing needs to be reachable on the car side. It is meant for reaching your own services, such as the MQTT broker of Home Assistant. By default the tunnel is outbound-only and the dashboard is not published.

**Setup:**
1. On your router, add a WireGuard peer for the car and export its client config (the `.conf` file or QR code the router offers).
2. In OverDrive: Daemons → WireGuard Tunnel → settings. Paste the config, import the `.conf` from a USB stick (a picture of the QR code works too), or tap **Set up from phone** and open the shown link on your phone to upload the file there.
3. Save. The tunnel starts by itself; the daemon row shows the endpoint once the handshake is done.

Only addresses in `AllowedIPs` go through the tunnel. Everything else, including public MQTT brokers, keeps its normal route (direct, or via sing-box when it runs). With `AllowedIPs = 0.0.0.0/0` all proxied traffic uses the tunnel. If the config sets `DNS =`, host names are asked there first while the tunnel is up, so a broker address like `homeassistant.lan` works.

- `PersistentKeepalive` defaults to 25 seconds when the config leaves it out. Without it, the mobile carrier's NAT drops the mapping and commands from Home Assistant stop reaching the car.
- Saving a new config while the tunnel runs applies it within a few seconds.
- If the Tailscale proxy runs as well, MQTT goes through Tailscale.
- **Dashboard reachable over WireGuard** (settings dialog or WireGuard dashboard page, off by default): serves the dashboard on the car's tunnel address, for example `http://10.8.0.2:8080`, so a device on your home network can open it through the WireGuard server like it would over Tailscale. Requests that arrive this way are treated as remote and must log in; only on-device callers skip the login. Switching it in the car settings restarts the tunnel. The dashboard page saves the preference only; restart WireGuard on the car to apply it. When the running tunnel reports an exposed port, the dashboard page also shows its tunnel URLs, just like the car settings dialog. Every peer that can reach the car's tunnel IP can reach the login page, so limit the car's address to trusted peers in the firewall rules of your WireGuard server (for example allow only your admin devices to reach it) and keep a strong dashboard password.
- The config, including the private key, is readable only by OverDrive's daemon user and is not part of config backups.

## Home Assistant Integration

OverDrive can publish your vehicle's live telemetry to [Home Assistant](https://www.home-assistant.io/) over MQTT **and** let Home Assistant send commands back to the car (climate, windows, seats, charge limit, and more). Entities appear in Home Assistant automatically — **no YAML editing required**.

> **Everything is local.** Commands are sent straight to the car's own software (the BYD SDK on the head unit). They **never** go through the BYD cloud. Your data and controls stay between your car and your Home Assistant.

### What you get

- **Sensors (read-only):** battery %, range, speed, location (as a device tracker on your HA map), tyre pressures, cabin/battery temperature, charging state, doors/windows status, and more.
- **Controls (optional, off by default):** climate on/off + temperature + fan, windows, tailgate, sunroof/sunshade, seat heating/ventilation, daytime running lights, charge limit, child lock, wireless phone charger, and assorted car settings.

### Before you start — what you need

1. A running **MQTT broker**. If you use the [Mosquitto add-on](https://github.com/home-assistant/addons/tree/master/mosquitto) in Home Assistant, you already have one.
2. The **MQTT integration** enabled in Home Assistant (Settings → Devices & Services → Add Integration → MQTT).
3. Your broker's **address and port** (default port is `1883`, or `8883` for TLS), and a **username/password** if your broker requires one.
4. Your car and Home Assistant able to reach each other on the network. If they're not on the same LAN, enable the **Tailscale proxy** (see [Tailscale proxy](#tailscale-proxy) above) or the [WireGuard Tunnel](#wireguard-tunnel) so the car can reach your broker without port forwarding.

### Step 1 — Add the connection in OverDrive

Open OverDrive → **MQTT** (sidebar or app drawer) → **Add Connection**, then fill in:

| Field | What to enter |
|---|---|
| **Connection Name** | Anything, e.g. `Home Assistant` |
| **Broker URL** | Your broker's host, e.g. `192.168.1.10`. For TLS or WebSocket, add a protocol prefix — see [Broker URL formats](#broker-url-formats) |
| **Port** | `1883` (plain) or `8883` (TLS). Ignored if the Broker URL already contains a port |
| **Username / Password** | Only if your broker requires login (leave blank otherwise) |
| **Topic** | Leave the default `overdrive/vehicle/telemetry` unless you have a reason to change it |

> **Self-signed / Mosquitto TLS certificate?** Enable the **trust self-signed certificates** option on the connection so OverDrive accepts your broker's cert.

#### Broker URL formats

The protocol comes from the prefix on the **Broker URL**. Without a prefix, OverDrive always connects with plain, unencrypted MQTT (`tcp://`), even on port `8883`.

| Protocol | Prefix | Typical port |
|---|---|---|
| Plain MQTT | none, or `tcp://` | `1883` |
| MQTT over TLS | `ssl://` | `8883` |
| MQTT over WebSocket | `ws://` | depends on broker |
| MQTT over secure WebSocket | `wss://` | `443` or `8884` |

Only these four prefixes work. `mqtt://`, `mqtts://`, `http://` and `https://` aren't recognised.

How the Broker URL and **Port** field combine:

| Broker URL | Port field | Connects to |
|---|---|---|
| `192.168.1.10` | `1883` | `tcp://192.168.1.10:1883` |
| `ssl://broker.example.com` | `8883` | `ssl://broker.example.com:8883` |
| `ssl://broker.example.com:8883` | anything | `ssl://broker.example.com:8883` (Port field ignored) |
| `wss://broker.example.com:8884/mqtt` | anything | `wss://broker.example.com:8884/mqtt` (Port field ignored) |

Rules:

- **To use a TLS port, add `ssl://` or `wss://`.** A bare host with port `8883` connects as `tcp://host:8883`, sending plain MQTT to a TLS port. The broker drops it, and the connection fails with `reason=32109` / `EOFException`.
- **A port in a bare host doesn't work.** `broker.example.com:8883` becomes `tcp://broker.example.com:8883:1883`. Put the port in the Port field, or add a prefix and keep the port in the URL.
- **A WebSocket path needs the port in the URL.** Write `wss://host:8884/mqtt`. Without the port, `wss://host/mqtt` gets the Port field appended after the path (`wss://host/mqtt:8884`), which is invalid.
- **A trailing slash is removed**, so `ssl://broker.example.com/` works the same as `ssl://broker.example.com`.

Examples:

| Broker | Broker URL | Port |
|---|---|---|
| Home Assistant Mosquitto, plain | `192.168.1.10` | `1883` |
| Home Assistant Mosquitto, TLS (turn on *trust self-signed certificates*) | `ssl://192.168.1.10` | `8883` |
| HiveMQ Cloud, TLS | `ssl://<cluster-id>.s1.eu.hivemq.cloud:8883` | (ignored) |
| HiveMQ Cloud, secure WebSocket | `wss://<cluster-id>.s1.eu.hivemq.cloud:8884/mqtt` | (ignored) |

For HiveMQ Cloud, use the credentials from the cluster's **Access Management** page, not your HiveMQ console login, and leave *trust self-signed certificates* off.

### Step 2 — Turn on Home Assistant discovery

1. Switch on **Home Assistant discovery**.
2. Leave **Discovery prefix** as `homeassistant` (this matches Home Assistant's default — only change it if you customised yours).
3. Save. Within a few seconds a new **OverDrive** device appears in Home Assistant under Settings → Devices & Services → MQTT, with all the sensors already populated.

That's it for read-only telemetry. ✅

### Step 3 — Enable controls (optional)

By default OverDrive only *publishes* data — it ignores any command. To let Home Assistant actually control the car:

1. On the same MQTT connection, turn on **Allow vehicle control** (this option only appears once Home Assistant discovery is enabled).
2. Save. The controllable entities (climate, windows, seats, charge limit, …) now show up on the OverDrive device in Home Assistant, and you can operate them from any dashboard, automation, or voice assistant.

> ⚠️ **Safety:** "Allow vehicle control" is **off by default** and is a real control path to your car. Some actions move physical parts (windows, tailgate, sunroof). Only enable it on a broker you trust, behind a username/password, and ideally on a private network or your Tailscale tailnet.

### Using the controls

Once discovery + control are on, the entities are standard Home Assistant entities — drag them onto a dashboard, call them from automations, or ask your voice assistant. No topic juggling needed.

#### Advanced: sending commands manually

Under the hood every control listens on `<topic>/<key>/set` (where `<topic>` is the connection's Topic from Step 1, default `overdrive/vehicle/telemetry`). Handy for testing with `mosquitto_pub` or for templated automations:

```bash
# Climate: turn on, set 21 °C, fan speed 3
mosquitto_pub -t 'overdrive/vehicle/telemetry/climate/mode/set'        -m 'auto'
mosquitto_pub -t 'overdrive/vehicle/telemetry/climate/temperature/set' -m '21'
mosquitto_pub -t 'overdrive/vehicle/telemetry/climate/fan_mode/set'    -m '3'

# Vent the cabin / open windows
mosquitto_pub -t 'overdrive/vehicle/telemetry/windows_all/set' -m 'OPEN'   # or CLOSE / STOP

# Charge limit: enable and cap at 80 %
mosquitto_pub -t 'overdrive/vehicle/telemetry/charge_cap_enabled/set' -m '1'
mosquitto_pub -t 'overdrive/vehicle/telemetry/charge_cap_percent/set' -m '80'

# Daytime running lights on
mosquitto_pub -t 'overdrive/vehicle/telemetry/drl/set' -m 'on'
```

Full list of controllable entities and their accepted payloads:

| Control | Key | Payloads |
|---|---|---|
| Climate mode | `climate/mode` | `off`, `auto` |
| Climate temperature | `climate/temperature` | `17`–`33` (°C) |
| Climate fan | `climate/fan_mode` | `0`–`7` |
| Windows | `windows_all` | `OPEN`, `CLOSE`, `STOP` |
| Tailgate | `tailgate` | `OPEN`, `CLOSE`, `STOP` |
| Sunroof | `sunroof` | `OPEN`, `CLOSE`, `STOP` |
| Sunshade | `sunshade` | `OPEN`, `CLOSE`, `STOP` |
| Driver / passenger seat heating | `seat_heat_driver`, `seat_heat_passenger` | `off`, `low`, `medium`, `high` |
| Driver / passenger seat ventilation | `seat_vent_driver`, `seat_vent_passenger` | `off`, `low`, `medium`, `high` |
| Recall driver seat memory | `seat_memory_driver` | `PRESS` |
| Daytime running lights | `drl` | `on` / `off` (or `1` / `0`) |
| Speed-limit warning | `adas_slw` | `on` / `off` |
| Charge limit on/off | `charge_cap_enabled` | `1` / `0` |
| Charge limit % | `charge_cap_percent` | `50`–`100` (step 5) |
| Child lock | `child_lock` | `1` / `0` |
| Phone wireless charger | `wireless_charging` | `1` / `0` |
| Car settings | `setting_<name>` | depends on setting (on/off, a number, or a fixed list) |

### Troubleshooting

- **No OverDrive device in Home Assistant?** Check the MQTT connection shows **Connected** in OverDrive, confirm the **Discovery prefix** matches HA's (default `homeassistant`), and make sure the HA MQTT integration points at the *same* broker.
- **Sensors show but controls are missing?** "Allow vehicle control" isn't enabled — see Step 3 (it only appears after discovery is on).
- **A command does nothing?** The car must be awake/accessible to the head-unit SDK for that action. OverDrive optimistically updates the entity, then the next telemetry refresh reconciles the true state.
- **Broker on a different network?** Enable the [Tailscale proxy](#tailscale-proxy) or the [WireGuard Tunnel](#wireguard-tunnel) so the car can reach it without port forwarding.
- **`Connect failed (reason=32109)` with `EOFException`?** The broker closed the connection before answering. This usually means plain MQTT is going to a TLS port. Add `ssl://` (or `wss://`) to the Broker URL — see [Broker URL formats](#broker-url-formats).

## Tech Specs

| Category | Detail |
|---|---|
| Resolution | Up to 2560×1920 |
| Codec | H.264 / H.265 (HEVC) |
| Bitrate | 2–12 Mbps (configurable) |
| FPS | 15–30 fps |
| CPU Usage | <28% (optimized) |
| Memory | ~150MB |
| Streaming Latency | <100ms |
| Boot Time | <3 seconds |
| AI Detection | Hardware accelerated, real-time (vehicles, people, objects) |
| Tested On | BYD Seal (Global) |
| Platform | DiLink v3 |
| Android | 10+ (API 29+) |
| Architecture | arm64-v8a |

> Should work on all BYD vehicles with DiLink v3 and panoramic camera system.

## Building from Source

```bash
git clone https://github.com/yash-srivastava/Overdrive-release.git
```

Set up signing by exporting these environment variables before building:

```bash
export KEYSTORE_FILE=/path/to/your/release.jks
export KEYSTORE_PASSWORD=your_password
export KEY_PASSWORD=your_key_password
export KEY_ALIAS=your_alias
```

Then build with Gradle:

```bash
./gradlew assembleRelease
```

### What this repository doesn't include

Official builds add a small private overlay to this tree. It holds:

- **Custom Layouts**: the full-cluster driver-display layouts, the Dashboard Builder and the cluster
  carrier. Source builds use the no-op stand-ins in `app/src/oss/`. The Custom Layouts page and the
  Dashboard Builder say they're part of the official build, and nothing else changes.
- **DiLink 5 parked keep-alive transport**: shipped here as the prebuilt
  `app/src/oss/jniLibs/arm64-v8a/libodpark.so`.
- **Official signing key and service app IDs** (SafeKeep sign-in, log upload). Source builds
  leave these empty, and SafeKeep asks for your own app registration.

Everything else is in this repository, including the blind-spot lens projection (`app/src/main/cpp/od/`).
A **release** build signed with a key other than the official one renders the blind-spot card black.
Debug builds skip that check, so `./gradlew assembleDebug` works from a clean clone.

### Verifying an official APK

Official APKs are always signed with the same certificate:

```bash
apksigner verify --print-certs overdrive-release-*.apk
# Signer #1 certificate SHA-256 digest: c4469339686b54b0696e62764586213e06b542cb23fc7e8bc249046b8fd410e5
```

Any other digest means the APK isn't an official build. From v65.1, every release also lists the APK's
SHA-256 in `SHA256SUMS`, plus a `release-manifest.json` with the public source commit it was built from.
The same commit is recorded inside the APK (`BuildConfig.SOURCE_SHA`).
Building that commit yourself gives a different APK, because it lacks the private overlay and the official key.

## VLESS Proxy Setup (Optional)

The ISP blocklist bypass feature uses a VLESS Reality proxy. The app ships with placeholder credentials — you need to supply your own.

1. Edit `app/src/main/cpp/secrets/secrets.json` and fill in your VLESS server details:
   ```json
   "proxy": {
     "PROXY_SERVER_IP": "your.server.ip",
     "PROXY_SERVER_PORT": "443",
     "PROXY_UUID": "your-uuid-here",
     "PROXY_SHORT_ID": "your-short-id",
     "PROXY_PUBLIC_KEY": "your-public-key",
     "PROXY_SNI": "google.com"
   }
   ```

2. Encrypt each value using the helper script:
   ```bash
   pip install pycryptodome
   python3 generate_safe_enc.py "your.server.ip"
   ```

3. Replace the corresponding `Safe.s("...")` values in `app/src/main/java/com/overdrive/app/daemon/GlobalProxyDaemon.java` (lines 71–79).

4. Rebuild the app.

If you don't need the proxy feature, you can skip this — the app works fine without it.

## Zrok Token Setup (Optional)

If you want to use Zrok tunneling for remote access, you need your own Zrok invite token:

1. Sign up at [zrok.io](https://zrok.io) and get your invite token from email
2. Enter the token in the app: Daemons → Zrok settings
3. If building from source, also replace `YOUR_ZROK_TOKEN` in `app/src/main/java/com/overdrive/app/daemon/telegram/DaemonCommandHandler.java` with your token (this is only used for the Telegram bot's `/tunnel zrok` command)

## Privacy

- 100% local storage — all recordings saved on device
- No account required
- No cloud upload — remote viewing is direct via tunnels
- Open source — audit the code yourself

## Debug mode

Debug mode is off by default and stays off after restart. While parked, open **Settings → Privacy & data → Diagnostics**
(**Data** in portrait), select a level and turn it on. The **DEBUG** badge indicates local recording.
Switch it off to save. Under **Export session as ZIP**, use **Metrics** for relative times and selected counters.
Choose **Full ZIP** for incident history, stacks and lifecycle events. Check for dropped rows and gaps in `summary.json` before drawing conclusions. Review the file before sharing.

## Translations

OverDrive speaks 20 languages, all translated by drivers like you. Translating now works with one simple spreadsheet per language: no account, no coding.

### How to help

1. **Download your language** from the table below.
2. **Open it** in Excel, Google Sheets, LibreOffice or Numbers.
3. **Fill in the yellow cells** in the *translation* column. Untranslated lines are at the top. You can also correct any existing translation. Do as much or as little as you like.
4. **Send it back:** open a [Translation update](https://github.com/yash-srivastava/Overdrive-release/issues/new?template=translation.yml) and drag your file in, or share it with us on [Discord](https://discord.gg/PZutk9fg4h).

Every line is checked before it ships (placeholders like `{name}` and `%s`, brand names, formatting), so a mistake can't break the app. Your translations go out with the next update.

**Spotted one wrong word?** Use the same [Translation update](https://github.com/yash-srivastava/Overdrive-release/issues/new?template=translation.yml) form: tell us where you saw it and what it should say. No sheet needed.

**Missing your language?** Open an issue and we'll set it up.

| Language | Translated | Sheet |
|---|---|---|
| العربية (Arabic) | 56% | [OverDrive-ar.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-ar.xlsx) |
| 简体中文 (Chinese, Simplified) | 87% | [OverDrive-zh-CN.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-zh-CN.xlsx) |
| 繁體中文 (Chinese, Traditional) | 85% | [OverDrive-zh-TW.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-zh-TW.xlsx) |
| Čeština (Czech) | 25% | [OverDrive-cs.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-cs.xlsx) |
| Nederlands (Dutch) | 61% | [OverDrive-nl.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-nl.xlsx) |
| Français (French) | 82% | [OverDrive-fr.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-fr.xlsx) |
| Deutsch (German) | 84% | [OverDrive-de.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-de.xlsx) |
| עברית (Hebrew) | 86% | [OverDrive-he.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-he.xlsx) |
| हिन्दी (Hindi) | 32% | [OverDrive-hi.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-hi.xlsx) |
| Italiano (Italian) | 92% | [OverDrive-it.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-it.xlsx) |
| 日本語 (Japanese) | 32% | [OverDrive-ja.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-ja.xlsx) |
| 한국어 (Korean) | 99% | [OverDrive-ko.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-ko.xlsx) |
| Norsk bokmål (Norwegian) | 32% | [OverDrive-nb.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-nb.xlsx) |
| Português (Portuguese, Brazil) | 79% | [OverDrive-pt-BR.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-pt-BR.xlsx) |
| Русский (Russian) | 96% | [OverDrive-ru.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-ru.xlsx) |
| Español (Spanish) | 89% | [OverDrive-es.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-es.xlsx) |
| ไทย (Thai) | 88% | [OverDrive-th.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-th.xlsx) |
| Türkçe (Turkish) | 42% | [OverDrive-tr.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-tr.xlsx) |
| Tiếng Việt (Vietnamese) | 62% | [OverDrive-vi.xlsx](https://github.com/yash-srivastava/Overdrive-release/releases/download/translations/OverDrive-vi.xlsx) |

Developers can still send pull requests on the language files: `app/src/main/assets/web/i18n/<lang>.json`, `app/src/main/assets/server-i18n/<lang>.json` and `app/src/main/res/values-<lang>/`.

## Community

- [Discord Server](https://discord.gg/PZutk9fg4h)
- [Report Issues](https://github.com/yash-srivastava/Overdrive-release/issues)
- [Help translate](#translations)

## Acknowledgments

- **Native Bangcle Crypto Engine** — Full Java port of BYD's proprietary white-box AES encryption, based on the reverse engineering work by [Niek/BYD-re](https://github.com/Niek/BYD-re) and [jkaberg/pyBYD](https://github.com/jkaberg/pyBYD). Zero new dependencies — uses the existing OkHttp stack and Java crypto libraries.
- **3D BYD Vehicle Models** — Vehicle Control page uses base models from [ddiaz-design's BYD collection on Sketchfab](https://sketchfab.com/ddiaz-design/collections/byd-base-models-5bf92ab5f2be4ff6be5c3ac49f7099f3).
- **BYD Dashcast** — Overdrive projection to instrument cluster uses some vetted techinques of [BYD-Dashcast](https://github.com/Kiroha/byd-dashcast), a fantastic open-source project for application projection.

## Changelog

The latest releases in full, then earlier highlights. APKs and per-release notes are on
[GitHub Releases](https://github.com/yash-srivastava/Overdrive-release/releases).

### v75.0: Stuck SD Cards That Come Back, 12 V Battery Protection, Camp Mode & 30+ Improvements

#### 🚗 OverDrive Core

- **Stuck SD card (DiLink 3)** — When the SD card stops responding, OverDrive now brings it back by itself once the car is parked, without a restart: the dark screen sleeps for about ten seconds, and that restarts the card reader. While you drive, it tells you so. If that doesn't work in your car, a new option on the Storage page restarts the head unit instead, once the car has been off for ten minutes and at most once a day. It is off by default, and Sentry and remote access are gone for about two minutes.
- **12 V battery (DiLink 3 and 4)** — When the 12 V battery is nearly empty while parked, OverDrive now stops Sentry, tells you and lets the car sleep, so it can still start. Sentry is back after your next drive. It knows lithium batteries, which are nearly empty at a voltage where a lead one is still full. Setting "Low-battery cutoff" to Off switches this off too.
- **Camp mode** — New card on Vehicle Control, under Charging, for cars with V2L. While you run things off the car, it switches off the lights, and if you like the screen or the climate. The lights and the screen come back when the car comes on or leaves Park. It can also keep V2L going past the car's five-hour timer, down to a battery level you set. Off by default.
- **OverDrive Map in tunnels** — While you navigate, the map now goes on along your route when GPS is lost, at the car's own speed. Rough positions in and behind a tunnel no longer make it jump or ask for a new route. The position marker is paler meanwhile.
- **Turns on the windshield (DiLink 5)** — OverDrive can show the next turn, its distance and the road name on the windshield HUD. Off by default; the switch is in Projection tools. Turns from Google Maps now show in any language, on the windshield and on the driver display, and also from Maps' automotive edition. For that, OverDrive needs notification access. On cars without Android's screen for it, such as the Sealion 7, the button in Projection tools now turns it on after asking you.
- **Storage on one page (new interface)** — One line says where your videos go and how much is free, and a bar shows what fills the card. Below it: one choice for the place, one for the size and the switch for old BYD dashcam videos. OverDrive asks before anything can be deleted.
- **Trips on one page (new interface)** — The last trip with its map, the totals of 7 or 30 days, and one line per trip with distance, time, consumption and cost. Each figure says when something is missing. A switch brings back the charts and driving stats.
- **Trips: the trip under way** — While you drive, the Trips page shows the current trip: distance, time, energy and cost so far.
- **Trips: fuel fills for hybrids** — Log what you filled up and what you paid, in Trips, Settings. Trips after a fill are costed at that price until the next one.
- **Trips: right averages and costs** — The average, and the cost per km, now cover only the distance whose electricity use is known. Before, trips without an energy figure and hybrid trips with the engine on made it look too low. Trips recorded before you set an electricity rate now count in the period's cost too, and changing the distance unit no longer brings an old rate back.
- **Walk-away lock on DiLink 5** — The car now also locks when it restarts its Bluetooth right after you switch it off, which used to make OverDrive forget the phone. If a disconnect only counts after weak signals, a short jump of the signal, or a phone that drops just before Away, no longer stops the lock. In the new interface, the Proximity page also says when your car can't lock or unlock because parked keep-alive is off, and offers to turn it on.
- **Unlock (DiLink 3 and 4)** — OverDrive now watches the driver's door itself, so it says "unlocked" when the door really opened, even if BYD's answer never came. If only BYD's cloud could open the car twice in a row, the cloud goes first from then on. A Lock you tap in the meantime always wins.
- **Flash and horn while parked** — Deterrents, and the flash and horn buttons, now wake the car first. A parked car often ignored them, although OverDrive reported success. The events timeline marks a deterrent only when it went through.
- **Sentry screen warning** — If something else in the car keeps switching the screen off while the warning shows, OverDrive now lights it again at once. It used to take up to five seconds, so the warning only flashed.
- **Dark centre screen** — On some Android 13 head units, such as the Atto 3 Evo's, the centre screen could stay dark at the first switch-on after a restart while parked. OverDrive now switches it off and on once while in P. You may see it go dark twice for half a second.
- **Rejoin saved Wi-Fi while parked** — New option on the Sentry page for Android 11 and up: a parked car looks for your saved networks, so it gets back online. Off by default: some cars can't be unlocked from the app while they are on Wi-Fi.
- **GPS position in the video file** — Saving the exact position inside the video is now its own switch, next to Place Tagging on the Recording and Sentry pages. Photo and map apps can show it, and so can anyone you send the video to. Your current choice stays; on a new install it is off.
- **Older clips move to the SD card** — If you picked the SD card, clips that are still in internal storage now move there by themselves, a few at a time while nothing is being recorded. Only when the card has plenty of room, because a full card deletes its oldest clips first. And a card or USB drive that reads as empty for a moment no longer lowers the size limit you set.
- **SafeKeep** — Uploads to a NAS (SMB) work again; they failed before they even reached it. Movement that didn't turn into a recording, such as a swaying tree, no longer pauses uploads.
- **Hands-free voice: several things at once (Gemini)** — Say "turn on both seat heaters" and OverDrive does both. Up to four commands run in the order you said them. If you speak over it ("no, stop"), the ones that haven't started are dropped.
- **Automations** — Triggers, conditions and actions now have a search button next to the list. A new action turns parked keep-alive on or off on DiLink 5, for example off when you park at home.
- **Honest answers** — If the car ignores a change to blind spot, emergency braking, traffic signs, lane assist or brake feel, OverDrive now says it failed instead of reporting success. Seat Positions no longer says "Not in Park" when the car is parked but can't report its seat position.
- **Projection: uninstalled apps** — If you uninstall the app that is on the driver display, the car's own display now comes back by itself, and OverDrive no longer tries to start that app when you switch the car on.
- **Trips in a browser** — Back to Trips, Previous and Next stay in view while you scroll an opened trip. The tabs used to cover them.
- **Smaller things** — Screenshot privacy mode also covers the trip maps and the safe zone map. A Service Mode visit can also pause OverDrive's rear-camera picture in reverse. With "Mark skipped clips watched at the end" on, playing the list to its end also marks the kinds of clips you skip. About shows the vehicle model you chose.

##### 🏡 Home Assistant

- **No more old values** — Sentry Armed now shows as unavailable while the car is offline, instead of staying on. Charging Progress is cleared when a charge ends, instead of staying at 99%.
- **Why a charge ended** — The "Charging stopped" event now says why: finished, terminated, timed out, scheduled or a fault. An automation can tell a finished charge from one that was cut short.
- **After a command** — If the car ignores or undoes a change you made from Home Assistant, the real setting is back within about a minute.

#### 🏠 OverDrive Launcher

- **Sound: Loudness** — A new slider next to Bass, Middle and Treble plays everything up to 6 dB louder, with any preset. How much of that you get depends on the car's amplifier, and OverDrive tells you when there is no more.
- **Lights in the bar** — A new key for the bar opens Off, Auto, Position lamp, Dipped beam, Rear fog lamp and Daytime running light, like BYD's own panel. Hold any icon in the bar to open Bar & dock, then tap Lights under Shortcuts. Off only works while parked.
- **Edit mode: Android Auto and CarPlay** — The app list for the home screen now offers both, and gives them a tile that is wide enough.

##### 🎛️ Custom Layouts

- **After a restart (DiLink 3)** — If the cluster isn't ready yet when the head unit starts, your dashboard now keeps trying for the first five minutes. It used to give up after a few seconds and stay on the car's own gauges.
- **Right cluster size** — Until you pick a cluster size, OverDrive goes by the one the car reports and shows it. A size you pick now applies at once, not only after the cluster was opened and closed again. Placing the blind-spot card no longer saves a size nobody picked, which could make the car's own cluster too small.
- **Auto theme** — Light and dark now change together with the head unit's day and night mode, once OverDrive has seen it switch. Around sunrise it used to turn light too early.

#### 🙏 Thanks

Thanks to [centavodev](https://github.com/centavodev) for the automation search and the Seat Positions fix, [shauneccles](https://github.com/shauneccles) for the Home Assistant and driver-assist work, [Obegg](https://github.com/Obegg) for the SafeKeep fix, the separate GPS switch, moving older clips to the SD card, marking skipped clips, the projection fix, the rear view pause in Service Mode, the idea behind the SD card repair and the vehicle model in About, [phantasma2983](https://github.com/phantasma2983) and [JSanchezFDZ](https://github.com/JSanchezFDZ) for the walk-away lock, [K02ncha1K0](https://github.com/K02ncha1K0) for the turns on the windshield and from Google Maps in any language, the notification access and SafeKeep over SMB, [paalkr](https://github.com/paalkr) for several voice commands in one sentence, [Kiroha](https://github.com/Kiroha) for the new Storage and Trips pages, the Proximity note and the Trips fixes, and with [andymnc](https://github.com/andymnc) for tracking down the stuck SD card, [Mackess1](https://github.com/Mackess1) for the keep-alive action and the unlock work, and [aotearoait](https://github.com/aotearoait) for camp mode, the fuel fills, the trip under way and the parked Wi-Fi option.

### v74.3: Alerts & Buttons for Home Assistant, Recordings Back on the Card & a Freeze Fix for DiLink 4

#### 🚗 OverDrive Core

- **Recordings go back to the card** — When the SD card isn't available, OverDrive saves to internal storage. Those recordings, replays and Proximity Guard clips now move to the card by themselves once it works again and nothing is being recorded, as Sentry clips already did.
- **ABRP: more accurate consumption** — ABRP now also gets the energy your car recovers while braking. Until now it counted as zero, so consumption looked too high.

##### 🏡 Home Assistant

- **Alerts as events** — OverDrive's alerts can now start Home Assistant automations: Sentry, charging, doors, tyres and more, as five event entities. Turn on "Send alerts as events" in MQTT. Off by default.
- **Remote buttons** — Lock the car, find it, flash the lights or turn Sentry on from Home Assistant. There is no unlock and no Sentry off, because those have to ask for your Face ID or fingerprint. Needs "Allow vehicle control".
- **Sentry sensors** — Home Assistant now shows whether Sentry is switched on and whether it is armed right now.
- **Steady charging sensors** — "Charging" and "Charge Power" no longer drop out for a few seconds in the middle of a charge, which could start a "charging finished" automation by mistake. The same goes for ABRP.
- **Charging Progress** — It now follows the charge. It used to stay at the first value.
- **Controls that go away** — When you turn off "Allow vehicle control", the switches and buttons now also disappear from Home Assistant. They come back when you turn it on again.

#### 🏠 OverDrive Launcher

- **Apps in panes no longer freeze the head unit** — On some DiLink 4 head units in China, the whole screen froze as soon as an app opened in a pane or in the floating window. OverDrive now draws those apps in another way there, by itself. The home and cluster layouts are covered too.
- **An app that stayed a still picture** — On Android 12 head units, an app in a pane could stop moving after another app had covered the home for a moment. It moves again now.
- **Sound: Tune on more cars** — Tune now also works on cars whose BYD amplifier has five sliders, such as some Dolphins. Before, it stopped with "This car doesn't let OverDrive hear what its speakers play".

#### 🙏 Thanks

Thanks to [shauneccles](https://github.com/shauneccles) for the Home Assistant and ABRP work and [Obegg](https://github.com/Obegg) for moving recordings back to the card.

### v74.2: Maintenance Reminders, Safe Zones up to 5 km & Your Car's Real States in Home Assistant

#### 🎛️ Custom Layouts

- **Find edges automatically** — Cutting off the black bars around a map app works again. It could stop the map before, and it gave up after a few App DPI changes.
- **Several apps on the cluster (DiLink 3)** — On some cars with Android 10, no layout with several apps could start. They start now, and "Stop Cluster Cast" takes a layout off too.

#### 🚗 OverDrive Core

- **Maintenance reminders** — Add engine oil, tyre rotation, the yearly inspection or anything else with a distance, a number of months, or both. OverDrive shows what is due and tells you once when it is time. Open Maintenance from the menu, in the car or in the browser.
- **Safe zones up to 5 km** — A safe zone can now cover a whole town. Where zones overlap, the smallest one counts, so Home still works inside it.
- **Failing SD card found sooner** — If the SD card or USB drive stops taking data in the middle of a Sentry or Proximity Guard clip, OverDrive notices right away and saves the next clips to internal storage.
- **Watched clips stay watched** — Clips on an SD card or USB drive no longer turn unwatched after the head unit restarts.
- **More to pause in Service Mode** — For a dealer visit you can now also pause the dashcam while driving, deterrence, the voice assistant, cabin audio, navigation, app updates, hotspot auto-start and more. Nothing extra is paused unless you pick it.
- **When ADB is closed** — Some head units, such as the 2026 Seal's, close the ADB port OverDrive needs. It now tries to bring its services back over Android's wireless debugging. While automatic restore is on, Android also stops forgetting allowed ADB keys after a week.
- **Installing by hand (DiLink 3)** — After you install an update yourself, the old version's background services could keep running until the head unit restarted. Opening OverDrive now restarts them once, while the car is parked.
- **Charging times over a day** — A slow charge that takes more than 23 hours now shows its time left too. It was blank before.
- **Newer Tailscale** — The built-in Tailscale is now 1.106.7, with its latest security fixes.
- **Telegram in your language** — Some alerts never arrived when the app was set to Norwegian, German, Japanese or Arabic, and some messages showed codes like ":Warnung:" or named commands that don't exist. The bot's texts are repaired, in Italian too. If Telegram still refuses a message because of its formatting, OverDrive sends it again as plain text.
- **Telegram /events** — With "Split large videos" on, the list no longer warns about clips over 50 MB.
- **Automations** — The action for cluster layouts, dashboards and Sound is now called "OverDrive Feature (Layout & Sound)", so it is easier to find.

##### 🏡 Home Assistant

- **Real states** — Emergency braking, blind spot, lane assist, ESP, regen, steering feel and 17 more driver-assist and comfort settings now show what the car reports, instead of "unknown". So do the windows, sunroof, sunshade, and seat heating and ventilation. The driver-assist and comfort settings aren't read on DiLink 5 yet.
- **25 more car settings** — Set the AC charging current limit, for example to charge slower while the house needs the power. Also intelligent high beam, lane alert mode, what key fob and door button holds do with the windows, auto lock, the charging port's anti-theft lock, headlight delay, auto wiper, mirror tilt, tailgate height, the head-up display and more. Only those your car has appear. Not on DiLink 5 yet.
- **Clearer sensors** — One sensor for each door, the hood and the trunk, and "Charging Time Left" in minutes. A value the car no longer reports becomes "unknown" instead of staying at the last one. "Usable Capacity" is now called "Battery Energy Remaining", because that is what it shows.
- **Rear A/C** — On and Off of "Rear AC" were swapped. They are right now, so check your automations.

#### 🏠 OverDrive Launcher

- **Your layout after a restart** — While OverDrive starts, the home shows your Park layout, not the Drive one from the last trip. A layout you just changed is still there after a power cut, and large Widget Builder widgets stay in place.
- **Rear A/C** — On cars with a rear air conditioner, such as the BYD M6, the climate panel now has a row for it: on and off, the fan speed and Rear Lock.
- **Trip widget** — The home's "Last trip" widget is now called "Trip". It says how the consumption compares with your car's usual one, for example "Heavy", and what the trip cost. Make it at least 3×2 to see everything.

#### 🙏 Thanks

Thanks to [shauneccles](https://github.com/shauneccles) for all the Home Assistant work, the charging times and finding the leftover services after a manual install, [centavodev](https://github.com/centavodev) for the maintenance reminders and the larger safe zones, [paalkr](https://github.com/paalkr) for the cluster layout fixes, [Obegg](https://github.com/Obegg) for the SD card check, the watched clips fix and the new Service Mode pauses, and [urfankhaliq](https://github.com/urfankhaliq) for the tidier /events list.

### v74.1: Cluster Layouts That Switch by Themselves, Range at Your Driving & Calls That Stay on Your Phone

#### 🎛️ Custom Layouts

- **Layouts that switch by themselves** — Automations, steering-wheel keys and launcher shortcuts can now show any cluster layout or one of your own dashboards, and turn Custom Layouts on or off. For example: Navigator when a route starts, Horizon when it ends.
- **App DPI for map apps** — Choose how large a map app draws on the cluster. A lower number shows more of the map, a higher one makes text and buttons bigger.
- **DiLink 3** — The live copy of the cluster's map app works on the centre screen again, so you can use the map from there.

#### 🚗 OverDrive Core

- **Calls stay on your phone** — With "Keep calls and music on the phone while parked" on, walking up to the parked car no longer takes the call from your earbuds. Calls come back to the car when it powers on. Experimental, off by default.
- **Route guidance in automations** — Automations can react when a route starts and when it ends, on the OverDrive map or in Google Maps or Waze on the head unit.
- **Operating Mode in automations** — When an automation switches to "On Only" after you switch the car off, the head unit can now go to sleep. Until now it stayed awake until the next drive.
- **Casting on Android 12 and 13** — Stopping a cast no longer keeps other apps from opening or closing.
- **Seal D50F** — A new switch in the Projection settings tries casting to this cluster. Experimental, off by default: with some car software the picture shows through, with other versions nothing appears.
- **Tyre temperatures** — They keep updating after the car was parked. On some DiLink 3 cars the old values stayed until the app restarted.
- **Passenger seatbelt** — If the belt signal flickers over an empty seat, automations no longer fire again and again.
- **Assistant** — Hands-free web search also works with your own SearXNG server, no key needed. Off by default.
- **MQTT over Tailscale** — A broker in your Tailscale network no longer waits for WireGuard, and the MQTT page tells you when the Tailscale proxy has to be switched on.
- **Steering-wheel keys** — Automations show names such as Next track or Volume up instead of internal ids.
- **SafeKeep** — When an SFTP server refuses the login, uploads try again by themselves after an hour. If it still refuses, you get a notification.
- **About page in the browser** — Turn on Screenshot privacy mode there too, and choose how much is logged. Shared logs no longer contain your phone's name.
- **Thai and Korean** — About 6,000 more texts are translated, and the wording is clearer.

#### 🏠 OverDrive Launcher

- **Range at your driving** — The top strip can show the range OverDrive learned from your trips instead of the car's own figure. Turn it on in Customise → Top strip. Off by default.

#### 🙏 Thanks

Thanks to [Obegg](https://github.com/Obegg) for the seatbelt, tyre temperature, SafeKeep and log fixes and the screenshot switch, [K02ncha1K0](https://github.com/K02ncha1K0) for web search with SearXNG and the Thai translation, [kimrui9095-sketch](https://github.com/kimrui9095-sketch) for the Korean translation, [paalkr](https://github.com/paalkr) for the steering-wheel key names and a car test, and [centavodev](https://github.com/centavodev) for three rounds of call tests in the car.

### v74.0: Sound, the New Equalizer for Your Car, Web Search by Voice & 15+ Improvements

#### 🎚️ Sound: The Equalizer for Your Car

Your music, the way you like it. Set it once and it stays, drive after drive. You'll find it in the OverDrive Launcher, and it's off until you turn it on.

- **Draw your sound** — Drag the curve and hear the change while you move. Or keep it simple with Bass, Middle and Treble.
- **One tap, done** — Pick Bass, Deep bass, Warm, Lively, Voices, Bright or Soft, and save your own next to them.
- **The best seat is yours** — Tap your seat and the music is aimed at it. Or choose the front, the back or the whole car.
- **It adjusts itself** — It can even out each song, stay full at low volume, add bass as the road gets louder, make voices clearer and calm loud parts at night. You switch on what you like.
- **A sound for each app** — One sound for everything, or a different one for your music app, your videos and the radio.
- **Tuned to your car** — Press Tune. Your car plays a soft hiss for up to half a minute, checks what really comes out of its speakers and corrects it.
- **Always one tap away** — Open it from the Music card, the dock or a home tile. Modes, automations, steering-wheel keys and the hands-free assistant can change the sound too.
- **Coming from another equalizer?** — Copy its curve in a few seconds and keep the sound you like.
- **Good to know** — Changing the sound needs Launcher Pro or the free trial. Aiming and copying work where the car allows it, and Tune works on DiLink 3 so far. Turn Sound off, and your car's own settings are back.

#### 🚗 OverDrive Core

- **Voice with any AI provider** — Ask about the weather where the car is. With your own OpenAI or Gemini key, it can also look things up on the web, such as opening hours, prices or news. Web search is off by default.
- **Your yes counts** — When the hands-free assistant asks before it does something, such as unlocking the car, it always waits for your own answer.
- **Safer automatic unlock** — Only an encrypted Bluetooth link counts as your phone now, so another device can't pass for it. Please update if you use automatic unlock.
- **Recordings** — Show up to 200 clips on a page, select everything that matches your filters with one tap, and stop a long delete halfway.
- **Trips and charging as a spreadsheet** — Both pages have an Export CSV button for the period you choose.
- **Sealion 7** — With the April firmware, Custom Layouts and app casts now open on the instrument cluster.
- **DiLink 5** — The turn signal opens the blind-spot view after every app start.
- **DiLink 3** — OverDrive now really keeps running after you switch the car off, so Proximity and key fob detection work while it's parked.
- **SafeKeep** — Uploads go on within seconds after a recording ends, and when SafeKeep has to wait, it says why.
- **Gemini web search** — It uses a newer model, because Google retired the old one. New keys need billing turned on.
- **Parking** — A battery level that climbs a little while the car stands unplugged is no longer called charged.
- **Small fixes** — A slider no longer changes when you scroll past it with your finger, and a long Wi-Fi name stays inside its tile.

#### 🎛️ Custom Layouts

- **Cars without a cluster connection** — When the head unit has no connection to the cluster, Custom Layouts now says so instead of asking you to try again.

#### 🏠 OverDrive Launcher

- **Edit button** — Don't need it? Take it off the top strip under Customise → Top strip. Hold an empty spot on Home to edit instead.
- **Glass and Clear** — Switching between them shows the clock, gear and range at once.

#### 🙏 Thanks

Thanks to [K02ncha1K0](https://github.com/K02ncha1K0) for weather and web search by voice, [urfankhaliq](https://github.com/urfankhaliq) for the Recordings page, [centavodev](https://github.com/centavodev) for the trips and charging exports and the Wi-Fi tile, [Kiroha](https://github.com/Kiroha) for the sliders, and [Obegg](https://github.com/Obegg) for SafeKeep, the DiLink 3 fix and tidying the build.

### v73.5: Battery Preheating Without BYD Cloud, One-Page Proximity & Rear View in Reverse

#### 🎛️ Custom Layouts

- **Road only** — A new switch for the layouts with the 3D road hides the buildings, trees, bridges and signs. The road, your car and the traffic around you stay. Off by default.
- **Twin Dial** — Two new switches while Twin Dial is selected, both off by default. Swap dials puts power on the left and speed and gear on the right. Large text makes the clock, outside temperature, battery and fuel bigger.
- **Country roads** — A fast country road shows open countryside instead of city blocks. City scenery comes back in town.
- **Sealion 7** — When the car keeps its own picture over your map or layout, OverDrive asks for the cluster again. A layout closed with the wheel's return button comes back at once.

#### 🚗 OverDrive Core

- **Battery preheating** — On electric cars that have a preheat switch in their own Charging settings (not DiLink 5), it works without BYD Cloud while the car is on and unplugged. "Start Battery Preheat" and "Stop Battery Preheat" can also go into any automation or on the Shortcuts widget.
- **Proximity in the new interface** — One simple page: automatic unlock and lock, a switch for each phone, and what happens as you walk up or away. When something needs you, one line says what, with a button to fix it. Everything else is under advanced options.
- **Rear view in reverse** — On DiLink 3, the whole rear camera can show as a small picture in a top corner of BYD's reverse screen while you're in R. It appears while OverDrive's camera is running: when it records, or with Blind Spot on. Off by default; turn it on under RoadSense → Blind Spot. It's new, so try it somewhere safe first and pick the corner that covers none of your guidelines or warnings.
- **Large clips on Telegram** — With "Split large videos" on, clips over 50 MB arrive in parts instead of a text notice. Off by default.
- **Marked moments only** — A new setting under Playlist settings in Events plays only the marked moments of a Sentry clip and skips the rest. Off by default.
- **SafeKeep** — Two new choices for each storage, both off by default. Flat media puts new clips straight into Dashcam, Recordings and Events, without dated folders. Videos only leaves out photos, subtitles and event timelines.
- **Support logs** — Exported logs cover a longer time, because routine lines are much shorter.
- **Hybrids** — The remaining battery energy no longer stays on a wrong first reading.
- **Qin** — The 3D views and the dashboard picture show the Han's body instead of the Seal's.
- **Translations** — Thai gains 2,800 texts, and 2,400 existing ones read more naturally.

#### 🏠 OverDrive Launcher

- **Battery temperature** — Two new car values for the home: Battery temperature, and Battery preheating (on or off). Edit the home, add a Car value and pick one.
- **Large bar** — The home's cards and split screen end above the Large bar instead of running under it.

#### 🙏 Thanks

Thanks to [Kiroha](https://github.com/Kiroha) for the Proximity page, [urfankhaliq](https://github.com/urfankhaliq) for sending large clips to Telegram, [paalkr](https://github.com/paalkr) for battery preheating without BYD Cloud and in automations, [Obegg](https://github.com/Obegg) for marked moments, the SafeKeep choices and the shorter logs, and [K02ncha1K0](https://github.com/K02ncha1K0) for the Thai translation.

### v73.4: Trip Maps in Your Cluster Layout, Google Search in the Assistant & DiLink 5 Fixes

#### 🎛️ Custom Layouts

- **Trip map in your layout** — A Trip Briefing's map goes inside your own layout when the layout has a place for a map. If it doesn't, OverDrive asks before the map takes over the cluster, and your layout comes back when the trip ends.
- **Smoother road** — On a busy head unit the road keeps moving when the speed comes late, and the scene steps down to an even, lower frame rate instead of stuttering.
- **Sealion 7** — When the car switches the cluster out of its Full size during a layout or a cast, OverDrive asks for it back at once, every time.

#### 🚗 OverDrive Core

- **DiLink 5 in miles** — The odometer and range stay right after OverDrive restarts while the car is parked. Before, miles could be read as km until the next drive.
- **Google Search in the assistant** — Text chats with Gemini can look up current facts, like the weather, and show their sources. Off by default. Searches use your own Google key, and a free key may need billing turned on first.
- **SD card** — When a card is stuck so badly that only a restart helps, OverDrive tells you to restart the head unit instead of trying to mount it again. Recordings go to internal storage until then.
- **SafeKeep** — When a storage can't be reached, SafeKeep waits longer between tries. It tries again at once when the network changes or when you start an upload yourself.
- **Glass widgets** — In Home Screen mode they hide while a popup, such as the Wi-Fi list, or the keyboard is open, and come back when it closes.
- **Proximity** — In the car app, the "New interface / Back to classic" strip stays at the top when you scroll.
- **Microphone input** — The setting now says that its voice-tuned options also change how cabin audio sounds in recordings.

#### 🙏 Thanks

Thanks to [urfankhaliq](https://github.com/urfankhaliq) for Google Search in the assistant and for testing the miles and hotspot fixes, [Kiroha](https://github.com/Kiroha) for the stuck SD card alert and the Proximity fix, and [Obegg](https://github.com/Obegg) for the SafeKeep retries and the microphone note.

### v73.3: Sealion 7 Cluster in Any Gear, One-Page SafeKeep & Chinese Translations

#### 🎛️ Custom Layouts

- **Sealion 7** — Custom Layouts can start in any gear, not only in P, and keep the cluster at the Full navigation size while they run. Your own size comes back when they end. The screen tells you while the car hasn't switched to Full yet.

#### 🚗 OverDrive Core

- **Cluster projection on Sealion 7** — Casting an app to the cluster also starts in any gear and keeps the Full size until you stop it.
- **SafeKeep in the new interface** — One simple page: keep a safe copy, where it goes, mobile data, and dashcam recordings. One line says what it's doing, and a button appears when it needs you. Everything else is under advanced options.
- **SD card and USB drive** — When the car turns on, OverDrive checks that the card or drive really accepts writes. If it doesn't, recordings go to internal storage from the start instead of losing the first clip.
- **DiLink 5 in miles** — The assistant, ABRP, charging history, MQTT and distance alerts no longer read the miles odometer as km.
- **Hotspot** — Switching it off checks that it really went off, and tries another way if Android refused.
- **Proximity** — Changes made before the page has loaded no longer overwrite your saved rules, and Save tells you when monitoring couldn't start.
- **Seat positions** — A position can carry the driver's Google account, which automations can pass on to an app.
- **Translations** — Simplified and Traditional Chinese and Thai grow a lot, and Thai no longer says "engine" where it means the car.

#### 🙏 Thanks

Thanks to [Kiroha](https://github.com/Kiroha) for the SafeKeep page, the Proximity fixes and the storage check, [paalkr](https://github.com/paalkr) for the Google account on seat positions, [EpailXi](https://github.com/EpailXi) for both Chinese translations, and [K02ncha1K0](https://github.com/K02ncha1K0) for the Thai translation.

### v73.2: Faster Recording Playback, OverDrive Map in the Launcher & DiLink 5 Fixes

#### 🏠 OverDrive Launcher

- **OverDrive Map** — Opens from the dock, the app drawer and the Maps key, full screen in the launcher's look and accent colour, with the traffic colours kept clear of the route. Modes keep it under OverDrive's lock.
- **CarPlay and Android Auto** — Full screen, the top band and the bar fill BYD's two empty strips and never cover the phone's picture. In a pane, the phone's picture shows without the receiver's strips, fitted, and touches go through.
- **OverDrive bar** — Maps and full-screen apps end exactly at the bar, with no black strip under them, and over apps the bar is as tall as BYD's.
- **Full-width home** — Cards and app panes reach the bar's edge; turn it off in Customise → Layouts & panes → Use the full width.
- **Music card** — Play starts the source that played last, also after a restart.
- **Launcher editor** — The tray moves fully aside for the bottom rows, and Shortcuts keys are chosen from the editor in any view.
- **Modes** — A Mode's end PIN pad closes once that Mode is off or replaced.
- **Seat widget** — On DiLink 3 cars it no longer says "The seat didn't move" when the seat moved.

##### 🎛️ Custom Layouts

- **Sealion 7** — A Custom Layouts session keeps the cluster: it takes it back from CarPlay or Android Auto at once, in any gear, and a covered layout comes back on top. On Android 11 screens the layout window is no longer lost.
- **DiLink 5 in miles** — The cluster's odometer and speed use the car's own unit.

#### 🚗 OverDrive Core

- **Faster recording playback** — Recordings start playing much sooner over a slow remote link. A clip that stalls switches to segmented streaming by itself, and dragging the timeline shows a preview frame before it jumps.
- **Download one camera, save an excerpt** — Choose the 360° recording, a windshield recording or the whole event to download, with each size shown. **Save excerpt** keeps just the part you need in Replays.
- **DiLink 5**
  - Auto-start is set again by itself after an update once it was set up before; the setup guide only shows if that fails.
  - The Trips distance unit stays on miles after an update.
  - The hotspot name and password show on the Network page.
  - A charged battery-electric car no longer shows 0 km range.
  - Sport steering works in automations without the DiLink 5 camera mode.
  - Folding and unfolding the mirrors checks that they moved.
- **Voice** — Can switch the car off through the BYD cloud when the car has no local way to do it. Cloud voice gets an optional speaking style and chat temperature, and car commands now also work with providers that are strict about a command's fields.
- **Automations** — A new "Seat position applied" trigger (from the page or a widget), and "Send command to app" can send a text, such as a profile name.
- **Debug recorder** — An opt-in debug mode in Settings records timing and resource data on the car while you reproduce a problem, and exports it as a ZIP. Off by default.
- **Trips storage** — The **No Limit** option is back.
- **BYD Qin L DM-i** — New in Vehicle Setup, with its 15.9 kWh pack (10.08 kWh selectable).
- **Traffic Monitor** — Says so when the head unit's firmware doesn't allow the change, instead of a confusing result.
- **GPS** — Live positions no longer look hours old after the head unit sleeps.
- **More robust storage** — The notification log, data usage, RoadSense, parking, SafeKeep and watched-recordings stores recover from a file that no longer opens, without losing clips. When the SD card drops, a recording already moved to internal storage keeps going.
- **Phones** — A swipe that starts on a map scrolls the page; two fingers move the map.
- **New interface** — Notifications is one simple page.
- **Less work while parked** — Fewer background checks while the car is off.
- **Plain wording** — Clearer messages for background services and Proximity.
- **Companion apps** — A phone app can now read the car's 360 camera calibration and the radar's objects around the car, and a paired phone can send a signed Bluetooth signal so a parked car reconnects it sooner.
- **Translations** — Hebrew is complete, Thai grows a lot, Russian is updated, and Spanish wording is corrected.

#### 🙏 Thanks

Thanks to [JSanchezFDZ](https://github.com/JSanchezFDZ) for faster playback, scrub previews, camera downloads and excerpts, the debug recorder, the Qin L DM-i, the DiLink 5 steering fix, Trips No Limit and the Spanish wording, [K02ncha1K0](https://github.com/K02ncha1K0) for the DiLink 5 mirrors, the cloud switch-off, the cloud voice settings and the Thai translation, [Kiroha](https://github.com/Kiroha) for the parked savings, the map swipe, the Notifications page and the plain wording, [Mackess1](https://github.com/Mackess1) for the companion app features, [paalkr](https://github.com/paalkr) for the seat position trigger and widget fix, [HTTPS1121](https://github.com/HTTPS1121) for completing Hebrew, [codeineget](https://github.com/codeineget) for the Russian update, and [Obegg](https://github.com/Obegg) for the background fixes.

### v73.1: Update Notice in the Launcher, Air Vents & Automation Run History

#### 🏠 OverDrive Launcher

- **Update notice** — When a newer OverDrive release is out, the launcher shows an **OverDrive X.Y · Update** chip while parked. Its sheet shows what's new and installs the update when you tap it.
- **Air vents** — On cars with electric vents, the climate panel has Vents cards for each side, a mode row and, in Free mode, a pad to aim each vent.
- **Seats with a third level** — Seat heating and ventilation offer off and 1–3 on seats that have a third level, and 1–2 elsewhere. The third level no longer reads as off.
- **Panes** — A **Size** per app (50–150 % or Auto) next to Fit, also in Layouts & panes, so a pane app's controls fit a small tile.
- **PM2.5** — A single PM2.5 reading on the status strip says whether it's inside or outside.

##### 🎛️ Custom Layouts

- **Sealion 7** — When the car doesn't show the HDMI window, the hosted mode now takes over properly.

#### 🚗 OverDrive Core

- **Automation run history** — Each automation shows its last run and a history: what started it, how it ended, and which step failed and why.
- **Steering-wheel keys in automations** — An automation can run on a steering-wheel key press (short or long), and then replaces that key's mapping. New media and car-key actions, and conditions for what's playing and the cluster projection. Needs steering-wheel key capture, so not on DiLink 5.
- **App running condition** — On while an app is running, on screen or in the background.
- **Hands-free cloud voice** — Shorter spoken replies, and you can end the talk by saying so. A short first word is no longer cut off, and one missed answer or a short outage no longer ends the conversation; a cue tells you the microphone opened again.
- **Assistant speaks as** — A new setting (male, female or not specified) for languages where the speaker's gender changes the words, such as Thai or Portuguese.
- **Voice navigation** — With one map app on the car, OverDrive opens it directly instead of Android's app chooser.
- **Save one camera** — Save just one camera of the grid as its own video from a time range, with or without sound (up to 15 minutes). Works with DiLink 5 clips too.
- **Muse** — Switch a token between read-only and control without making a new one. Muse is told its access when it connects.
- **Sealion 7 cluster apps** — Touches on the projection preview reach the app on the cluster, and the cluster keyboard switches itself on.
- **SafeKeep** — OneDrive no longer asks you to sign in again when an upload link expires. Queued backups start again when the network changes, and a local-network destination says it's waiting for Wi-Fi or VPN. SFTP backups pause for 30 seconds when the server can't be reached.
- **DiLink 5 in miles** — The dashboard odometer shows the right value on cars set to miles.
- **PM2.5** — A "not available" answer from the car no longer shows as a red reading, and the cloud's outside air state isn't shown as a value.
- **SD card on Android 10** — Recordings on the card show up in the media library.
- **Privacy and logs** — Exported support logs hide full VINs and the remaining tunnel IDs.
- **Spanish** — The Spanish translation is complete.

#### 🙏 Thanks

Thanks to [K02ncha1K0](https://github.com/K02ncha1K0) for the hands-free voice improvements, the speaker setting and the map app fix, [batista16](https://github.com/batista16) for saving one camera of the grid, [paalkr](https://github.com/paalkr) for steering-wheel keys in automations, [JSanchezFDZ](https://github.com/JSanchezFDZ) for completing Spanish, and [Obegg](https://github.com/Obegg) for the SafeKeep, SD card, Sentry and log privacy fixes.

### v73.0: Muse, Your AI Agent for the Car, Voice With Any AI Provider & Steering-Wheel Key Capture

#### 🏠 OverDrive Launcher

- **Talk to OverDrive** — A talk control in the dock, on home tiles, in the header, on the bar and on the Drive screen starts the voice assistant and shows when it's listening.
- **Opens again on DiLink 5** — Fixed a black screen when the launcher starts on some DiLink 5 head units.
- **Less work while parked** — The 3D car stops turning on its own when the car is off and the home is left alone, so a parked head unit no longer redraws it every few seconds.
- **Music card** — Always shows the track that's playing, including from the car's own music apps, and switches when another player starts. Any app with a media session counts as an audio source.
- **Trip cost while driving** — The trip cost on the car widget updates during the drive.
- **Wallpaper chooser** — Folders by storage with every photo in a folder, Browse storage, and the last folder remembered.
- **Panes** — A hidden pane no longer covers the shown pane's app when the home comes back.
- **Reverse camera view** — The bar over BYD's camera view covers only the band the screen still keeps, and on a rotated screen only the part at the bottom.

##### 🎛️ Custom Layouts

- **Sealion 7** — Turning Custom Layouts on takes the cluster from CarPlay/Android Auto, the screen says when a phone map has it, and taking it back works more reliably. The HDMI window says why it isn't ready, and a window the firmware doesn't show switches straight to the hosted mode.

#### 🚗 OverDrive Core

##### 🤖 Muse: your own AI agent for the car (new)

Connect your own Muse AI agent to the car and talk to it like a co-pilot that knows your car. Ask how the car is doing, where it is or what Sentry saw, and, if you allow it, let Muse get the car ready for you.

- **Set off to the right place** — If Muse can see your calendar, it can send your next appointment's address to the car. It waits as a one-tap card that shows when you next start the car, you confirm it every time, and while you drive it waits until you're in Park. Unconfirmed destinations expire after 12 hours.
- **Get into a ready car** — "Warm the car up and heat my seat": Muse starts the climate, sets the temperature and fan, and turns on seat and steering wheel heating or seat ventilation.
- **Peace of mind** — Ask whether the car is locked and have Muse lock it. Ask what Sentry saw last night and get the event stills, or a still from any camera.
- **Charging and range** — Ask for battery, range and charging, and set the charge limit (50–100%) before a long trip.
- **Your routines** — Run one of your automations by name, turn Sentry on or off, and check your trips and saved places.
- **New alerts** — Muse can check for new Sentry events and the car's own alerts every few minutes and tell you what's new.

How it works:

- **Set up in a minute: just ask Muse to connect** — On the new **Muse** page, switch on **Allow Muse to connect** and create a token. Tap **Copy setup text** and paste it into a chat with Muse. Muse connects to your car by itself and asks for the token, which you paste into its secure entry, never into the chat. That's it. The [Muse setup guide](https://overdrive-5lc.pages.dev/guide/muse/) walks you through it.
- **Off until you turn it on** — Nothing changes until you switch Muse on, and switching it off turns Muse away at once.
- **Reading or control, your choice** — A **Read-only** token can only check the car. Controls also need **Allow vehicle control** on and a **Read + control** token.
- **What Muse can never do** — Unlock or open the car (doors, windows, tailgate, sunroof), change driving or safety settings, delete recordings, run updates or backups, or see your tunnels, passwords and tokens. Anything your Face ID / fingerprint lock covers is refused to Muse too.
- **You stay in control** — Each token expires after 7 days, 30 days, 90 days, a year or never. You see it once, with a QR code to move it to your phone, and you can revoke one token or all of them at any time. The Activity list shows every call Muse makes, an **Agent actions** notification tells you when Muse changes something, and calls are limited per minute.
- **What you need** — A stable HTTPS link to the car: a reserved zrok share, a named Cloudflare tunnel or Tailscale.

##### ⚙️ Also in OverDrive Core

- **Voice with any OpenAI-compatible provider** — Hybrid and GenAI voice now work with an OpenAI-compatible provider too. Fill in its speech-to-text model, speech model and voice (speech can come from another provider). Commands go through the same checks as before, also while driving.
- **Voice navigation** — Uses the map you named when you confirm, ignores matches far away, and uses your default map when the named one isn't on the car.
- **Steering-wheel key capture** — A new option gives the wheel keys to OverDrive alone, so a key mapping replaces the car's own action instead of running alongside it. Not available on DiLink 5.
- **Automations** — New conditions for an app's window and the audio mode, and new actions to open an app's window on the cluster (refused while driving) or send a command to an app.
- **Clip playback speed** — Events and Parking play clips from 0.1× to 10×, with − / + buttons and more presets.
- **Watched clips stay watched** — Watched marks are kept when the recordings list is rebuilt.
- **DiLink 5** — Automatic ADB restore is on by default, and uses classic mode once per boot when there's no Wi-Fi. Car commands are no longer refused as expired, and Assist off always switches the speed-limit warning off.
- **Drive mode** — Changes on older head units are quicker and more reliable.
- **Battery health** — Models sold with several pack sizes take the size from the car.
- **Vehicle page and dashboard** — Picking the model that's already shown saves it, and the remote access QR code shows when its card opens.
- **Storage** — With No Limit, OverDrive no longer measures the whole card after every saved clip.
- **Privacy and logs** — Exported logs hide BYD cloud account and tunnel IDs, and the camera log is quieter while parked.

#### 🙏 Thanks

Thanks to [K02ncha1K0](https://github.com/K02ncha1K0) for cloud voice with OpenAI-compatible providers, the voice navigation fixes and the DiLink 5 command fix, [paalkr](https://github.com/paalkr) for steering-wheel key capture and the app window automations, and [Obegg](https://github.com/Obegg) for clip speed, watched history, log privacy and storage fixes.

### v72.1: Voice That Uses Your Apps, Climate Like the Car & More DiLink 5 Controls

#### 🏠 OverDrive Launcher

- **Climate like the car** — Whole degrees with LO and HI, MAX, hold an arrow to repeat, and bigger bar arrows.
- **Music source** — Pick the audio source from the Music card; the cluster shows which one is playing.
- **Follows OverDrive's language** — The launcher uses OverDrive's app language unless you picked one for the launcher.
- **Panes** — No blank pane after BYD's camera view, the camera view is never pulled into a pane, and a pane app's keyboard shows on the head unit again on DiLink 5.
- **Reverse camera view** — The bar over BYD's camera view stays solid and fills the whole band.
- **Smoother home** — The drive home redraws only what changed.
- **Languages** — Updated Italian.

##### 🎛️ Custom Layouts

- **Sealion 7** — A blind-spot slot on the HDMI cluster, and the cluster window hides and comes back instead of ending.
- **DiLink 5** — The cluster HUD draws on its own thread, so it stays smooth.

#### 🚗 OverDrive Core

- **Voice uses your apps** — Open an app by name, play or search in the music app you name, and navigate in the map you name (Google Maps, Waze, Telenav, OverDrive's map or the car's map). With no map named, it follows the Default navigation app setting.
- **Voice finds the right place** — A place not found under its name is looked up under its other name (local or English), and the assistant asks before it opens it.
- **Voice choices and quieter music** — Choose the assistant's voice for OpenAI and Gemini, and music that starts during a conversation is turned down.
- **Driving guard** — Opening a video app or YouTube search results by voice follows the Full-screen media guard while driving.
- **Assistant chat** — Looks up the car data it needs by itself, and gives longer answers.
- **Simpler pages** — In the new interface, Recording and Sentry settings fit on one simple page.
- **DiLink 5** — More settings read back (seat, ambient light, HUD, wheel, sunshade, steering and brake feel, regen), HUD height and heated wheel level, remaining kWh and outside temperature, trips from the car's own counters, range in miles cars, and a lighter start.
- **Assist off on Sealion 7** — Driver monitoring stays off (or keeps only distraction alerts), and the speed-limit change chime can be switched off.
- **Sealion 7** — Blind-spot view follows the turn signal.
- **Walk-away lock** — Away holds through a brief weak Bluetooth reading, as long as every reading still says you're leaving.
- **BYD100F** — Parked Sentry without the 4-minute limit, and ADB comes back by itself.
- **SD card** — A card Android marked unmountable is tried again.
- **Key mapping** — DiLink 5 steering-wheel buttons can be picked by name.
- **Auto-start** — The setup guide shows again when the accessibility service never connected.
- **Privacy and logs** — Exported logs hide every IP address, and routine messages no longer flood the logs.
- **Clearer English** — Plain words for Live View and live voice errors.
- **Languages** — Updated Italian.

#### 🙏 Thanks

Thanks to [K02ncha1K0](https://github.com/K02ncha1K0) for the voice app, music and map commands, the voice picker and the DiLink 5 wheel buttons, [Kiroha](https://github.com/Kiroha) for the simple Recording and Sentry pages and the clearer English, [Obegg](https://github.com/Obegg) for the Sentry and log fixes, and [stecekk](https://github.com/stecekk) for Italian.

### v72.0: Community Home Designs, Car Tiles & Hide OverDrive in Service Mode

#### 🏠 OverDrive Launcher

- **Community home designs** — Browse, try, use and share home designs under Customise › Community, and keep up to 12 saved layouts with a one-tap switch while parked.
- **Car value and Car control tiles** — New home tiles show a live car reading or control a car function, in several sizes, as a Box or Circle, with or without a card. Controls go through the same safety checks as automations.
- **Climate power** — An Off/On key with the bar's climate keys, and a Turn off button in the climate panel.
- **Heading-up maps** — The OD map and the cluster's Navigator map keep the direction of travel up, in free drive and navigation, and hold it while standing and in R.
- **Reverse camera view** — The bar over BYD's camera view sits exactly on BYD's bar, with no strip of BYD's bar above it, and the launcher holds back its work while the view is up.
- **Smoother panes** — No black pane after Home, a hidden pane app stays ready for two minutes, and open panels lay out at once when the screen turns.
- **Languages** — Updated Italian.

##### 🎛️ Custom Layouts

- **8.8" clusters** — The bars can now be removed on 8.8" clusters with the verified cluster firmware.

#### 🚗 OverDrive Core

- **Hide OverDrive in Service Mode** — During a service visit, OverDrive can disappear from the car while it keeps watching quietly, and everything comes back when the visit ends.
- **Steps back in reverse** — While BYD's camera view is up, and for 45 s after the car turns on, OverDrive pauses voice listening, road sensing and other work that can wait.
- **Storage limits kept** — An SD card or USB drive that mounts late no longer cuts storage limits above 100 GB, which could delete older recordings.
- **Faster unlock** — Unlock sends the four-door command first on cars where it works, and falls back to the old order if a door stays locked.
- **DiLink 3 camera** — The camera runs at each mode's own frame rate instead of always 30.
- **Less CPU while parked** — Settings, mobile data and screen deterrent checks run far less often, and storage cleanup skips needless lookups on the SD card.
- **New car** — BYD Song Plus EV.
- **DiLink 5 ADAS** — ADAS readings from the car's CAN bus now work on DiLink 5.
- **Clearer English** — "Head unit" instead of IVI, and plain words for driver assistance, location, trip data and notifications.
- **Languages** — Updated Italian.

#### 🙏 Thanks

Thanks to [Kiroha](https://github.com/Kiroha) for the storage-limit fix, the parked CPU savings and the clearer English, and [stecekk](https://github.com/stecekk) for Italian.

### v71.1: Video in Panes, Save Clips as One Video & a Lighter App

#### 🏠 OverDrive Launcher

- **Video in panes** — Streaming apps that protect their video now play inside a pane on Android 10 and 11. Where they still can't, the pane offers Watch full screen.
- **Faster start** — A cold start shows the home at once, and the launcher is compiled ahead of time after updates and once per boot, only while parked.
- **Lighter** — The drive scene rests when nothing changes, ambient animations pause while driving, and the map draws at 20 fps on lower-end head units (15 in small panes).
- **Upright screens** — A portrait app fills its whole pane, and a pane with nothing below it grows down to the bar.
- **Fixes** — The bar over BYD's camera view matches BYD's bar height, bar apps start in the driver's user on multi-user head units, the Bluetooth chip opens BYD's own Bluetooth screen, and screens you open from a pane come back to it.
- **Languages** — Updated Russian and Italian.

#### 🚗 OverDrive Core

- **Save as one video** — In Events, join a time range or picked clips into one 2×2 grid video, with or without sound and without re-encoding. It runs on the car while parked and lands at the top of Replays.
- **SafeKeep** — Backup progress on the web dashboard, Add to SafeKeep queue for selected clips in Events, edit a storage server without losing its queue, clearer SMB errors, and uploads keep going while a normal event records.
- **DiLink 5 voice** — Replies play on the assistant's channel, and with Pause media off the music turns down while it's active. "Louder", "quieter" and "set the volume" work, and play, stop and song search now see when music is playing.
- **Automations** — On DiLink 5, saving the media volume to a variable reads the real level, and variables set by an action group you run by hand are kept.
- **Recordings** — A restarted recording no longer starts with old video or a stale clock in the telemetry band.
- **China cloud** — Shared cars on China accounts pass the PIN step, and remote control works.
- **Privacy** — Support exports and logs no longer include your network locations or GPS coordinates.
- **Less CPU** — Quieter logs, fewer vehicle reads while standing, service status checked only while the app is on screen, clips indexed in-process, faster grid copies, and the camera asks the hardware only for the frame rate it needs.
- **Performance page** — Shows the RAM temperature where the car has a sensor.
- **Clearer English** — "Background services" instead of daemons, battery health and level instead of SOH and SoC, and plainer automation, tyre, camera and cluster texts.
- **Languages** — Updated Russian and Italian.

#### 🙏 Thanks

Thanks to [batista16](https://github.com/batista16) for Save as one video, [Obegg](https://github.com/Obegg) for the SafeKeep additions, the privacy fix and the RAM temperature, [K02ncha1K0](https://github.com/K02ncha1K0) for the DiLink 5 voice and automation fixes, [JSanchezFDZ](https://github.com/JSanchezFDZ) for the recording, telemetry and launcher fixes, [Kiroha](https://github.com/Kiroha) for the clearer English, [rad182](https://github.com/rad182) for the rear AC groundwork, [codeineget](https://github.com/codeineget) for Russian and [stecekk](https://github.com/stecekk) for Italian.

### v71.0: Launcher Pro Is Live, Phone Projection in Panes, SMB Backups & 40+ Improvements

#### 🏠 OverDrive Launcher

- **Launcher Pro is live** — Payments are now open: buy Launcher Pro plans right from the launcher, or on the [website](https://www.overdrive.qd.je/pro/) and then enter the licence key on the car. Subscribing during your free trial doesn't cut it short: a Monthly or Yearly plan's first payment waits until the trial, or any paid days you already have, ends. Supporters and contributors get a discount coupon: watch for a Ko-fi message or an email from me.
- **Phone projection in panes, on by default** — CarPlay and Android Auto run in split screen and wide panes without a setting, and the option is no longer experimental. On DiLink 5, CarPlay and Android Auto fill their pane like the other receivers, and Close in a pane now closes the app instead of leaving it running in the background.
- **CarPlay** — Over CarPlay the bar keeps the home's key sizes, and CarPlay is listed in every pane picker (with the reason where it can't run).
- **Panes keep their apps** — An app sent full screen from a pane stays full screen, and an action Android refuses on a pane's screen no longer sends the app out of its pane.
- **Bar over the reverse camera** — In R the bar stays drawn over BYD's camera view instead of a black strip, comes back at once, and says why a tap did nothing.
- **Cluster follows day / night** — The cluster layouts' Auto theme follows the launcher's day and night. It's on by default, with a switch to turn it off.
- **Launcher as Home while driving** — On cars that cover non-driving apps outside P (Atto 3 EVO, D50F), the launcher hands over to BYD's home while driving instead of looping on the block screen.
- **Home after the car wakes** — OverDrive Launcher takes Home back after the car wakes, and the bar's Home key opens it when another home has taken over.
- **Climate keys** — Steering heat, recirculation, airflow and purify show the car's live state, switches the car doesn't report keep the state they took, and the steering heat and defrost dock tiles show when they're on. DiLink 5 setpoints get time to read back.
- **Maps** — The map pane draws nothing while it's hidden and shows its last frame again at once, keeps the home's day or night while the home restarts, and no longer holds up the cluster.
- **Lighter and smoother** — The launcher draws only when something on screen changes, uses less memory and starts lighter, and its ambient animations (charging lights, animated wallpaper, weather sky) rest while the car is off. No more portrait flash when the car or the screen switches.
- **Languages** — OverDrive Launcher in Russian.

##### 🎛️ Custom Layouts

- **Lamps on every cluster** — Low beam, fog and auto hold lamps now show on every cluster size and firmware.
- **Steadier cluster** — The cluster runs on its own display thread, so a stalled app no longer freezes it, and it stays smooth when the car is busy.
- **DiLink 5 HDMI cluster** — Projection and Custom Layouts also start when Instrument navigation is Simple, and put it back afterwards. Refusals say which setting to choose, and the Full cluster card is hidden on HDMI head units.

#### 🚗 OverDrive Core

##### ✨ New

- **SMB backups** — SafeKeep can back up to Windows, Samba and NAS shares (SMB2/3) over your home network or a VPN, with resumable uploads and restore. A new switch can also leave Sentry event photos out of your backups.
- **Distance between charges** — The Charging list shows how far you drove since the previous charge.
- **Join saved Wi-Fi from the dashboard** — With Wi-Fi on, join a saved network from the last scan straight from the web dashboard (not in DiLink 5 mode).
- **12V battery on the car screen** — Diagnostics shows a live 12V battery tile with a low-voltage warning.
- **Assists off at startup on more cars** — Under Sentry › General in Advanced mode, OverDrive can turn off the speed-limit warning at startup on compatible cars, and lane departure assist and child presence detection on the Seal U DM-i. Each one is opt-in and only switches while the car is in P at 0 km/h.
- **Sentry controls** — An optional Critical dwell before a very close person counts as Critical, and trigger, zone, session cap and cooldown settings for the screen deterrent.
- **Walk-away lock on more cars** — The rule that locks only after weak Bluetooth readings now works on every car that reports phone signal strength, not just the Sealion 7.
- **Recordings** — Mark all watched in Events, and a warning when deleting a dashcam front video would cut the start of the next event.
- **Download all logs** — About › Diagnostics can download every daemon log as one ZIP. Shared diagnostic exports mask known credentials, network addresses and URLs, and common GPS coordinate formats; review them before sharing.
- **DiLink 5 auto-start** — The setup guide turns on the car's auto-start entry itself, and says why if the car refuses.
- **Clearer English** — Sentry everywhere, "car on/off" instead of ACC, "windshield camera" for BYD's own dashcam, Driving recordings, and plain words for BMS, SoC, 12V, DTC and TPMS.
- **Languages** — Russian is complete, and Simplified Chinese gets a polish pass.

##### ⚡ Optimizations

- **Lighter Sentry AI** — The detector now works on the camera's own 4:3 shape: about 28% less CPU and memory, and better at spotting people in the 360° view.
- **Less CPU while parked** — Sentry keeps the idle camera rate until an event really starts, location updates slow to every 10 s while the car is off, RoadSense sends fewer, batched hazard updates, and an Advanced switch can rest cabin audio in P when nothing records.
- **Fast cores for the cameras** — Camera, recording and cluster threads run on the fast CPU cores, and grid recording on DiLink 3 copies frames faster.
- **Even 8 fps recordings** — On cameras that drop frames unevenly, 8 fps clips keep even spacing.

##### 🛠️ Fixes

- **Sentry alerts** — A parked impact always notifies, Telegram included. Events whose people or vehicles were already classified are no longer raised to Alert, and a tyre that stays low no longer repeats its warning.
- **Pre-record** — Back-to-back events can no longer lose the seconds before the second one.
- **Camera frame rate on DiLink 3/4** — Reopening the camera during a frame-rate change no longer leaves it at an old rate.
- **Atto 2 DM-i** — With parked Sentry on, the cameras no longer go black after switch-off: Sentry closes cleanly and records for about the first 4 minutes. The Proximity page says when key fob monitoring is paused, and a repeating screen-wake error is gone.
- **Android 9** — Metered (data saver) networks are read correctly.
- **Startup** — A second daemon start now exits before touching Wi-Fi or location.

#### 🙏 Thanks

Thanks to [JSanchezFDZ](https://github.com/JSanchezFDZ) for the Sentry alerts and controls, tyre warnings, the lighter detector, the recording and camera fixes, walk-away on more cars and the startup assist options, [Kiroha](https://github.com/Kiroha) for the clearer English, the delete warning, cabin audio and location savings, [Obegg](https://github.com/Obegg) for SMB backups, saved Wi-Fi, Mark all watched, log downloads and the startup fix, [HTTPS1121](https://github.com/HTTPS1121) for the 12V battery tile, [phantasma2983](https://github.com/phantasma2983) for the Atto 2 DM-i fixes, [codeineget](https://github.com/codeineget) for Russian and [EpailXi](https://github.com/EpailXi) for Simplified Chinese.

### v70.3: Top Bar Over Every App, Maps Over the Home, Both Event Videos & 35+ Improvements

#### 🏠 OverDrive Launcher

- **Top bar over every app** — OverDrive's top bar now sits over BYD's status bar in every app. It's on by default, with a switch to turn it off.
- **Maps over the home** — Parked, the dock's Maps tile opens the map live over the home in every layout, with close, full screen and Fit. Leaving P hands it to the Drive layout's map pane. Turn it off in Customise › Bar & dock.
- **Glass widgets match the home** — Floating Glass widgets on Auto take the launcher's look, accent, transparency and blur.
- **Seat keys that fit the car** — The bar, the climate panel and the home Climate card show only the seat heating and ventilation your car has.
- **Clearer climate keys** — Keys that are on stand out in Glass and Clear, and the fan key shows "A" while the climate is automatic.
- **Pace: choose when it turns red** — Anywhere from 5% to 20% over the limit, plus the speed to use where there's no limit sign.
- **And more** — Cards grow their contents with their size, Edit home's resize shows the card at the size it lands at, Clear's bar keeps the dock beside the navigation keys, and accent changes fade without flicker. Power and Drive cards now work on DiLink 3/4 plug-in hybrids, the home's lamps keep blinking after BYD's camera view, and animations recover by themselves after low memory.

#### 🎛️ Custom Layouts

- **More lamps on the full panel** — Auto hold, low beam and the fog lamps now light where BYD's layer draws nothing, and band rails gain the fog lamps.
- **Dashboard Builder follows your car** — It opens at the car's own cluster size, keeps the cluster's own lamp spots free, and adds the fog lamps.

#### ✨ New

- **Both videos of an event in the app** — Share sends the 360° and dashcam front videos together, the player switches between them at the same moment, and the details show when the dashcam front video starts. With Show advanced options, you can share or delete one video on its own.
- **One name for Sentry** — The parked guard is now called Sentry everywhere in English.
- **New interface preview** — In Simple mode, Sentry is one page without tabs, Module Faults gets its own rail entry, and the All Windows row says how many windows are open.
- **Unlock on arrival while preconditioning** — When an OverDrive climate preset starts the AC on a parked, locked car, an approved phone can still unlock it on arrival. Opening a door during the session turns this off until the next one.
- **Download logs to your phone** — About › Diagnostics can save a daemon log straight to your phone.
- **Languages** — German across the web UI, messages, the app and Glass widgets, and more Brazilian Portuguese.

#### ⚡ Optimizations

- **Less CPU while parked** — With ACC off and the screen dark, the launcher's data feed slows down, the stores write in the background far less often, and cabin audio stops encoding while the cameras are stopped.

#### 🛠️ Fixes

- **Atto 2 DM-i** — Sentry no longer reopens the cameras after the car powers them down while parked.
- **Sentry recording settings** — Apply sends only what you changed, so it no longer overwrites a clip length or codec set on the Dashcam page.
- **Security** — Face ID / fingerprint and caller checks on more pages, local proxies skip loopback, and the fallback proxy start uses your configured proxy.
- **Log upload** — An upload right after a restart now includes the previous run's log.

#### 🙏 Thanks

Thanks to [Kiroha](https://github.com/Kiroha) for the recordings work, the new interface, the Sentry name and the CPU savings, [HTTPS1121](https://github.com/HTTPS1121) for unlock while preconditioning, log downloads and Module Faults in Simple mode, [vlaskz](https://github.com/vlaskz) for Brazilian Portuguese, and [vitals5](https://github.com/vitals5) for German.

### v70.2: Showcase Layout, Photo Wallpapers & Lens Glass, Recordings by Event & 30+ Improvements

#### 🏠 OverDrive Launcher

- **Showcase layout** — A new Glass layout built around a big Clock card. Cards fade when idle while parked, and photo wallpapers dim while driving.
- **Photo wallpapers** — Photos crop around faces and detail, each mode can keep its own wallpaper, and Match wallpaper gives the accent the photo's colour. The header stays readable on bright photos, and photos dim a little at night.
- **Card options** — Select a card in Edit home and tap Card options. Cards can drop their glass, with a soft halo that keeps the text readable on any photo, and the Clock gets weight, alignment, date, AM/PM and colour.
- **Lens glass** — A see-through glass style that bends the wallpaper, plus Transparency and Blur in Customise › Theme. At their defaults the glass looks as before.
- **Accents that follow the car** — Match the car's ambient light colour, or turn on Pace: green under the speed limit, amber up to 10% over and red beyond.
- **Mode shortcuts** — Pin a mode's own tile to the dock. A tap turns it on with the PIN, or ends it.
- **Connections dropdown** — Tap the connection icons in the header to switch Wi-Fi, Bluetooth and mobile data.
- **Apps fit their pane** — Auto picks a tablet, phone or scaled fit for each app, with a Fit choice and a Now playing view in the pane menu.
- **And more** — Remove a tile from the dock, Sentry and connection icons in Clear's header, a MIC chip whenever OverDrive's microphone is open, cards that keep their look while OverDrive reconnects, and card text that no longer shrinks when you come back to the home.

#### ✨ New

- **Recordings by event** — The Events view shows each moment once, with its dashcam front video inside, in the app and on the web. Delete, download, lock and SafeKeep act on both videos, and the web player switches between the two views at the same moment.
- **New interface preview** — A "Custom settings active" note shows when a hidden setting is changed, and Simple mode tucks away more advanced settings in Surveillance and Vehicle control.
- **Sealion 7 walk-away** — An optional rule that locks only after weak Bluetooth readings, so the car doesn't lock when the phone drops while you're beside it.
- **Key fob proximity** — A new automation trigger and condition for the physical key: Near, Away or Unknown.
- **Vehicles** — The BYD Seal 6 EV / Qin L EV, and the King GS recognised as the Destroyer 05.
- **GenAI** — Extra request headers for OpenAI-compatible providers, stored encrypted.
- **Languages** — Over 4,500 new Spanish strings, more Brazilian Portuguese, and OverDrive Launcher in German and Brazilian Portuguese.

#### ⚡ Optimizations

- **Lower idle CPU** — The cluster overlay and Sentry's location check wake far less often when nothing is happening, saving about 0.4% of a core each on DiLink 3.

#### 🛠️ Fixes

- **D50F recording** — With the windshield view on, recording stays on the GPU engine again, without the slowdowns of v70.1.
- **Security** — Secrets no longer appear in the settings API, a backup export asks for step-up when the lock is on, and SafeKeep updates can't move a destination.
- **Proximity Guard** — Clips end when the radar clears.
- **DiLink 5 cluster** — Projection no longer gets stuck after it is closed with the car off.
- **Web** — Fullscreen recordings keep their full size, the module fault warning no longer reshuffles the dashboard, deleting a recording uses the app's own dialog, and the Delete button is readable in dark theme.

#### 🙏 Thanks

Thanks to [Kiroha](https://github.com/Kiroha) for the Events view and the new interface, [Obegg](https://github.com/Obegg) for key fob proximity and the web fixes, [phantasma2983](https://github.com/phantasma2983) for Sealion 7 walk-away, [vlaskz](https://github.com/vlaskz) for the GenAI headers and the King GS, [francescodoffizi](https://github.com/francescodoffizi) for the DiLink 5 cluster fix, and [ramirezcarlos-png](https://github.com/ramirezcarlos-png), [ninjastic](https://github.com/ninjastic) and [vitals5](https://github.com/vitals5) for the translations.

### v70.1: Fan Control on the Bar, Smoother Reverse on DiLink 3 & 10+ Improvements

#### 🏠 OverDrive Launcher

- **Fan on the bar** — Turn the fan up or down with ‹ › on the bar, where there's room. The single fan key now goes up to the car's top level, then Off, then 1, and learns cars that stop at 6.
- **Seat keys** — Choose Heating, Ventilation or Both in Customise › Bar & dock, for cars whose seats ventilate but don't heat.
- **Dock while driving** — Every dock tile and shortcut now opens while driving, including Cameras and OverDrive's pages.
- **Reverse on DiLink 3** — BYD's bar no longer shows over the camera view, and going back to the home screen no longer jumps.
- **Upright screens** — On a screen turned to portrait, the bar runs along the bottom, with no dark strip down the side of apps.
- **Clear at night** — Brake lights stand out on the car picture and in the drive view, and the headlight beam shows by day.

#### ✨ New

- **New interface preview** — Vehicle control hides its expert tabs (ADAS, System, Diagnostics), the per-window rows and the ambient colour bar. Turn on Advanced to see them.
- **Korean** — An updated Korean translation across the app and OverDrive Launcher.

#### ⚡ Optimizations

- **D50F head units** — Recording uses the CPU engine by default: about 15 fps with BYD's map open, up from about 7. On DiLink 3 and D50F, the windshield camera in Dashcam recordings no longer repeats frames.

#### 🛠️ Fixes

- **Custom Layouts on the full cluster** — If the cluster's layout file goes missing, OverDrive puts it back within seconds instead of the cluster falling back to BYD's view. When a layout needs a cluster restart, OverDrive asks you while parked.
- **Wipers Active** — The automation trigger stays on between the strokes of intermittent or automatic wiping, and turns off once the wipers have been still for 30 s.

#### 🙏 Thanks

Thanks to [Kiroha](https://github.com/Kiroha) for the new interface's Vehicle control page and [kimrui9095-sketch](https://github.com/kimrui9095-sketch) for the Korean translation.

### v70.0: OverDrive Launcher Pro, Modes for Valet, Kids & More, Driving Alerts & 70+ Improvements

v70.0 is the first published release since v68.1, so it also brings everything in v69.0 below.

#### ⭐ OverDrive Launcher Pro

- **OverDrive stays free** — The OverDrive app stays free and open source, including Sentry, recording, the cameras, trips, automations and the web dashboard. Pro is only for the OverDrive Launcher.
- **Free 14-day trial** — Try every Pro feature of the OverDrive Launcher free for 14 days on each car. No card and no account, and nothing is charged when it ends.
- **Founders get 21 days** — Turn on the OverDrive Launcher by the end of 11 December 2026, wherever you are, and your trial is 21 days instead of 14. The car needs to be online by then to claim it.
- **Pricing** — USD 2 a month or USD 16.99 a year, plus tax, sold by Dodo Payments. Subscriptions open shortly after this release, and your trial runs in the meantime.
- **Supporter codes** — Ko-fi supporters and GitHub contributors up to 7 December 2026 will get a personal code for a discounted Pro Lifetime licence, to enter on the Subscribe screen.

#### 🛡️ Modes in OverDrive Launcher

A mode changes what the home shows and what can be touched until you end it. Turn one on from the dock's Modes key or the home menu.

- **Valet** — Only Maps and Music. Continuous recording comes on and Sentry goes off. Settings, personal data and car controls are locked, while climate stays usable. When it ends, your recording mode comes back and the trip summary goes to your phone.
- **Kids** — Only the apps you pick, on big tiles, with the volume capped at 60%. Parked only: it ends when the car leaves P.
- **Guest** — Everything works, but personal data, OverDrive's pages, editing and uninstalling are locked.
- **Car wash** — For 20 minutes it locks the screen, closes the windows, folds the mirrors, turns on recirculation and pauses Sentry and proximity recording. Everything goes back when it ends.
- **Pet** — Locks the screen, keeps the cabin at 22 °C and shows the live cabin temperature. Your phone is told if the cabin gets too hot or cold, or the battery runs low.
- **Screen clean** — Locks the screen for 30 seconds while you wipe it.
- **Your own modes** — Duplicate and edit any preset, or build your own, up to 12: the layout, the allowed apps, what's locked, what happens at the start and the end, and how it ends. In Customise › Modes, while parked.
- **Stays on until you end it** — A mode stays on through car off and on and reboots, until your owner PIN, Telegram or its timer ends it. Each wrong PIN makes you wait longer.
- **Locked means locked** — Apps that aren't allowed go straight back to the home, and apps can't be uninstalled, hidden or moved.
- **Safety first** — The reverse camera, BYD's camera views and phone calls always work, and defrost stays usable through the screen lock.
- **From Telegram** — Send /mode for your modes, /mode on followed by a name to start one, and /mode off to end it.
- **A Pro feature** — Turning on a mode needs Pro or the trial.

#### 🔔 Driving Alerts

- **Alerts on your phone** — Speeding, hard braking and acceleration, leaving or arriving, doors, long stops, and Pet's cabin and battery, through OverDrive's notifications.
- **Always or per mode** — Set standing alerts in Customise › Alerts, or let a mode switch them on, as Valet does.
- **Hard braking and acceleration in automations** — Two new triggers fire once each time the car brakes or accelerates hard.

#### 🏠 OverDrive Launcher

- **Clear at night** — Clear gets a dark look that follows Day / night.
- **Both temperatures in Clear** — With two climate zones, Clear shows the driver's and the passenger's temperature.
- **Seat ventilation keys** — Beside each seat heat key, on cars that report ventilation.
- **Seat memory key** — Tap to recall Position 1 or 2 and hold to save, while parked.
- **Rotate screen key** — A new bar shortcut, off by default.
- **REC panel** — Tap the REC chip for a recording switch, the recording mode, the floating REC overlay and Open recordings.
- **Choose your Music, Maps and Phone apps** — In Customise › Bar & dock › Dock apps, or hold the tile.
- **Switch layouts while driving** — The menu chip lists your saved layouts, and one tap applies one. Editing stays parked-only.
- **A handle on every live pane** — A grip on its top edge opens Change app, Full screen, Float, Swap and Close.
- **Weather while driving** — The weather sky keeps moving, at its slowest rate. Turn it off in Customise › Widgets.
- **Your accent everywhere** — Other accents no longer leave a green tinge. Green stays only for the call key, the good air quality dot and the live chip.
- **Widgets keep their size** — Dragging the divider beside a Live app moves widgets aside instead of squeezing them, and it stops with a soft bounce when there's no more room.
- **Phone card** — Finds the connected phone and shows its name, live.
- **Top strip connections** — The 4G, Wi-Fi and Bluetooth icons now show.
- **Wallpaper under the bar** — On DiLink 3 and 4, the wallpaper reaches the bottom edge behind the bar.
- **Widget Builder widgets on the home** — Tyres in your tyre unit with a Check tyres warning, plus the pedals, motor speeds, hazards, altitude and grade.
- **Live power reading** — The Power card and power widgets no longer stay at "–" on battery-electric cars, and update live.
- **Spanish** — The launcher's settings and home cards are now in Spanish.

#### ✨ New

- **New interface (experimental)** — An opt-in Simple view hides advanced settings, starting with Surveillance, and search follows it. Turn it on in Appearance.
- **Wake word switch** — Turn off "Listen for the wake word" on the Assistant page to use push-to-talk only, such as the steering-wheel voice button.
- **Driving resolution** — Record car-on clips at Native, 1920×1440, 1600×1200, 1280×960 or 960×720, with the bitrate scaled to match.
- **Recording engine** — Pick GPU or CPU on the Recording page's Quality tab, which shows the engine in use.
- **Assist-off while driving (DiLink 5)** — An opt-in applies your assist-off profile even when the car is already moving.
- **Parked impact on DiLink 5** — The parked impact watch now works with DiLink 5's single accelerometer.
- **Full cluster on more firmwares** — Two more firmwares get Custom Layouts' full cluster without the experimental opt-in.
- **Log archives** — Every restart of OverDrive's service keeps a dated, compressed copy of its log for 3 days.
- **Remote start in /status** — The status API reports the vehicle state and whether the car was started remotely.

#### ⚡ Optimizations

- **Fewer recording wake-ups** — The encoder and the disk writer wake only when there is work.
- **Lighter Sentinel** — Its object detector runs on one thread.

#### 🛠️ Fixes

- **BYD's camera view closes again** — The 360° and reverse view closes by itself after reverse, as before v68.
- **Cluster after ACC off** — BYD's ADAS box no longer stays over the custom layout's speed gauge after the car is switched off and on.
- **Atto 2 DM-i black cameras** — On BYD100F head units, parked Surveillance keeps the camera closed unless you opt in, which stops the cameras going black until a hard reset.
- **Sealion 7 speed and gear** — The overlay no longer drops speed and gear to "--" for 5–13 seconds while driving.
- **Sealion 7 walk-up unlock** — The car is no longer locked again a moment after a proximity unlock.
- **Sealion 7 door locks** — A lock or unlock waits for the car's own confirmation before falling back to BYD's cloud, and armed unlocks still use the cloud straight away.
- **Sealion 7 seat memory** — One recall at a time, and a sent recall no longer shows as failed. The Vehicle screen's seat-memory tiles show the car's real answer.
- **DiLink 5 mobile data** — Turning off Traffic Monitor also clears its saved mobile-data blocks, so apps get mobile data again.
- **Bluetooth automations** — Phone connected and disconnected rules now see the phone on the head unit.
- **Boot and power automations** — They no longer fire again when only OverDrive's service restarts.
- **Interrupted clips** — Clips cut short by a removed SD card or USB drive are recovered when it comes back.
- **OverDrive Map in panes** — A map in a launcher pane or a Custom Layouts slot follows the home's day and night.
- **OverDrive Map sheets** — On Android 10, the hazard, place and search sheets sit on OverDrive's bar and open fully.
- **Map widget with other apps** — A dashboard's map widget gives Waze and other map apps the whole widget.
- **Another app's cluster layout** — Custom Layouts leaves it alone, and the map page says when one is selected.
- **Rotate screen** — The command starts from the screen's real orientation, in key mapping and automations too.
- **Seat ventilation levels** — No longer offered on cars that can't report them.
- **Glass Music card** — Names the app a tap opens when nothing is playing.
- **Widget Builder on phones** — Editing holds still, scrolls and resizes, and the preview uses the car's Barlow font.

#### 🙏 Thanks

Special thanks to [Kiroha](https://github.com/Kiroha) for the new interface, the French and Spanish translations, clip recovery and the recording and Sentinel optimizations; [paalkr](https://github.com/paalkr) for driving resolution, the recording engine choice, the wake word switch, log archives and the automation and status fixes; [phantasma2983](https://github.com/phantasma2983) for the Sealion 7 lock, unlock and mobile data fixes; [batista16](https://github.com/batista16) for parked impact and assist-off while driving on DiLink 5; and [HTTPS1121](https://github.com/HTTPS1121) for the Hebrew translations.

### v69.0: Your Car Comes Alive on the Home Screen & 30+ Improvements

#### 🚗 Live Car Animations in OverDrive Launcher

The car on the OverDrive Launcher home now moves and lights up with your real car. Which parts move depends on your model.

- **Doors** — Open and close on the picture on the M6, Atto 2, Destroyer and Seal 6 GT (front doors).
- **Bonnet and boot** — Move on the M6, Atto 2, Seal 6 GT, Seagull and Destroyer.
- **Windows follow the car** — Each window shows how far it is open, in 5% steps (every model except the Atto 3 EVO).
- **Lamps** — Headlights, tail and brake lights, indicators, hazards and the reverse light light up as on the car.
- **The car turns to show you** — It rests on the driver's side and turns to whichever side is open.
- **Both sides open** — The picture takes turns showing each side, and says so.
- **Sunroof and top view** — On the Atto 3, Dolphin, Han, Tang, Seal U, Seal U DM-i and Destroyer, the car rises to a top view while the sunroof opens.
- **Charging light** — A glow, pulse rings and a sill light show on the car while it charges.
- **Charging card light** — In layouts without a car, the Charging card's bar lights up instead.
- **DC or AC, correctly** — The home and the widgets overlay now tell DC from AC charging reliably.
- **Light on the system** — Animations are prepared only while parked or charging, never while recording.
- **Off switch** — Turn it off in Customise > My car > Live car animations.

#### ✨ New

- **Max seat cooling** — Seats with a fourth cooling level now offer Max in Vehicle Control.
- **Italian** — The app, web pages and launcher are now fully translated into Italian.
- **Hide BYD's music card** — A new Custom Layouts switch keeps BYD's music card off the cluster.
- **Recording chips on the home** — Recording, microphone, clip and trip status now show on the OverDrive home.
- **Navigation keys placement** — Put the navigation keys on the left, the right or the driver's side.
- **Glass follows day and night** — Glass now turns light by day and dark at night.
- **Smarter Auto day/night** — It follows the car's own day/night mode first, then its light sensor.
- **D50F key-departure lock (experimental)** — Seal D50F owners can opt in to lock the car when the key leaves.
- **OverDrive Map, resized** — The turn card, ETA bar and keys now fit full screen, medium and small panes.
- **OverDrive Map in Glass** — Search, route options, stops and the map's buttons get the Glass look, by day and night.

#### ⚡ Optimizations

- **Faster colour changes** — A new paint shows on the launcher in about a second, not 20–30 seconds.
- **Fewer air-quality calls** — The Weather card skips the air-quality lookup while you hide air quality.

#### 🛠️ Fixes

- **Sealion 7 locking** — The swapped lock/unlock commands now apply only to the firmware confirmed on a car.
- **Home after a reboot** — The OverDrive Launcher comes back as home after a hard reboot.
- **Android 11 and later** — The bar editor and dock app launches now open on DiLink 4 and 5.
- **Add app on DiLink 4 and 5** — Adding an app to the home's own bar works again.
- **Apps in panes** — Apps open in their pane, come back when the pane shows, and restart if closed.
- **Dock and BYD's camera view** — The dock slides aside for reverse, side and radar camera views on DiLink 3.
- **Live PM2.5** — The cabin PM2.5 reading now updates during the drive, not just at start.
- **Air quality switch** — Hiding air quality now also hides PM2.5 in Clear and the Weather card's index.
- **Top strip in Clear** — Every Top strip switch now applies to Clear's header too.
- **Vehicle colour saves** — Colour and model picks made inside the app are saved again.
- **One car everywhere** — On DiLink 5, every screen now shows the same model and paint.
- **Paint on the right parts** — Lamps, chrome and cabin trim no longer take the body colour.
- **Atto 3 Evo** — Its body and paint now show, with darker tyres and rims.
- **Night all day** — Where sunset falls after midnight, the day no longer counts as night.
- **Overlays on the OverDrive home** — The voice pill, trip card and nav prompt follow the home's look.
- **Widgets out of the way** — Glass widgets no longer cover the OverDrive home or block the app drawer.
- **RoadSense on the home** — Its pill stays quiet on the home while idle, but still shows hazards.
- **Toasts placement** — Messages now sit clear of the home's bar and top strip.
- **Proximity unlock status** — An unlock you did yourself is no longer reported as done by OverDrive.
- **OverDrive Map on Android 10** — The bottom row no longer floats above OverDrive's bar.

### Earlier releases

- **v68.1** — Build Dashboards From Scratch, Recordings That Keep Their Sound & 15+ Improvements
- **v68.0** — AI-Designed Cluster Layouts, a Portrait Home Screen, Live Weather & 50+ Improvements
- **v67.0** — Meet OverDrive Launcher, a Home Screen Made for Your Car, Plus Navigator on the Head Unit & 60+ Improvements
- **v66.4** — Smoother DiLink 3 Recording, CarPlay on the Sealion 7 Cluster, Vietnamese & 30+ Improvements
- **v66.3** — Smarter Custom Layouts Traffic, Sealion 7 Fixes, Lighter DiLink 3 Recording & 80+ Improvements
- **v66.2** — Parked Impact Recording, Editable Climate Presets, Lighter Sentry & 50+ Improvements
- **v66.1** — CarPlay & Android Auto on the Cluster, Live ADAS on Custom Layouts, Blind Spot per Side & 130+ Improvements
- **v66.0** — Rebuilt Voice Assistant, Sealion 7 HDMI Projection, Dashcam View on the Timeline, Lower CPU Use & 160+ Improvements
- **v65.5** — Continuous Playback, Smoother DiLink 5 Layouts & 120+ Improvements
- **v65.4** — Calls Stay on Your Phone, Richer Custom Layouts & 80+ Fixes
- **v65.2** — Lighter Surveillance, Smoother Live View & 60+ Fixes
- **v65.0** — Take Control of Your Full Driver Cluster + Face ID Lock
- **v64.3** — Living Layouts & Drive-Start Fixes
- **v64.0** — Pick Your Dashboard or Build Your Own
- **v63.4.1** — Dashboard Builder
- **v63.1** — Service Mode, DVR Live View Fixes & More
- **v63.0** — Custom Layouts for the Driver Display, All Cameras + DVR & More
- **v62.0** — Recordings Timeline, DiLink 5 Fixes & More
- **v61.0** — ADB Recovery, DiLink 5 Controls & Projection, Range Calibration, Module Faults & Fixes
- **v60.4** — Watched Clips, Tailscale Hardening & Fixes
- **v60.3** — Factory DVR on the Web, Live View Actions & Fixes
- **v60.1** — Smart Recording Engine, Clip Timer & Fixes
- **v60.0** — Smoother Screen While Recording & Fixes
- **v59.0** — Redesigned Car App & Fixes
- **v58.3** — Sign-in Alerts, Deterrent Markers & Fixes
- **v58.1** — Signed-in Browsers, Sharper Recordings & Fixes
- **v58.0** — Trip Briefing, Cluster Layouts, HUD Navigation, New Widgets & Reliability Improvements
- **v57.0** — Widget Builder & New Navigation Map
- **v56.0** — Redesigned Web App & BlindSpot Recording
- **v55.0** — Proximity Lock/Unlock & Voice Assistant: Train Your Voice, Play Your Music
- **v54.0** — WireGuard Tunnel & Vehicle Setup
- **v53.1** — RoadSense Slope & Altitude, Atto 3 EVO 360 Camera
- **v53.0** — Hands-Free Voice & Floating Shortcuts
- **v52.0** — Widgets Your Way, Odometer & Local Charging Schedules
- **v51.2** — Local Vehicle Commands
- **v51.0** — Glass Widgets & BYD Shark 6
- **v50.0** — SafeKeep Cloud Backup
- **v49.0** — Parking Intelligence
- **v48.13** — DiLink 3.0 & 5.0 Fixes, Tailscale HTTPS
- **v48.0** — Camera Reliability, Telemetry & Projection
- **v47.0** — Redesigned In-Car Interface
- **v46.0** — Smarter AI Assistant & Faster DiLink 5 Cameras
- **v45.9** — Wi‑Fi Controls, IVI Reboot & Remote Back
- **v45.0** — BYD Sealion 7 & DiLink 5 Support
- **v44** — Bring Your Own AI Assistant
- **v43** — Remote Dev View
- **v42** — Saved Seat Positions
- **v41** — Live Cabin Audio
- **v40.2**
- **v40**
- **v39.1** — Improved System Performance, Manual Automations & DVR Stability
- **v39** — New Surveillance Engine
- **v38**
- **v37.2**
- **v37** — Dashboard Refresh, Lite Vehicle Controls & Simpler Camera Setup
- **v36** — Charging Tariffs, AC Switch-Off Timer & Cabin-Temperature Fixes

### v35.0 — July 2026: Blind-Spot Camera Fixes & Pick-Your-Overlay

**✨ New Features**
- **Blind-spot side/rear views** — Correct single-camera feed with per-side rotation, per-side screen position, and a fisheye-correction slider
- **Choose your overlay fields** — The burned-in overlay is now a checklist: keep the usual speed, gear, pedals, seatbelts, turn signals and timestamp, or add **battery %, 12V voltage, low/high beam, and GPS location**. Pick per recording type — trips/manual, surveillance, and OEM dashcam each have their own list
- **Overlay on surveillance too** — Sentry event clips can now carry the overlay (off by default), with its own separate field selection

**⚡ Optimizations & Fixes**
- **Blind-spot reliability** — Single-camera passthrough (sliders only affect the merged view), stripped release logs, and arming that a disable can't undo
- **HUD On/Off** *(speculative — please confirm on your car)* — The HUD on/off action now toggles the dedicated head-up-display power switch instead of just dropping brightness to zero, so "off" actually turns the HUD off
- **Bluetooth connect/disconnect triggers** *(speculative)* — Bluetooth connection state is now watched from the app and relayed to automations, so "when Bluetooth connects / disconnects" rules should fire
- **Bluetooth device-name condition** *(speculative)* — The connected phone's name is now populated alongside the connection state, so a "only while &lt;my phone&gt; is connected" condition can match
- **Play Video** *(speculative)* — Reworked how the video player is launched (and how the video button/key-mapping fires) to fix uploaded MP4s not starting on screen

---

### v34.0 — July 2026: Projection, Smarter Automations & Reliability Fixes

**✨ New Features**
- **Choose when Overdrive runs** — Pick "On & Off" (keeps watching while parked, the default) or "On Only" (fully shuts down when you park and starts back up when you switch the car on — no overnight battery use)
- **Low-power mode while parked** — Optional setting that drops the cameras to a low idle frame rate when nothing's happening and instantly ramps back to full quality on motion
- **Projection** — Cast an app to the driver cluster and see a live, draggable, resizable mirror of it on the main screen — tap and swipe the mirror to control it
- **On-screen messages** — New "Show Toast" and "Show Dialog" actions put a message on the screen from any automation or button, floating over whatever's on screen without taking over the car
- **Compare against a variable or another signal** — If / Else, Loop, and Wait-Until can now compare a value against one of your variables or against another live signal
- **Set a variable from the car's live state** — A "Set Variable" action can capture the current value of a signal into a variable to use later
- **Air recirculation control** — Switch the air intake between recirculate and fresh air from an automation or a mapped button

**⚡ Optimizations & Fixes**
- **Play Video works now** — Uploaded MP4 videos wouldn't start (from either an automation or a button); they now play correctly on screen
- **Seatbelt automations fire** — The driver/passenger belt state was read the wrong way and never updated. Fixed, with a de-glitch so a never-fastened passenger seat reads correctly
- **Cabin-temperature automations fire** — "Cabin temp" was reading the climate dial (your setpoint) instead of the measured cabin temperature. It now reads the real sensor
- **Double-tap bindings no longer trigger the single action** — More forgiving detection window, plus a new **Double-tap speed** slider on the Key Mapping page
- **Fold/unfold mirrors reliability** — Aligned the mirror-fold command with the reference behaviour so it reports success correctly
- **Ambient-light colour picker redesign** — Tap-to-pick swatch grid matching the Vehicle Control page, instead of a fiddly slider

---

### v33.1 — July 2026: Cast to the Cluster, More Automation Signals & Reliability Fixes

**✨ New Features**
- **Cast any app to the driver cluster** — A "Move app to display" automation/button can now send an app to the instrument cluster behind the wheel
- **Save reusable action groups from the app** — Build a named set of actions once, then run it from any automation or button, with a proper Groups tab
- **Lock and regen as triggers & conditions** — React to the car locking/unlocking, and to the energy-recuperation level (Standard / High / Max)
- **Block a button's single-click** — Optional per-binding setting so a double-press action isn't preceded by the button's normal single-click

**⚡ Optimizations & Fixes**
- **More triggers & conditions fire reliably** — Gear (incl. Park), seatbelt, drive/EV mode, hazards, high/low beam, auto-lights, incline and parking-radar were reading a stale value; they now update live
- **If / Else automations save correctly** — The "Otherwise" branch was being dropped on save; both branches now persist
- **Action groups save reliably** — Fixed a wiring bug that made every group save fail
- **Automation editor polish** — Consistent field widths, tidier action-group cards, cleaner condition value picker
- **Lower parked power use** — Fast pedal/steering polling now stops when the car is off

---

### v33.0 — July 2026: Programmable Automations, Full ADAS Control & More Ways to React

**✨ New Features**
- **Automations that can think** — Loops, an inline If / Else branch, number variables, and reusable action groups
- **Smarter conditions** — Nested AND / OR groups, and compare one live value against another (cabin vs outside temp)
- **One automation controls another** — enable/disable/toggle a rule from another. Name them, see how often each runs, and fire any from a mapped button
- **Full ADAS control** — blind-spot, traffic-sign, cross-traffic alert & brake, traffic-light, door-open & rear-collision warning, speed-limit, lane-keeping, forward-collision, hazards. Emergency Braking is re-arm-only, never off
- **More to control** — WiFi / Bluetooth / data, AC auto & fan-only, heated wheel, welcome & reading lights, ambient music, headlight level, media, volume, brightness, speak-aloud and app navigation
- **More to react to** — drive & EV/HEV mode, sunrise/sunset, date, rain-soon, an incoming call, and what the **parked camera** sees (person, vehicle or animal)
- **Home Assistant, both ways** — publish an MQTT message from a rule, and trigger a rule from an incoming one
- **Edit shared automations** — update a community automation you published in place, keeping its ratings and downloads

**⚡ Optimizations & Fixes**
- **Sounds and videos play now** — the Play Audio / Video actions were silent on many cars
- **Driver seat heating no longer also turns on the passenger seat**
- **Double-press-only buttons work again** — a single tap now passes through to the car's own function. **"Close all windows"** from a button works too
- **Door open/close automations work while parked** — no longer need the car on
- **Stability Control & wireless charging toggles fixed**; key mapping recovers faster after a dropped button-capture service

---

### v32.0 — July 2026: Camera Views, Your Own Sounds & Smarter Automations

**✨ New Features**
- **Show any camera on screen — on demand** — Front, rear, left, right or all-four, on the main infotainment screen or the instrument cluster, at the size and corner you pick. Fire it from an automation ("show rear on reverse") or a mapped button, with optional auto-hide
- **Play your own sounds and videos** — Upload MP3/WAV/MP4 to the new Audio Library, then play from an automation or button
- **Many more things your car can react to** — New triggers for accelerator/brake pressure, steering angle, indicators, the emergency alarm, tyre pressure/leak warnings, and your phone connecting over Bluetooth by name
- **Rules that know where you are** — A location trigger fires when you enter or leave a mapped Safe-Location zone. Zones now go as small as 15 m (was 50)
- **More you can control** — Cluster and head-up-display brightness, volume per channel, and brake pedal feel (Comfort/Sport)
- **Pause and wait in a routine** — Pause for a set time, or wait until a value is reached ("wait until stopped, then close windows")
- **Toggle with one button** — Mapped buttons can flip a setting on, then off on the next press

**⚡ Optimizations & Fixes**
- **Edit a key mapping in place** — Edit an existing binding instead of deleting and re-adding
- **Steering & pedal rules fire reliably** — Fixed the steering reading sticking at start-up, and stopped a momentary "unavailable" reading from firing a rule by mistake
- **Turn-signal rules don't flicker** while you wait to turn
- **EV / HEV switching hardened** — a guard ensures the powertrain only ever selects a valid mode
- **Fully translated** across all shipped languages

---

### v31.0 — July 2026: Community Automations, Ambient Automation, App Launcher & Live Deterrents

**✨ New Features**
- **Community Automations — browse, share and rate** — A new Community tab to discover automations other drivers built and add them with one tap (switched off, so you can review them first). Publish your own, rate the ones you like, and sort or filter by rating, adds or recency
- **Ambient light automation — and more ways to trigger** — Set the interior ambient light colour as an automation action, or straight from the Vehicle Control page. New triggers react to current speed, the time of day, and the day of the week — plus a copy button to duplicate an existing automation
- **Open any app — from an automation or a button** — Launch any installed app automatically when an automation fires, or bind it to a steering-wheel/dashboard button with Key Mapping
- **Horn and Flash on the live camera view** — Dedicated Horn and Flash buttons right on the live camera feed to deter anyone near your car
- **Separate MQTT heartbeat for parked, charging and normal** — Independent heartbeat sliders let you slow telemetry publishing right down when the car is parked or charging

---

### v30.2 — July 2026: Custom Key Mapping

**✨ New Features**
- **Key Mapping — make the car's buttons do what you want** — Rebind your steering-wheel and dashboard buttons. Capture a button (or type its code), pick single, double or long press, and choose what it does — lock or unlock, open the windows, tailgate, sunroof or sunshade, toggle climate, seat heating or cooling, daytime lights, flash the lights or find your car. Find it under **Vehicle → Key Mapping**
- **One button, a whole routine** — Chain several actions into a single press. One button can close the windows, lock the doors and switch to ECO — in order, every time
- **Switch drive and energy modes anywhere** — Change drive mode (ECO / Sport / Normal / Snow), powertrain (EV / HEV), energy recuperation and steering feel — as button mappings, automation actions, and from Home Assistant / MQTT
- **Run scripts and open apps automatically** — Bind a shell command to a button or fire one from an automation. Off by default behind a separate permission, with a clear warning before you turn them on

**⚡ Optimizations & Fixes**
- **Instant settings** — Key-mapping changes now take effect the moment you save
- **Fully translated** — Every new screen and label is available in all supported languages

---

### v30.0 — July 2026: Automation Support

**✨ New Features**
- **Automations — your car reacts on its own** — Build your own "when this, do that" rules. Pick a trigger from a vehicle event (power state, gear, battery level, windows and more), add conditions, and choose what happens — open or close the sunroof, sunshade or windows, switch lights or seat heating and cooling on, set the speed-limit warning, or send yourself a notification
- **Animals show up on the event timeline** — When the camera spots an animal, it now appears on the recording's timeline and subtitles alongside people and vehicles

**⚡ Optimizations & Fixes**
- **Smoother MQTT** — Optimizations so your car's data flows more reliably to Home Assistant and other tools
- **Better Brazilian Portuguese** — Cleaned up the Brazilian Portuguese (PT-BR) translations

---

### v29.0 — July 2026: Tune Each Camera, Catch Every Alert

**✨ New Features**
- **Separate quality for driving and surveillance** — Recording frame rate and video quality can now be set independently for the two modes
- **A history of every notification** — Notifications now have their own Log tab. Filter by date, category or severity, and tap an event alert to jump straight to its recording

**⚡ Optimizations & Fixes**
- **Correct charging power for plug-in hybrids** — Fixed the charging power reading on PHEVs
- **Turn-by-turn banner alignment** — Sorted out the alignment of the turn-by-turn navigation banner
- **Sharper surveillance detection** — Improved detection accuracy so the camera flags what matters and misses less
- **Live MQTT power draw** — Fixed MQTT power draw so it now updates live
- **Time to full charge no longer sticks** — Fixed the time-to-full-charge figure getting stuck on the dashboard

---

### v28.0 — June 2026: Charging History & Longer Clips

**✨ New Features**
- **Charging history and a dashboard card** — Overdrive now logs your charging sessions and shows a card with time to full charge and more
- **Longer event clips** — Recordings were fixed at 2 minutes; you can now choose 5 or 10 minutes too
- **Save places straight from the map** — Press and hold anywhere on the map to add that spot as a favourite

**⚡ Optimizations & Fixes**
- **More accurate trip distance** — Trips now use the car's own distance reading, falling back to GPS only when it isn't available
- **Fixed Driving DNA consistency** — Corrected the consistency score calculation
- **Fixed turn-by-turn on the cluster** — The navigation banner now shows correctly on the instrument cluster projection
- **Map settings without RoadSense** — You can open map settings without enabling RoadSense first
- **Correct update tags and version info**
- **Improved Surveillance recording and hero thumbnail generation accuracy**

---

### v27.0 — June 2026: Easier Recordings, Settings You Can Carry Over

**✨ New Features**
- **Find your clips faster, wherever they're saved** — Your recordings now show as simple chips so you can see at a glance where things are stored, and a filter lets you look through clips across all your storage in one place
- **Back up your settings and trips, your way** — Save all your Overdrive settings to one file and load them back whenever you need. Your trip info is there too, accessible from the car, the web app, or Telegram
- **Dial in how sensitive RoadSense is** — A new slider lets you turn speed breaker and pothole detection up or down to match your roads
- **Bring your trips back if your storage gets wiped** — Added a Trip Restore button so you can recover past trips instead of losing them

**⚡ Optimizations & Fixes**
- **Surveillance stays on with USB power off** — Fixed an issue where surveillance would quietly stop after a while when the USB power toggle was off
- **Telegram notifications work properly again**
- **Cleaner trip numbers for plug-in hybrids** — Two decimal places, and for PHEVs the start and end battery percentage
- **Correct battery health and energy for plug-in hybrids**
- **The map tells you why a search didn't work** — Clear reason instead of just "couldn't find a route"
- **Your location is up to date when you come back to the map**
- **Smoother position marker on the driver cluster** — The dot now glides along instead of hopping every second, following your car's own speed and braking
- **Sharper map on the driver cluster** — Now fills the whole cluster screen and reads clearly

---

### v26.0 — June 2026: Choose Your Updates — Alpha or Braveheart

**✨ New Features**
- **Two update channels — pick how new you like it** — Choose how updates reach your car from **Settings → About → Update channel**. Switch any time
  - **Alpha** — the stable release, recommended for everyday driving. Every version is kept here, so you can install any one you like
  - **Braveheart** — the latest and greatest, the moment it's ready. New features first, with the occasional rough edge
- **Send us a log when something goes wrong** — The app bundles up a diagnostic log (with personal info automatically removed) and gives you a short code to share on Discord, GitHub, or WhatsApp
- **Light or dark map, your call** — Switch the map between light and dark, or leave it on **Auto** to follow your app theme
- **Save your Home, Work, and favourite places** — Pin the places you drive to most and reach them in one tap
- **Pick up your trip where you left off** — Your destination and stops are still set when you come back to the map

**⚡ Optimizations & Fixes**
- **Lower CPU and GPU usage with Proximity Guard and Blind Spot on** — Cameras run at a low frame rate when nothing is happening, switching to full quality the moment there's an event
- **Live view runs at full quality only while open**
- **Cameras start only when the mode needs them**
- **Recording storage limit is now properly enforced** — Older recordings clear correctly once the storage limit is reached, including dashcam drive clips
- **Smooth location tracking on the map**
- **Re-routing keeps your stops**
- **Smoother, more reliable updating** — Installs and channel switches are dependable, and settings carry over cleanly
- **More accurate battery health on plug-in hybrids**
- **Fuel and total range now shown for plug-in hybrids**

---

### v25.0 — June 2026: Turn-by-Turn Navigation with RoadSense Hazards

**✨ New Features**
- **Turn-by-turn navigation, right on your dash** — Search for a place, pick your route, and follow clear guidance as you drive. You can send the map to your driver cluster so the road ahead stays in your line of sight
- **See road hazards along your route** — The map plots the speed breakers and potholes RoadSense knows about — yours and ones shared by other drivers. Tap any hazard to confirm or remove it
- **Chinese BYD cloud accounts now supported**

**⚡ Optimizations & Fixes**
- **Recording starts right away** — Fixed an uncommon case where recording could take a couple of minutes to kick in
- **Smoother, snappier screen** — Menus and animations on the head unit feel noticeably more fluid

---

### v24.0 — June 2026: Blind Spot View, Recording Layouts, Redesigned Dashboard

**✨ New Features**
- **Blind Spot — see alongside the car when you signal** — Flip on a turn signal and a floating window pops up with an intelligently blended view of that side of the car, merging the side and rear cameras into one wide, natural picture. Size it, pin it to any corner, and fine-tune it from **RoadSense → Blind Spot**
- **Choose what your recordings show** — A new recording layout option captures the forward dashcam view together with the full 360° camera feed
- **Redesigned web app dashboard** — Fresh, cleaner look that's easier to read at a glance

**⚡ Optimizations & Fixes**
- **Sharper road hazard detection** — RoadSense is better at spotting speed breakers and potholes
- **Accurate battery health for plug-in hybrids**
- **Web app fits your phone properly** — Pages adapt to portrait or landscape with nothing cut off

---

### v23.0 — June 2026: RoadSense, App Lock, Recording Modes from the Overlay

**✨ New Features**
- **RoadSense — get a heads-up before the bumps** — Your car learns the speed breakers and potholes on the roads you drive and warns you as you approach. Everything stays on your device by default; optionally share hazards with other drivers
- **App Lock with a PIN** — Set a PIN and the app asks for it before opening. Cameras, surveillance, and recordings keep running in the background as normal
- **Switch recording modes right from the overlay** — Change recording mode and start recording with a single tap

**⚡ Optimizations & Fixes**
- **More resilient recording** — No longer stops by itself in certain rare timing situations
- **Smoother telemetry overlay** — The speed/gear/GPS stamp burned into recordings is lighter on the system
- **Recordings now move in the right direction** — **Next** takes you to the newer recording and **Previous** to the older one
- **No more false charging alerts** — Fixed a bug that sent charging notifications every couple of hours

---

### v22.0 — June 2026: Fisheye Correction, Per-Camera Zoom, Location Search

**✨ New Features**
- **Fisheye correction for the cameras** — Straightens out the curve on the wide-angle cameras. Set independently for **Vehicle On** (driving) and **Vehicle Off** (parked) recordings
- **Zoom into a single camera** — Tap any camera to zoom in while the others stay where they are. Zoom level is remembered per camera
- **Search recordings by place** — Type a city, area, or landmark and the list filters as you type

**⚡ Optimizations & Fixes**
- **OEM Dashcam streaming fix** — Fixed the live stream not starting or freezing shortly after opening
- **Faster Recordings and Trips pages** — Both open noticeably quicker, especially on slower head units

---

### v21.0 — June 2026: OEM Dashcam Recording & Streaming

**✨ New Features**
- **OEM Dashcam recording — vehicle on** — The factory forward camera writes its own `dvr_*.mp4` clips alongside the panoramic dashcam. Pick **Continuous** or **Smart** from **Settings → Recording → Dashcam**
- **OEM Dashcam recording — vehicle off** — The same two modes apply to parked surveillance, with identical Safe Locations / Schedule / per-camera filters
- **OEM Dashcam streaming** — Stream the forward camera in real time over the web app, with streaming quality controlled separately from recording quality

**⚡ Optimizations & Fixes**
- **Place filter chips on landscape Recordings page** — The landscape head unit now gets the same chip-based filtering as portrait
- **Apply button drives all OEM and quality changes** — Codec, FPS, recording quality, and OEM mode pickers now wait for the Apply pill instead of saving on selection

---

### v20.0 — May 2026: In-Cabin Audio, Continuous Surveillance Recording

> **Important** — after installing this update, do a hard reboot by holding the Volume button for 5 seconds.

**✨ New Features**
- **In-cabin audio recording on every camera clip** — The cabin microphone is captured alongside video on Continuous, Drive, and Proximity Guard recordings. Off by default; toggle from **Settings → Recording → Cabin Audio**
- **Continuous Surveillance recording** — Keep recording the whole time the car is parked, not just when motion fires, with oldest segments rolling off automatically

**⚡ Optimizations & Fixes**
- **Zrok tunnel reachability fix** — Resolved a case where the tunnel could go silently unreachable after a network handover
- **Lower CPU + memory across ACC ON/OFF transitions**
- **Accurate SOH and kWh for PHEVs**
- **SD card detection edge cases** — Fixed mounts where the card was visible to the OS but the daemon reported "no card"
- **BYD Cloud account: country picker replaces region picker** — Korea now uses the right `-kr` host, and the Middle East / Africa node is exposed for the first time. **EU users — re-save your BYD Cloud settings**
- **"Bad magic: expected BGTB" sign-in error fixed**

---

### v19.0 — May 2026: Stutter-Free AI Recording, Richer MQTT, Dashboard Upgrades

**✨ New Features**
- **New optimized AI detection pipeline — zero stutters in recordings** — The encoder pipeline is now fully decoupled from AI inference, so freeze-and-skip frames are gone
- **MQTT payload now carries 60+ fields** — Automatically filtered by validity so consumers never see stale or sentinel values
- **Open / Close Trunk button on the Dashboard**
- **Mini map view on the Dashboard**
- **Draggable floating camera / location button** — Position is remembered between sessions

---

### v18.0 — May 2026: Screen Deterrent, Web Dashboard & USB Storage

**✨ New Features**
- **Screen Deterrent without cloud setup** — A visual deterrent that runs entirely on-device, no BYD Cloud account required. Set your own message, image, or animated GIF
- **Dashboard page in the web app** — Live position, lock / unlock / flash / find-car commands, and at-a-glance battery, range, 12V, ACC, network and lock-state metrics
- **USB Flash Drive as a storage option** — Auto-detects mounted volumes and falls back gracefully when the drive is unplugged

---

### v17.0 — May 2026: New FPS Controls, New Logo, Fullscreen Player

**✨ New Features**
- **Configurable recording frame rate (10 / 15 / 20 / 30 FPS)** — For both Normal and Surveillance recording, with dynamic quality scaling
- **Live streaming up to 30 FPS** — Streaming presets now reach the HAL ceiling (1280×960 @ 30 fps)
- **Brand-new OverDrive logo**
- **Fullscreen video player in Recordings**

**⚡ Optimizations & Fixes**
- **Better Thai (ไทย) translations**
- **THB added as a Trips currency**

---

### v15.0 — May 2026: A Whole New OverDrive

Android app + web companion rebuilt around how you actually use the car. Material 3.

**✨ New Features**
- **Hand-curated translations** — Every screen, button, alert, and the new theme picker / Telegram tier filter polished by hand
- **Real home screen** — Car at a glance, charging, last trip, surveillance, quick actions
- **Five sections, one tap each** — Dashboard · Recordings · Diagnostics · Integrations · Settings
- **Settings hub** — Recording, Surveillance, ABRP, MQTT, Telegram, Tailscale, Themes under one roof
- **Light · Dark · Auto themes** — "Auto" follows the head unit's day/night mode
- **Web companion redesign** — Themed Live View, redesigned Vehicle Control with a 3D viewport, and its own theme picker
- **Telegram severity filter** — Notice / Alert / Critical, with a clear "bot not paired" hint
- **Recordings, reimagined** — Grouped by date, count pills, share-on-tile, refined player

**⚡ Optimizations & Fixes**
- **First-load tunnel fix** — Shows last-known values and a "Stale / Disconnected" pill instead of going to "—"
- **Sharper surveillance thumbnails** — Static parked vehicles can no longer hijack a recording's hero thumbnail
- **Every event has a preview image**
- **"Check for updates" reliability** — Caps at 12s
- **Rotation-ready** — Layouts respond properly to portrait/landscape on the 15.6" display

---

### v14.2 — May 2026: Speak Your Language & More Vehicle Controls

**✨ New Features**
- **Multi-language support** — Every screen, button, alert, popup, push notification, and recording subtitle translated. Out of the box, OverDrive matches your car's language
- **More Vehicle Controls** — Seat Memory Positions (1 / 2 / 3), Daytime Running Lights (DRL), and Speed Limit Warning (SLW), alongside the existing lock, trunk, windows, AC, and seats

**⚡ Optimizations & Fixes**
- **Resolved install failures across several languages** — Character-encoding issues that broke the build on specific locales
- **Refreshed setup-wizard icons**
- **Map markers translated** — Tile labels stay in their local script
- **Sidebar layout robust to long translations**
- **Cleaner short-status words across locales**

---

### v14.0 — May 2026: Surveillance Revamp & Native Push

**✨ New Features**
- **Native Push Notifications** — Alerts straight from the car to your phone, no bot, no chat. Needs a Zrok reserved tunnel; open the URL on your phone, Add to Home Screen, hit **Enable**. Per-device, per-tier muting
- **Surveillance Overhaul** — Rebuilt around persistent **Actors** tracked across frames and cameras with class, peak severity, and proximity
  - **Three-tier severity** (Notice / Alert / Critical) on separate push channels
  - **Hero thumbnail per recording** at the peak-threat moment
  - **Per-segment heroes** for long events
  - **Cleaner copy** — proper plurals
  - **Two-stage banners** — quick text at start, rich banner at close
  - **Static-aware gate** — parked cars cap at NOTICE, still persons stay CRITICAL
- **Recording Library Redesign** — 2-col grid of 16:10 tiles with severity badges + actor pills, week-strip calendar
- **Web Events Filtering** — Three chip rows (What / Severity / Distance)
- **Sunshade Controls** on the Vehicle Control page

**⚡ Optimizations & Fixes**
- **Fixed Duplicate Recordings**
- **Fixed Broken Recordings** — Reliable across rapid ACC/gear transitions and SD card hiccups
- **Fixed Charging** — Indicator updates during active charging; kW reads true value

---

### v13.0 — May 2026: Tailscale Tunnel, More Vehicle Models & Window Levels

**✨ New Features**
- **Tailscale Tunnel Support** — A new remote-access option alongside Zrok and Cloudflared
- **New Vehicle 3D Models** — BYD Seal, Seal U, Seal U DM-i, Dolphin, Atto 3, Han, Tang, M6, Seagull, and Destroyer 05
- **Partial Window Controls** — Open or close each window to a chosen level (¼, ½, ¾, full)

**⚡ Optimizations & Fixes**
- **Fixed ACC Off / ACC On Recording**
- **3D Surround View Polished**
- **Lock/Unlock Status Reliability** — Now updates correctly even when the car is asleep, using BYD Cloud as a fallback

---

### v12 — May 2026: Vehicle Control, ROI Scheduling & Cloud Sync

**✨ New Features**
- **Vehicle Control Page** — Interactive dashboard featuring a 3D BYD Seal model with customizable body color, real-time remote controls (lock/unlock, trunk, windows, AC, seat heating/cooling via BYD Cloud + local HAL), live state sync with animated indicators, and an experimental 3D surround view using fisheye camera projection (might not work or lag)
- **Surveillance ROI & Schedule Selection** — Define regions of interest and time-based schedules for surveillance activation, reducing unnecessary recordings and false triggers
- **MQTT Listener Updates from BYD Cloud** — Real-time push notifications from BYD Cloud via MQTT subscription, enabling state sync

**⚡ Optimizations & Fixes**
- **Fixed Wrong Camera Bug** — Resolved camera feed mismatch issue; added manual camera ID selection option for vehicles with non-standard configurations
- **Improved Surveillance Accuracy** — Reduced false positives through refined motion detection and AI gating logic
- **Improved SOH Calculation** — Enhanced State of Health estimation logic with option to reset SOH for recalibration after battery service or firmware updates
- **Fixed No Video Signal in OEM Dashcam** — Resolved issue where the OEM dashcam feed would show no signal under certain initialization conditions

---

### v11 — May 2026: BYD Cloud Deterrent, Sentry Mode Alarm & Pipeline Fixes

**✨ New Features**
- **BYD Cloud Deterrent** — When surveillance detects a confirmed threat, OverDrive can now automatically flash the car's headlights or honk the horn via BYD's cloud API. Three modes available: Silent (record only), Flash Lights, and Horn + Lights. Recurring triggers every 15 seconds while motion continues
- **BYD Cloud Account Setup** — One-time setup in Surveillance Settings to connect your BYD app account. Supports all 14 overseas server regions (EU, India, Australia, Singapore, Brazil, Japan, Korea, Saudi Arabia, Turkey, Mexico, Indonesia, Vietnam, Norway, Uzbekistan). Credentials are stored locally on the device and never sent to any third-party server — all communication goes directly to BYD's official API
- **Native Bangcle Crypto Engine** — Full Java port of BYD's proprietary white-box AES encryption, based on the reverse engineering work by [Niek/BYD-re](https://github.com/Niek/BYD-re) and [jkaberg/pyBYD](https://github.com/jkaberg/pyBYD). Zero new dependencies — uses the existing OkHttp stack and Java crypto libraries. No Python runtime, no JavaScript bridge, no bloat
- **Test Connection Button** — Verify your BYD Cloud setup works by flashing the car's lights directly from the settings page

**⚡ Optimizations & Fixes**
- **Camera/Recording Pipeline Optimizations** — Reduced memory allocations and improved frame throughput in the GPU surveillance and recording pipelines
- **SOH & Charging Info Fixes** — Fixed State of Health and charging data not displaying correctly on some BYD models

---

### v10 — April 2026: Surveillance Overhaul, Camera Re-Config & MQTT SSL

**✨ New Features**
- **Camera Re-Configuration** — New setup flow to identify and assign the correct camera and video feeds for different BYD vehicles. Helps resolve mismatched or swapped camera inputs across trims and model years
- **Status Pill Overlay** — Persistent floating indicator showing real-time recording and trip status. Automatically hides when ACC is off to save resources, reappears when you start the car
- **MQTT SSL/TLS Support** — Secure connections to MQTT brokers now work properly. Home Assistant, Mosquitto with TLS, and other SSL-enabled brokers are fully supported
- **Surveillance Detection Overhaul** — Major rework of the motion detection pipeline:
  - Select any combination of cameras to trigger motion events
  - Improved detection algorithm with significantly fewer false positives
  - New filter settings for sensitivity, cooldown, and minimum motion area
  - Preset configurations (Parking, Outdoor, etc.) for quick setup

**⚡ Optimizations & Fixes**
- **BYD Camera "No Signal" Fix** — Resolved the native camera signal loss issue that could occur when OverDrive is running alongside the BYD dashcam
- **CPU Performance** — Reduced CPU cycles across the recording and surveillance pipeline, yielding roughly 10–15% lower CPU usage compared to the last release
- **Event Deletion** — Fixed a bug where automated event deletion was not properly removing files from storage
- **SOH & Energy Display** — Corrected State of Health estimation calculations, fixed kWh consumption showing incorrect values on trip details, and charging power now displays correctly

---

### v9 — April 2026: MQTT Telemetry, PHEV Support & Camera Reliability

**✨ New Features**
- **MQTT Telemetry** — Connect to up to 5 MQTT brokers to publish vehicle telemetry with configurable intervals, QoS, and proxy support. Full web UI with live status and telemetry preview, accessible from sidebar and Android drawer
- **PHEV & Sealion 6 DM-i Support** — Plug-in hybrids now show correct remaining kWh, charging power, and battery health
- **Terrain-Aware Driving Scores** — Driving DNA adjusts scoring thresholds based on GPS altitude (flat, hilly, climb, descent). Elevation visible on trip cards
- **Trip Consumption Display** — Average consumption (kWh/100km) in trip summaries and detail view, with %/100km fallback for PHEVs
- **Battery Health & SOH** — Battery health tracking with voltage history, cell temperatures, SOH estimation, and ABRP battery temperature uploads
- **Zrok Token Reset** — Zrok reserved tunnel token can now be reset directly from the UI
- **BYD Camera Arbitration** — OverDrive registers with the BYD camera service so the native dashcam no longer loses video signal

**🐛 Bug Fixes**
- Fixed "no video signal" on the native BYD AVM camera when OverDrive is running
- Fixed double-recording and streaming issues across drive mode switches and camera interruptions
- Fixed trips being lost on ACC OFF and improved trip distance accuracy with GPS fallback
- Fixed SOC reading wrong source, charging power showing 0 kW, and SOH estimation accuracy
- Fixed driving score penalties for one-pedal driving and smoothness jitter
- Fixed performance chart time filters affecting the wrong chart
- Fixed MP4 corruption on surveillance stop and video playback of deleted recordings
- Fixed surveillance toggle and sentry state management across reboots and mode changes
- Improved daemon stability — watchdog retries on transient crashes, fixed Telegram and Zrok launch issues

---

### v8 — April 2026: BYD Yuan Pro Support, Network Awareness & Sentry Reliability

**⚡ Network Display**
- Added a network status indicator on the left nav panel across all pages
- Displays WiFi SSID, IP address, or Mobile Data connectivity status
- Icon dynamically switches between WiFi, cellular, and disconnected states

**🚗 BYD Yuan Pro Support**
- Added full support for BYD Yuan Pro — sentry mode, surveillance, live streaming, ABRP telemetry, and all vehicle data features work out of the box

**🎥 Sentry**
- Fixed ACC status getting stuck on "ON" after turning off the car via BYD app
- Resolved a gap in power level detection where the ON → ACC transition during BYD app shutdown was not triggering sentry mode re-entry

**📹 Events & Recordings**
- Fixed events page showing deleted or inaccessible ghost recordings from unmounted SD card paths
- Videos that no longer exist on disk are now properly filtered out instead of showing as unplayable entries
- Eliminated duplicate entries when the same recording exists across SD card and internal storage

**🐛 Bug Fixes**
- 🔋 **ACC State Reliability:** Hardened the ACC state notification path so CameraDaemon always receives the correct state, even when surveillance is disabled or suppressed by safe zones
- 💾 **Storage Integrity:** Calendar date highlights and storage statistics now accurately reflect only readable, valid files on disk

---

### v7 — April 2026
- 🔓 Open sourced the project
- 🧹 Removed hardcoded credentials (keystore, VPS, VLESS, Zrok token)
- 🔧 Signing config now uses environment variables
- 🔐 VLESS proxy credentials replaced with placeholders
- 🛠️ Added `generate_safe_enc.py` helper for encrypting your own secrets
- 📄 Added comprehensive README with setup guide
- 📝 Added .gitignore for clean repo hygiene

### v1.0.0 — January 2026
- 🚀 Optimized pipeline: <28% CPU usage
- 🎯 Market first: Proximity recording using BYD radar sensors
- 📊 Real-time performance monitor
- 🛡️ Advanced Sentry Mode with motion detection
- 🤖 AI-powered object detection
- ☁️ 3 remote access options (LAN, Cloudflared, Zrok)
- 📱 Telegram bot notifications
- 🔧 ADB shell console
- 🌐 ISP blocklist bypass via BYD SIM
- 📹 H.265 (HEVC) codec support
- 📚 Recording library with calendar view

## License

Open source under MIT License. Most data stays on your car; see the [Privacy Policy](https://www.overdrive.qd.je/privacy/).

OverDrive's own code is MIT-licensed. Bundled third-party components (cloudflared,
zrok, sing-box, tailscale, YOLO11n, and others) remain under their own licenses —
see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

The **OverDrive Launcher**, which release builds bundle and install, is separate
proprietary software: © 2026 Yash Srivastava, trading as Irshsay, all rights reserved.
It is not covered by this repository's MIT licence. Its use is governed by the
[Terms of Service and End-User Licence](https://www.overdrive.qd.je/terms/).
