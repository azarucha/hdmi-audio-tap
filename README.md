# hdmi-audio-tap

Wireless audio from a game console's HDMI output to a pair of Amazon Echo speakers, at
low latency. No extra hardware, no cable between the rooms, and nothing that reimplements
a cloud or Bluetooth audio protocol.

The console plugs into a cheap Android projector. A small C program captures the
projector's HDMI audio at the ALSA layer and streams raw PCM over Wi-Fi in 5 ms UDP
packets. A small Java receiver on a Fire TV plays it back, and Amazon's built-in "Home
Theater" output sends it on to the Echo speakers in stereo.

The measured offset from picture to sound is about 230 ms end to end. About 200 ms of
that is the Echo's own output latency, which this project can't do anything about; the
capture, Wi-Fi and jitter-buffer path on top adds roughly 30 ms.

> This was built and runs entirely on my own devices, on my own home LAN, for
> interoperability and as a learning exercise. See [Security & scope](#security--scope).

---

## The problem

- A game console (a Nintendo Switch, later an Xbox One for cloud-streamed titles) sends
  picture and sound over HDMI into a budget projector (Magcubic L018, Allwinner H713,
  Android 11).
- The projector's own speakers are poor. The good speakers in the room are a stereo pair
  of Amazon Echos.
- The constraint: no cable may run between the rooms, only Wi-Fi. The Echos aren't
  AirPlay or Bluetooth receivers for arbitrary sources, and the projector has no HDMI-ARC.

So how do you get the console's HDMI audio onto the Echos, wirelessly, with low enough
latency to be playable?

## What didn't work (and why)

1. **Run the game on the Fire TV instead.** A Fire TV can output its own app audio to the
   Echos natively. But the title I wanted (GTA VI on Xbox One) is cloud-only and doesn't
   stream to Fire TV, PC or browser; it only runs on an Xbox console. Dead end for the
   actual use case.
2. **Capture the HDMI audio in software without root.** Android exposes an "HDMI input"
   record source, but on this projector every recordable device maps to an empty analog
   codec card. The real HDMI audio runs through a dedicated TV SoC path (`TridentALSA`)
   that bypasses the Android audio mixer, so an unprivileged app can't reach it.
3. **Bluetooth from the projector to an Echo.** The projector can send audio to a
   Bluetooth speaker, but pairing an Echo that sits in a stereo-pair or home-theater
   group never worked reliably.

## What finally worked

Two things did it.

1. **Root without flashing.** The projector's `init` loads `/oem/customer.prop` at boot,
   and `/oem` is a world-writable vfat partition. Dropping `ro.debuggable=1` there turns
   on `adb root` after the next reboot. That is full root with no bootloader unlock and no
   flashing, and it's reversible by deleting the file.
2. **The TV-chip audio only shows up in one HAL mode.** The HDMI audio is readable on ALSA
   card 4 (`TridentALSA`), device 0, but only when the audio HAL output is switched to
   `audio_devices_out_active=AUDIO_A2DP`. That mode also mutes the projector's own speaker,
   which is exactly what I want here.

From there, a self-built static `tinycap`-style reader (`hdmisend`) streams the PCM out
over the network.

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

I measured this with a differential method that needs no lab gear. Film the projector
screen and the Echo speakers together in a single phone video while tapping through a
console menu that clicks on each move. In the recording, line up each on-screen frame
change with its click in the audio track; the gap between them is the delay from picture
to sound. The phone's own audio/video offset cancels out, because the same camera
captures both events.

| Path segment | Approx. latency |
|---|---|
| Capture + Wi-Fi + jitter buffer (this project) | ~30 ms |
| Amazon Echo "Home Theater" output (fixed floor) | ~200 ms |
| **Total picture → sound** | **~230 ms** |

Fine for menus and open-world games, marginal for twitch shooters. The 200 ms floor is
Amazon's and can't be taken out of this path.

## Components

| File | Role |
|---|---|
| `src/hdmisend.c` | Projector-side sender. Reads ALSA card 4/0 via tinyalsa, sends 5 ms PCM UDP packets (`"HDA1"` magic + 32-bit sequence number), marks them DSCP EF for Wi-Fi WMM priority. |
| `src/FireRecv2.java` | Fire TV receiver. Runs via `app_process` (no app install). Adaptive jitter buffer (25→80 ms), packet-loss concealment, drift correction, auto-pause on silence so the Echos are released when idle. |
| `src/HdmiCap.java` | Helper run via `app_process`. Flips the projector audio HAL between `AUDIO_A2DP` (tap on, speaker muted) and `AUDIO_SPEAKER` (normal) through `AudioSystem.setParameters`. Also the original (superseded) AudioRecord-based capture probe. |
| `dietpi/echo-bridge.sh` | Orchestration daemon on the always-on DietPi: CEC source detection, root/keepalive for both ends, mode switching. |
| `dietpi/echo-bridge.service` | systemd unit for the above. |
| `src/stubs/`, `src/stub_snd.c` | Minimal compile-time stubs (Android framework + one tinyalsa plugin symbol) so the pieces build without the full SDK. |

## Build & run

See [`build/BUILD.md`](build/BUILD.md). In short:

- `hdmisend` is a static ARM binary, cross-compiled with Zig (`zig cc -target
  arm-linux-musleabihf`) against tinyalsa 2.0.0.
- `HdmiCap` and `FireRecv2` are compiled with JDK 17 against the stubs in `src/stubs/`,
  then dexed with D8. `app_process` runs the dex directly, so there's no APK or app
  install.

Deployment is just `adb push` of the artifacts to `/data/local/tmp` on each device; the
DietPi service wires it all together.

## Security & scope

- Built and run on my own devices, on my own home LAN, for interoperability and learning.
  Nothing impersonates a service, and no proprietary or encrypted protocol (such as
  Amazon's multiroom) is reimplemented. The Echos are fed through their own supported Fire
  TV "Home Theater" output.
- The setup needs network ADB left enabled on the projector and the Fire TV, and the
  projector runs rooted. On a shared or untrusted network that's a real risk, since anyone
  on the LAN could reach those devices. Keep it on a trusted home network, with guests on
  a separate guest SSID.
- The root method is fully reversible: delete `/oem/customer.prop` and reboot.

## License

MIT, see [`LICENSE`](LICENSE).
