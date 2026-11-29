# hdmi-audio-tap

Wireless, low-latency audio from a game console's HDMI output to a pair of
Amazon Echo speakers — with **no new hardware, no cables between rooms, and no
cloud/Bluetooth audio protocol reimplementation.**

The console plugs into a cheap Android projector. A small C program captures the
projector's HDMI audio at the ALSA layer, streams raw PCM over Wi-Fi in 5 ms UDP
packets, and a tiny Java receiver on a Fire TV plays it out — which lands, in
stereo, on the Echo speakers via Amazon's built-in "Home Theater" output.

Measured end-to-end picture→sound offset: **~230 ms**, of which ~200 ms is
Amazon's own Echo output latency (not something this project can remove). The
added latency of the capture + Wi-Fi + jitter-buffer path is ~30 ms.

> This was built and runs entirely on my own devices, on my own home LAN, for
> interoperability and as a learning exercise. See [Security & scope](#security--scope).

---

## The problem

- A game console (Nintendo Switch; later an Xbox One for cloud-streamed titles)
  outputs picture **and** sound over HDMI into a budget projector
  (Magcubic L018, Allwinner H713, Android 11).
- The projector's own speakers are poor. The good speakers in the room are a
  stereo **pair of Amazon Echos**.
- Constraint: **no cable may run between rooms** — only Wi-Fi. The Echos are not
  AirPlay/Bluetooth receivers for arbitrary sources, and the projector has no
  HDMI-ARC.

So: how do you get the console's HDMI audio onto the Echos, wirelessly, with low
enough latency to play?

## What didn't work (and why)

1. **Run the game on the Fire TV instead** — a Fire TV can output its own app
   audio to the Echos natively. But the target title (GTA VI on Xbox One) is
   cloud-only and does **not** stream to Fire TV / PC / browser; it only runs on
   an Xbox console. Dead end for the actual use case.
2. **Capture the HDMI audio in software without root** — Android exposes an
   "HDMI input" record source, but on this projector every recordable device
   maps to an empty analog codec card. The real HDMI audio runs through a
   dedicated TV SoC path (`TridentALSA`) that bypasses the Android audio mixer.
   Nothing reachable as an unprivileged app.
3. **Bluetooth from the projector to an Echo** — the projector *can* send audio
   to a Bluetooth speaker, but pairing an Echo that's in a stereo-pair /
   home-theater group did not work reliably.

## The breakthrough

Two findings unlocked it:

1. **Root without flashing.** The projector's `init` loads `/oem/customer.prop`
   at boot, and `/oem` is a world-writable vfat partition. Dropping
   `ro.debuggable=1` there enables `adb root` on the next reboot — full root,
   no bootloader unlock, no flashing, fully reversible by deleting the file.
2. **The TV-chip audio only surfaces in a specific HAL mode.** The HDMI audio is
   readable on ALSA **card 4 (`TridentALSA`), device 0** — but only when the
   audio HAL output is switched to `audio_devices_out_active=AUDIO_A2DP`
   (which also mutes the projector's own speaker, exactly what we want).

From there, a self-built static `tinycap`-style reader (`hdmisend`) streams the
PCM out over the network.

## Architecture

```
  ┌───────────────┐  HDMI   ┌──────────────────────────────┐
  │ Game console  │────────▶│ Projector  (Magcubic L018)   │
  │ Switch / Xbox │         │ Allwinner H713, Android 11   │
  └───────────────┘         │  • rooted via /oem           │
                            │  • HAL → AUDIO_A2DP tap mode  │
                            │  • hdmisend (C, tinyalsa)     │
                            │    reads ALSA card 4 / dev 0  │
                            └───────────────┬──────────────┘
                                            │ UDP :5004
                                            │ raw PCM, 48 kHz/16-bit/stereo
                                            │ 5 ms packets, seq# + DSCP EF
                                            ▼  Wi-Fi
                            ┌──────────────────────────────┐
                            │ Fire TV Stick 4K Max         │
                            │  FireRecv2 (app_process)     │
                            │  • adaptive jitter buffer    │
                            │  • loss concealment, drift   │
                            │  • AudioTrack playback        │
                            └───────────────┬──────────────┘
                                            │ Amazon "Home Theater" output
                                            ▼
                            ┌──────────────────────────────┐
                            │ Echo stereo pair             │
                            └──────────────────────────────┘

  Orchestration: a DietPi box (always-on, different room) runs the systemd
  service echo-bridge.sh. It watches the projector's active HDMI-CEC source,
  enables the A2DP tap + hdmisend only when a console is active (not when the
  Fire TV itself is the source), keeps the Fire TV receiver alive, and
  re-establishes everything after a reboot.
```

## Latency

Measured with a **differential method that needs no lab gear**: film the
projector screen and the Echo speakers together with a single phone video while
tapping through a console menu that clicks on each move. In the recording, find
each on-screen frame change and its corresponding click in the audio track; the
offset between them is the picture→sound delay. The phone's own A/V offset
cancels out because both events are captured by the same camera.

| Path segment | Approx. latency |
|---|---|
| Capture + Wi-Fi + jitter buffer (this project) | ~30 ms |
| Amazon Echo "Home Theater" output (fixed floor) | ~200 ms |
| **Total picture → sound** | **~230 ms** |

Fine for menus and open-world games; marginal for twitch shooters. The ~200 ms
floor is Amazon's and cannot be removed from this path.

## Components

| File | Role |
|---|---|
| `src/hdmisend.c` | Beamer-side sender. Reads ALSA card 4/0 via tinyalsa, sends 5 ms PCM UDP packets (`"HDA1"` magic + 32-bit sequence number), marks them DSCP EF for Wi-Fi WMM priority. |
| `src/FireRecv2.java` | Fire TV receiver. Runs via `app_process` (no app install). Adaptive jitter buffer (25→80 ms), packet-loss concealment, drift correction, auto-pause on silence so the Echos are released when idle. |
| `src/HdmiCap.java` | Helper run via `app_process`. Flips the projector audio HAL between `AUDIO_A2DP` (tap on, speaker muted) and `AUDIO_SPEAKER` (normal) through `AudioSystem.setParameters`. Also the original (superseded) AudioRecord-based capture probe. |
| `dietpi/echo-bridge.sh` | Orchestration daemon on the always-on DietPi: CEC source detection, root/keepalive for both ends, mode switching. |
| `dietpi/echo-bridge.service` | systemd unit for the above. |
| `src/stubs/`, `src/stub_snd.c` | Minimal compile-time stubs (Android framework + one tinyalsa plugin symbol) so the pieces build without the full SDK. |

## Build & run

See [`build/BUILD.md`](build/BUILD.md). In short:

- `hdmisend` — cross-compiled static ARM binary with **Zig** (`zig cc -target
  arm-linux-musleabihf`) against **tinyalsa 2.0.0**.
- `HdmiCap` / `FireRecv2` — compiled with **JDK 17** against the stubs in
  `src/stubs/`, then dexed with **D8** (`app_process` runs the dex directly, so
  no APK/app install is needed).

Deployment is just `adb push` of the artifacts to `/data/local/tmp` on each
device; the DietPi service wires it all together.

## Security & scope

- Built and run on **my own devices, on my own home LAN**, for interoperability
  and learning. No service was impersonated and no proprietary/encrypted
  protocol (e.g. Amazon's multiroom) was reimplemented — the Echos are fed
  through their own supported Fire TV "Home Theater" output.
- The setup **requires network ADB to stay enabled** on the projector and Fire
  TV, and the projector runs **rooted**. On a shared or untrusted network that
  is a real risk: anyone on the LAN could reach those devices. Keep it to a
  trusted home network (guests on a separate guest SSID).
- The root method is fully reversible: delete `/oem/customer.prop` and reboot.

## License

MIT — see [`LICENSE`](LICENSE).
