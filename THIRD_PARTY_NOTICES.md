# Third-Party Notices

OverDrive's own source code is licensed under the MIT License (see [LICENSE](LICENSE)).
The MIT license applies **only** to OverDrive's own code. The application bundles and
distributes the third-party components listed below, each of which remains under its
own license — those licenses, not MIT, govern those components.

## Bundled native binaries (`app/src/main/jniLibs/`)

| Component | Upstream | Version | License | Modified? |
|-----------|----------|---------|---------|-----------|
| cloudflared | https://github.com/cloudflare/cloudflared | based on 2025.7.0 | Apache-2.0 | **Yes** — see "Modifications" below |
| zrok | https://github.com/openziti/zrok | based on v1.1.x | Apache-2.0 | **Yes** — see "Modifications" below |
| sing-box | https://github.com/SagerNet/sing-box | see upstream | **GPL-3.0-or-later** | No |
| tailscale | https://github.com/tailscale/tailscale | v1.106.7 | BSD-3-Clause | **Yes** — see "Modifications" below |
| wgproxy (`libwireguard.so`) | OverDrive's own [`tools/wireguard`](tools/wireguard), built on [wireguard-go](https://git.zx2c4.com/wireguard-go) | pinned in `tools/wireguard/go.mod` | MIT (OverDrive code and wireguard-go); bundles gVisor netstack (Apache-2.0) and golang.org/x/{crypto,net,sys,time} (BSD-3-Clause) | No — upstream modules are used unmodified |

## Java libraries

| Component | Upstream | Version | License | Modified? |
|-----------|----------|---------|---------|-----------|
| SMBJ | https://github.com/hierynomus/smbj | 0.14.0 | Apache-2.0 | No |

## Machine-learning models (`app/src/main/assets/models/`)

| Component | Upstream | License |
|-----------|----------|---------|
| YOLO26n (`yolo26n.tflite`, 640×480 export) | https://github.com/ultralytics/ultralytics | **AGPL-3.0** |

## Native libraries linked into the app

