# Build

Three artifacts are produced from this repo. None of them is checked in —
only source is. All builds run on a normal PC (developed on Windows, but the
commands are the same on Linux/macOS).

## Dependencies (fetched separately, not vendored)

| Tool | Version used | Why |
|---|---|---|
| [Zig](https://ziglang.org/download/) | 0.17.1 | `zig cc` is a drop-in cross-compiler for the projector's ARM/musl target — no Android NDK needed. |
| [tinyalsa](https://github.com/tinyalsa/tinyalsa) | 2.0.0 | ALSA PCM access for `hdmisend`. |
| [Microsoft OpenJDK](https://learn.microsoft.com/java/openjdk/download) | 17 | Compile the Java helpers. |
| [D8 / r8](https://maven.google.com/web/index.html#com.android.tools:r8) | 8.x | Turn `.class` files into a `.dex` that `app_process` can run directly. |

## 1. `hdmisend` (beamer sender, ARM Linux)

Static binary, so it needs nothing installed on the projector:

```sh
zig cc -target arm-linux-musleabihf -mcpu=cortex_a7 -static -O2 \
    -I <tinyalsa>/include \
    -o hdmisend \
    src/hdmisend.c \
    <tinyalsa>/src/pcm.c <tinyalsa>/src/pcm_hw.c <tinyalsa>/src/limits.c \
    src/stub_snd.c
```

`src/stub_snd.c` supplies the one tinyalsa plugin symbol we don't use, so the
plugin sources can be left out of the link.

## 2. `HdmiCap` and `FireRecv2` (dex, run via app_process)

Compiled against the minimal Android stubs in `src/stubs/` (so no `android.jar`
is required), then dexed:

```sh
# compile the stubs, then each helper against them
javac --release 8 -d out/stubs $(find src/stubs -name '*.java')
javac --release 8 -cp out/stubs -d out/cls src/HdmiCap.java
javac --release 8 -cp out/stubs -d out/cls src/FireRecv2.java

# dex (min-api 25/30 is fine; --no-desugaring keeps it simple)
java -cp r8.jar com.android.tools.r8.D8 --release --min-api 30 \
    --no-desugaring --output out/hdmicap  out/cls/HdmiCap*.class
java -cp r8.jar com.android.tools.r8.D8 --release --min-api 25 \
    --no-desugaring --output out/firerecv out/cls/FireRecv2*.class
# -> out/hdmicap/classes.dex  (rename to hdmicap.dex)
# -> out/firerecv/classes.dex (rename to firerecv2.dex)
```

The stubs are compile-time only — at runtime the real Android framework classes
are used. `app_process` runs a bare `dex` with no APK, which is why these are
`.dex` files and not an installed app.

## Deploy

```sh
# projector (rooted, adb root)
adb push hdmisend     /data/local/tmp/
adb push hdmicap.dex  /data/local/tmp/
# fire tv
adb push firerecv2.dex /data/local/tmp/
```

Then install `dietpi/echo-bridge.sh` to `/usr/local/bin/` and
`dietpi/echo-bridge.service` to `/etc/systemd/system/` on the orchestrator and
`systemctl enable --now echo-bridge`. Edit the IP addresses at the top of
`echo-bridge.sh` to match your LAN.
