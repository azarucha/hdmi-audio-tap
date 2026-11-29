/*
 * hdmisend - liest den HDMI-Ton vom TV-Chip des Beamers (ALSA Karte 4, Geraet 0)
 * und schickt ihn in kleinen, nummerierten UDP-Paketen an den Fire TV.
 *
 * Paket: 4 Byte Magic "HDA1", 4 Byte Sequenznummer (big endian), dann PCM
 *        (48 kHz, Stereo, S16LE), Standard 240 Frames = 5 ms = 960 Byte.
 *
 * Aufruf: hdmisend <ziel-ip> [port=5004] [frames_pro_paket=240] [karte=4] [geraet=0]
 */
#include <arpa/inet.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include <tinyalsa/asoundlib.h>

static volatile int running = 1;
static void stop(int s) { (void)s; running = 0; }

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "Aufruf: %s <ziel-ip> [port] [frames] [karte] [geraet]\n", argv[0]);
        return 1;
    }
    const char *ip = argv[1];
    int port   = argc > 2 ? atoi(argv[2]) : 5004;
    int frames = argc > 3 ? atoi(argv[3]) : 240;
    int card   = argc > 4 ? atoi(argv[4]) : 4;
    int dev    = argc > 5 ? atoi(argv[5]) : 0;

    signal(SIGINT, stop);
    signal(SIGTERM, stop);
    signal(SIGPIPE, SIG_IGN);

    struct pcm_config cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.channels = 2;
    cfg.rate = 48000;
    cfg.format = PCM_FORMAT_S16_LE;
    cfg.period_size = frames;
    cfg.period_count = 4;

    struct pcm *pcm = pcm_open(card, dev, PCM_IN, &cfg);
    if (!pcm || !pcm_is_ready(pcm)) {
        fprintf(stderr, "pcm_open %d/%d fehlgeschlagen: %s\n", card, dev, pcm ? pcm_get_error(pcm) : "?");
        return 2;
    }

    int sock = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in to;
    memset(&to, 0, sizeof(to));
    to.sin_family = AF_INET;
    to.sin_port = htons(port);
    if (inet_pton(AF_INET, ip, &to.sin_addr) != 1) { fprintf(stderr, "ungueltige IP\n"); return 3; }
    int tos = 0xb8; /* DSCP EF: im WLAN bevorzugt (WMM Voice) */
    setsockopt(sock, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));

    size_t bytes = (size_t)frames * 4;
    uint8_t *pkt = malloc(8 + bytes);
    memcpy(pkt, "HDA1", 4);
    uint32_t seq = 0;
    time_t last = time(NULL);
    unsigned long sent = 0, errs = 0;
    int peak = 0;

    fprintf(stderr, "hdmisend: Karte %d/%d -> %s:%d, %d Frames/Paket\n", card, dev, ip, port, frames);
    while (running) {
        if (pcm_read(pcm, pkt + 8, bytes) != 0) {
            errs++;
            fprintf(stderr, "pcm_read Fehler: %s\n", pcm_get_error(pcm));
            if (errs > 50) break;
            continue;
        }
        int16_t *s = (int16_t *)(pkt + 8);
        for (int i = 0; i < frames * 2; i++) { int v = s[i] < 0 ? -s[i] : s[i]; if (v > peak) peak = v; }
        uint32_t nseq = htonl(seq++);
        memcpy(pkt + 4, &nseq, 4);
        sendto(sock, pkt, 8 + bytes, 0, (struct sockaddr *)&to, sizeof(to));
        sent++;
        time_t now = time(NULL);
        if (now - last >= 10) {
            fprintf(stderr, "hdmisend: %lu Pakete, Spitze %d\n", sent, peak);
            peak = 0; last = now;
        }
    }
    pcm_close(pcm);
    close(sock);
    return 0;
}