| Component | Upstream | License |
|-----------|----------|---------|
| OpenCV | https://github.com/opencv/opencv | Apache-2.0 |
| OpenH264 | https://github.com/cisco/openh264 | BSD-2-Clause |
| LiteRT (formerly TensorFlow Lite) | https://github.com/google-ai-edge/LiteRT | Apache-2.0 |
| Filament and gltfio (official builds: Custom Layouts' car renderer) | https://github.com/google/filament | Apache-2.0 |

## 3D car models

The BYD car models (`app/src/main/assets/web/shared/models/seal.glb`, and the ones core downloads from the
`models-v1` release) are by **Ddiaz Design** (https://sketchfab.com/ddiaz-design) on Sketchfab, licensed under
**CC-BY-NC-SA-4.0** (https://creativecommons.org/licenses/by-nc-sa/4.0/). OverDrive changed them: they are
converted and compressed (glTF-Transform, Draco), their paint is recoloured, and still images are rendered from
them on the head unit. The changed models and the images are shared under the same license, and may not be used
commercially.

| Used for | Title | Source |
|----------|-------|--------|
| Seal, Shark | 2024 BYD Seal | https://sketchfab.com/3d-models/2024-byd-seal-2e82d2aaaa3d47debf39b1160d3fe376 |
| Sealion 7 | 2024 BYD Sealion 7 | https://sketchfab.com/3d-models/2024-byd-sealion-7-4eb4a93ae47b47f4b213dd89a0ad89f0 |
| Seal U | 2024 BYD Seal U | https://sketchfab.com/3d-models/2024-byd-seal-u-dda5d96fa79e42c290a279168126f247 |
| Seal U DM-i | 2024 BYD Seal U DM-i | https://sketchfab.com/3d-models/2024-byd-seal-u-dm-i-e3a2ef09dcc547ccafe1687328ec05f0 |
| Dolphin | 2024 BYD Dolphin | https://sketchfab.com/3d-models/2024-byd-dolphin-e8f3cf54c0e545b1b290d7a55ca77fca |
| Atto 3 | 2024 BYD Atto 3 | https://sketchfab.com/3d-models/2024-byd-atto-3-f7ef899186d445d48e4781ddfc84fddc |
| Atto 2 | 2024 BYD Atto 2 | https://sketchfab.com/3d-models/2024-byd-atto-2-2e04b67017ed49e982a1f0737eb7f0ae |
| Han | 2022 BYD Han EV (facelift) | https://sketchfab.com/3d-models/2022-byd-han-ev-facelift-98b9fdf30fc742f39b8600f2cd3f4b49 |
| Tang | 2024 BYD Tang | https://sketchfab.com/3d-models/2024-byd-tang-0af7ffe7b3b64d7fb9e31d4f1bac10c1 |
| M6 | 2024 BYD M6 | https://sketchfab.com/3d-models/2024-byd-m6-f388872a6cf744c4a75607b003fd7fcb |
| Seagull | 2024 BYD Seagull | https://sketchfab.com/3d-models/2024-byd-seagull-7ffd92188fcd43429545e5e0b12c416c |
| Destroyer 05 | 2025 BYD Seal 5 DM-i (Chazor King Destroyer 05) | https://sketchfab.com/3d-models/2025-byd-seal-5-dm-i-chazor-king-destroyer-05-c3bdefa332384e95a9fd249d0abb25c3 |

## Fonts

| Component | Upstream | License |
|-----------|----------|---------|
| Barlow 500, 600, 700 (the glass widgets and the launcher), Copyright 2017 The Barlow Project Authors | https://github.com/jpt/barlow | SIL OFL 1.1 — full text shipped as `glass/OFL.txt` |

## Modifications (Apache-2.0 §4(b) notice of changes)

The following components were modified from their upstream sources:

- **cloudflared** — added a proxy-aware edge dialer that routes the tunnel's edge
  connection through a SOCKS5/HTTP proxy read from the environment
  (`edgediscovery/dial.go`). This lets the tunnel operate on restricted networks.
- **zrok** — added a SOCKS5 proxy and DNS override path for Android / restricted
  networks, selected via the `ALL_PROXY` / `HTTPS_PROXY` / `HTTP_PROXY` environment
  variables (`cmd/zrok/main.go`).
- **tailscale** — three changes, all for running on an Android head unit.
  (1) The local API speaks loopback TCP instead of a unix socket
  (`safesocket/unixsocket.go`, `ipn/ipnauth/*`): tailscaled runs as the shell uid
  here while its clients run as app uids, and no directory is both shell-writable
  and app-readable. (2) The ACME client asks public resolvers when Android's own
  can't be asked (`feature/acme/certstore.go`): Android has no `/etc/resolv.conf`,
  so certificate issuance would fail at the ACME directory's name. (3) Connections
  from the tailnet to a port that isn't published through Serve are refused
  (`wgengine/netstack/netstack.go`) instead of reaching the device's loopback,
  where OverDrive's servers trust local callers.
  All are kept in `tools/patches/tailscale-tcp-socket.patch` and applied by
  `tools/build-libtailscale.sh`, which also records the build tags and target.

## Source-derived work

- **Bangcle / white-box AES port** — derived from reverse-engineering work by
  [Niek/BYD-re](https://github.com/Niek/BYD-re) and
  [jkaberg/pyBYD](https://github.com/jkaberg/pyBYD).
- **Draco decoder** — official builds carry OverDrive's own Kotlin decoder for Draco-compressed car models. It
  was written from the Draco bitstream specification while consulting Google's reference decoder
  ([google/draco](https://github.com/google/draco), Copyright 2017 The Draco Authors, Apache-2.0), so it is
  treated as derived from it under Apache-2.0. The web UI bundles Draco's own decoder, unmodified
  (`app/src/main/assets/web/shared/vendor/draco/`, Apache-2.0).

## Corresponding source (copyleft components)

**sing-box** is licensed under **GPL-3.0-or-later** and **YOLO26n** under **AGPL-3.0**.
Their complete corresponding source (including any modifications, if applicable) is
available from the upstream projects linked above.

**Written offer:** for three years from the date of distribution, the maintainer will,
on request, provide the complete corresponding source code for the GPL-3.0 and AGPL-3.0
components as bundled in any given OverDrive release. Contact the maintainer via the
channels in [SECURITY.md](SECURITY.md) or the [Discord server](https://discord.gg/PZutk9fg4h).

The full text of each license (GPL-3.0, AGPL-3.0, Apache-2.0, BSD-2-Clause,
BSD-3-Clause, CC-BY-NC-SA-4.0, OFL-1.1) is available from the respective upstream repositories.
