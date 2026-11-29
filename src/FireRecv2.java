import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.media.AudioTrack;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;

/**
 * Empfaenger fuer hdmisend-Pakete ("HDA1" + Sequenznummer + PCM 48k/Stereo/S16LE).
 * Jitterpuffer mit Ziel-Fuellstand, Verlustverdeckung, Drift-Ausgleich und
 * Pause bei Stille (gibt den Echo-Ausgang frei, wenn nichts kommt).
 *
 *   CLASSPATH=/data/local/tmp/firerecv2.dex app_process / FireRecv2 [port=5004] [gain_dB=18] [ziel_ms=25] [max_ms=80]
 */
public class FireRecv2 {
    static final String PKG = "com.android.shell";
    static final int SR = 48000;

    static class FakeContext extends ContextWrapper {
        FakeContext(Context base) { super(base); }
        @Override public String getPackageName() { return PKG; }
        @Override public String getOpPackageName() { return PKG; }
        @Override public Context getApplicationContext() { return this; }
    }

    static void log(String s) { System.err.println("[firerecv2] " + s); System.err.flush(); }

    static void setField(Class<?> c, Object o, String name, Object v) throws Exception {
        Field f = c.getDeclaredField(name); f.setAccessible(true); f.set(o, v);
    }

    static void prepareProcess() throws Exception {
        Looper.prepareMainLooper();
        Class<?> atc = Class.forName("android.app.ActivityThread");
        Constructor<?> c = atc.getDeclaredConstructor(); c.setAccessible(true);
        Object at = c.newInstance();
        setField(atc, null, "sCurrentActivityThread", at);
        Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
        Constructor<?> ac = abd.getDeclaredConstructor(); ac.setAccessible(true);
        Object bd = ac.newInstance();
        ApplicationInfo ai = new ApplicationInfo(); ai.packageName = PKG;
        setField(abd, bd, "appInfo", ai);
        setField(atc, at, "mBoundApplication", bd);
        Method gsc = atc.getDeclaredMethod("getSystemContext"); gsc.setAccessible(true);
        Context sys = (Context) gsc.invoke(at);
        Application app = new Application();
        Method abc = ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        abc.setAccessible(true);
        abc.invoke(app, new FakeContext(sys));
        setField(atc, at, "mInitialApplication", app);
    }

    // ---- Jitterpuffer (Ringpuffer nach Sequenznummer) ----
    static final int SLOTS = 256;
    static final byte[][] slot = new byte[SLOTS][];
    static final int[] slotLen = new int[SLOTS];
    static final long[] slotSeq = new long[SLOTS];
    static long highest = -1;          // hoechste empfangene Sequenz
    static long lastRx = 0;
    static long rxPkts = 0, latePkts = 0;
    static volatile boolean resync = false;

    static int idx(long q) { return (int) Math.floorMod(q, (long) SLOTS); }

