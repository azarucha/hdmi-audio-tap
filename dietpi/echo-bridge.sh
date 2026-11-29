#!/bin/bash
# echo-bridge: Konsolen-Ton (Xbox/Switch am Beamer-HDMI) per WLAN auf die Echos.
#   Beamer (gerootet) greift den HDMI-Ton vom TV-Chip ab (hdmisend)
#   -> UDP -> Fire TV (FireRecv2) -> Echo-Stereopaar (Heimkino-Ausgang).
# Laeuft als systemd-Dienst auf dem DietPi und haelt beide Enden am Leben.

BEAMER=192.168.2.32:5555
FIRETV=192.168.2.33:5555
FIRE_IP=192.168.2.33
PORT=5004
INTERVAL=3

log() { echo "$(date '+%F %T') $*"; }
ab()  { timeout 15 adb -s "$BEAMER" "$@" 2>/dev/null; }
af()  { timeout 15 adb -s "$FIRETV" "$@" 2>/dev/null; }

set_out() {   # AUDIO_A2DP (Abgriff an, Beamer-Lautsprecher stumm) | AUDIO_SPEAKER (normal)
    ab shell "CLASSPATH=/data/local/tmp/hdmicap.dex app_process / HdmiCap set audio_devices_out_active=$1" >/dev/null
    log "Beamer-Audioausgang -> $1"
}

state=init
lastkey=""

while true; do
    adb connect "$BEAMER" >/dev/null 2>&1
    adb connect "$FIRETV" >/dev/null 2>&1

    # --- Beamer: Root sicherstellen (nach Neustart laeuft adbd erst ohne Root) ---
    if [ "$(ab shell id -u | tr -d '\r')" != "0" ]; then
        if ab shell true; then
            log "Beamer: adb root"
            ab root >/dev/null; sleep 4; adb connect "$BEAMER" >/dev/null 2>&1
        fi
        sleep "$INTERVAL"; continue
    fi

    # --- Fire TV: Empfaenger sicherstellen ---
    if af shell true; then
        if ! af shell 'for p in $(pidof app_process); do grep -q FireRecv2 /proc/$p/cmdline && echo yes; done' | grep -q yes; then
            af shell "CLASSPATH=/data/local/tmp/firerecv2.dex setsid nohup app_process / FireRecv2 $PORT 18 25 80 >/data/local/tmp/firerecv2.log 2>&1 </dev/null &"
            log "Fire TV: Empfaenger gestartet"
        fi
    fi

    # --- Beamer: Laeuft gerade eine Konsole am HDMI-Eingang? ---
    info=$(ab shell 'dumpsys activity activities | grep -m1 mResumedActivity; echo HAL=$(pidof android.hardware.audio.service); dumpsys hdmi_control | grep -E "mActiveSource|display_name"' | tr -d '\r')
    resumed=$(echo "$info" | grep -m1 mResumedActivity)
    hal=$(echo "$info" | sed -n 's/^HAL=//p')
    la=$(echo "$info" | sed -n 's/.*mActiveSource: (0x\([0-9a-fA-F]*\),.*/\1/p' | head -1)
    name=""
    [ -n "$la" ] && name=$(echo "$info" | grep -i "logical_address: 0x$la " | sed -n 's/.*display_name: \(.*\) power_status.*/\1/p' | head -1)

    want=off
    if echo "$resumed" | grep -q "com.softwinner.awlivetv"; then
        if ! echo "$name" | grep -qiE "fire|amazon|aft"; then want=on; fi
    fi

    if [ "$want" = on ]; then
        key="$resumed|$hal|$la"
        if [ "$state" != on ] || [ "$key" != "$lastkey" ]; then
            log "Konsole aktiv: '${name:-unbekannt}' -> Abgriff an"
            set_out AUDIO_A2DP
            lastkey="$key"
        fi
        if [ -z "$(ab shell pidof hdmisend | tr -d '\r')" ]; then
            ab shell "setsid nohup /data/local/tmp/hdmisend $FIRE_IP $PORT 240 >/data/local/tmp/hdmisend.log 2>&1 </dev/null &"
            log "Beamer: Sender gestartet"
        fi
        state=on
    else
        if [ "$state" != off ]; then
            pid=$(ab shell pidof hdmisend | tr -d '\r')
            [ -n "$pid" ] && ab shell "kill $pid"
            set_out AUDIO_SPEAKER
            log "keine Konsole aktiv (Quelle: '${name:-?}') -> Abgriff aus"
            state=off; lastkey=""
        fi
    fi
    sleep "$INTERVAL"
done