    public static void main(String[] a) throws Exception {
        final int port = a.length > 0 ? Integer.parseInt(a[0]) : 5004;
        final double gainDb = a.length > 1 ? Double.parseDouble(a[1]) : 18.0;
        final int targetMs = a.length > 2 ? Integer.parseInt(a[2]) : 25;
        final int maxMs = a.length > 3 ? Integer.parseInt(a[3]) : 80;
        final int gain = (int) Math.round(Math.pow(10, gainDb / 20.0) * 256);
        for (int i = 0; i < SLOTS; i++) { slot[i] = new byte[4096]; slotSeq[i] = -1; }

        prepareProcess();

        final DatagramSocket s = new DatagramSocket(null);
        s.setReuseAddress(true);
        s.setReceiveBufferSize(65536);
        s.bind(new InetSocketAddress(port));
        s.setSoTimeout(500);

        // Empfangs-Thread
        Thread rx = new Thread(new Runnable() { public void run() {
            byte[] buf = new byte[4200];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            while (true) {
                try { s.receive(p); } catch (SocketTimeoutException e) { continue; } catch (Exception e) { log("rx: " + e); continue; }
                int n = p.getLength();
                if (n < 12 || buf[0] != 'H' || buf[1] != 'D' || buf[2] != 'A' || buf[3] != '1') continue;
                long seq = ((buf[4] & 0xffL) << 24) | ((buf[5] & 0xffL) << 16) | ((buf[6] & 0xffL) << 8) | (buf[7] & 0xffL);
                int len = (n - 8) & ~3;
                synchronized (slot) {
                    if (highest >= 0 && (seq + 1000 < highest || seq > highest + 100000)) { // Sender neu gestartet
                        highest = -1;
                        for (int i = 0; i < SLOTS; i++) slotSeq[i] = -1;
                        resync = true;
                    }
                    if (highest >= 0 && seq < highest - SLOTS / 2) { latePkts++; continue; }
                    int k = idx(seq);
                    System.arraycopy(buf, 8, slot[k], 0, len);
                    slotLen[k] = len; slotSeq[k] = seq;
                    if (seq > highest) highest = seq;
                    lastRx = System.currentTimeMillis(); rxPkts++;
                    slot.notifyAll();
                }
            }
        }});
        rx.setDaemon(true);
        rx.start();
        log("lausche auf UDP " + port + ", gain " + gainDb + " dB, Ziel " + targetMs + " ms, max " + maxMs + " ms");

        int min = AudioTrack.getMinBufferSize(SR, 12, 2);
        AudioTrack t = null;
        long next = -1;                 // naechste abzuspielende Sequenz
        int pktMs = 5;                  // wird aus Paketgroesse bestimmt
        int target = targetMs;
        long lost = 0, conceal = 0, dropsDrift = 0, played = 0;
        long lastStat = System.currentTimeMillis(), lastUnderrunCheck = 0;
        int lastUnderruns = 0;
        byte[] out = new byte[4096];
        byte[] prev = new byte[4096];
        int prevLen = 0;

        while (true) {
            // Warten, bis Daten da sind
            synchronized (slot) {
                long idle = System.currentTimeMillis() - lastRx;
                if (highest < 0 || idle > 2000) {
                    if (t != null) {
                        t.stop(); t.release(); t = null; next = -1;
                        highest = -1;
                        for (int i = 0; i < SLOTS; i++) slotSeq[i] = -1;
                        log("Pause (keine Daten seit " + idle + " ms)");
                    }
                    slot.wait(500);
                    continue;
                }
            }
            if (t == null) {
                // Start: AudioTrack anlegen, Puffer bis Zielfuellstand vorfuellen
                synchronized (slot) {
                    int k = idx(highest);
                    pktMs = Math.max(1, slotLen[k] * 1000 / (SR * 4));
                    long need = Math.max(1, target / pktMs);
                    next = Math.max(0, highest - need + 1);
                }
                t = new AudioTrack(3, SR, 12, 2, Math.max(min, SR * 4 * 20 / 1000), 1);
                t.play();
                lastUnderruns = 0;
                log("Start: Paket " + pktMs + " ms, AudioTrack-Puffer " + (t.getBufferSizeInFrames() * 1000 / SR) + " ms, Vorlauf " + target + " ms");
            }

            // Sender neu gestartet (oder Abspielposition weit hinter/vor den Daten): neu einsetzen
            synchronized (slot) {
                if (highest >= 0 && (resync || next > highest + 200 || next < highest - SLOTS / 2)) {
                    long need = Math.max(1, target / pktMs);
                    next = Math.max(0, highest - need + 1);
                    resync = false;
                    log("Neu eingesetzt bei Paket " + next);
                }
            }
            int len;
            boolean have;
            long depth;
            synchronized (slot) {
                // auf das naechste Paket warten, solange der Puffer nicht leer laeuft
                long deadline = System.currentTimeMillis() + pktMs * 2L;
                while (slotSeq[idx(next)] != next && highest < next + Math.max(2, target / pktMs)
                        && System.currentTimeMillis() < deadline) {
                    slot.wait(1);
                }
                int k = idx(next);
                have = slotSeq[k] == next;
                len = have ? slotLen[k] : prevLen;
                if (have) System.arraycopy(slot[k], 0, out, 0, len);
                depth = highest - next;
            }
            if (!have) {
                if (depth < 0) { synchronized (slot) { slot.wait(2); } continue; } // Puffer leer: einfach warten (AudioTrack spielt Stille)
                lost++; conceal++;
                // Verdeckung: letztes Paket leiser wiederholen
                for (int i = 0; i + 1 < prevLen; i += 2) {
                    int v = (short) ((prev[i] & 0xff) | (prev[i + 1] << 8)) / 2;
                    out[i] = (byte) v; out[i + 1] = (byte) (v >> 8);
                }
                len = prevLen;
            } else {
                for (int i = 0; i + 1 < len; i += 2) {
                    int v = (short) ((out[i] & 0xff) | (out[i + 1] << 8));
                    v = (v * gain) >> 8;
                    if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
                    out[i] = (byte) v; out[i + 1] = (byte) (v >> 8);
                }
                System.arraycopy(out, 0, prev, 0, len); prevLen = len;
            }
            next++;

            // Drift/Stau: zu viel im Puffer -> Paket ueberspringen
            if (depth * pktMs > Math.max(target * 2, target + 15)) {
                next++; dropsDrift++;
            }
            if (len > 0) { t.write(out, 0, len, 0 /* blockierend: gibt den Takt vor */); played++; }

            long now = System.currentTimeMillis();
            if (now - lastUnderrunCheck > 1000) {
                int u = t.getUnderrunCount();
                if (u > lastUnderruns && target + pktMs <= maxMs) { target += pktMs; } // adaptiv vergroessern
                lastUnderruns = u; lastUnderrunCheck = now;
            }
            if (now - lastStat >= 10000) {
                log(String.format("Pakete rx %d, gespielt %d, verloren %d, verdeckt %d, zu spaet %d, Drift-Sprung %d, Underruns %d, Puffer %d ms, Ziel %d ms",
                        rxPkts, played, lost, conceal, latePkts, dropsDrift, t.getUnderrunCount(), depth * pktMs, target));
                lastStat = now;
            }
        }
    }
}
