import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.os.Looper;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Nimmt den HDMI-Eingang des Beamers als 48 kHz / Stereo / 16 Bit PCM auf
 * und schreibt die Rohdaten nach stdout (Statusmeldungen nach stderr).
 *
 * Start (per ADB, als shell-Nutzer, ohne Root/App-Installation):
 *   CLASSPATH=/data/local/tmp/hdmicap.dex app_process / HdmiCap [quelle] [geraet] [fg|nofg] [sekunden] [stdout|null]
 *   quelle : AudioSource-Nummer, Standard 1 (MIC); 0 DEFAULT, 5 CAMCORDER, 9 UNPROCESSED
 *   geraet : hdmi (Standard) | none | <AudioDeviceInfo-ID>
 *   fg     : startet kurz eine Shell-Activity, damit Android 11 die Aufnahme nicht stummschaltet
 *   sekunden: 0 = endlos
 */
public class HdmiCap {
    static final String PKG = "com.android.shell";
    static final int SR = 48000;
    static final int CH_STEREO_IN = 12;   // AudioFormat.CHANNEL_IN_STEREO
    static final int PCM16 = 2;           // AudioFormat.ENCODING_PCM_16BIT
    static final int TYPE_HDMI = 9;       // AudioDeviceInfo.TYPE_HDMI

    static class FakeContext extends ContextWrapper {
        FakeContext(Context base) { super(base); }
        @Override public String getPackageName() { return PKG; }
        @Override public String getOpPackageName() { return PKG; }
        @Override public Context getApplicationContext() { return this; }
    }

    static void log(String s) { System.err.println("[hdmicap] " + s); System.err.flush(); }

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

    static AudioDeviceInfo[] inputs() throws Exception {
        Method m = AudioManager.class.getDeclaredMethod("getDevicesStatic", int.class);
        m.setAccessible(true);
        return (AudioDeviceInfo[]) m.invoke(null, 1); // GET_DEVICES_INPUTS
    }

    static void sh(String... cmd) {
        try { Runtime.getRuntime().exec(cmd).waitFor(); } catch (Exception e) { log("exec: " + e); }
    }

    static Object audioSystem(String method, String arg) throws Exception {
        Class<?> as = Class.forName("android.media.AudioSystem");
        Method m = as.getDeclaredMethod(method, String.class);
        m.setAccessible(true);
        return m.invoke(null, arg);
    }

    public static void main(String[] a) throws Exception {
        if (a.length > 1 && a[0].equals("get")) {      // HdmiCap get key1 key2 ...
            for (int i = 1; i < a.length; i++)
                log("get " + a[i] + " -> '" + audioSystem("getParameters", a[i]) + "'");
            return;
        }
        if (a.length > 1 && a[0].equals("set")) {      // HdmiCap set key=value
            log("set " + a[1] + " -> " + audioSystem("setParameters", a[1]));
            return;
        }
        int source = a.length > 0 ? Integer.parseInt(a[0]) : 1;
        String dev = a.length > 1 ? a[1] : "hdmi";
        boolean fg = a.length > 2 ? a[2].equals("fg") : true;
        int seconds = a.length > 3 ? Integer.parseInt(a[3]) : 0;
        boolean toStdout = a.length > 4 ? !a[4].equals("null") : true;

        prepareProcess();

        AudioDeviceInfo want = null;
        for (AudioDeviceInfo d : inputs()) {
            log("Eingang id=" + d.getId() + " typ=" + d.getType() + " name=" + d.getProductName() + " addr=" + d.getAddress());
            if (dev.equals("hdmi") && d.getType() == TYPE_HDMI && want == null) want = d;
            if (!dev.equals("hdmi") && !dev.equals("none") && String.valueOf(d.getId()).equals(dev)) want = d;
        }
        log("gewaehlt: " + (want == null ? "keins (Standardroute)" : "id=" + want.getId() + " typ=" + want.getType()));

        if (fg) sh("am", "start", "-W", "-n", PKG + "/.HeapDumpActivity");
        int min = AudioRecord.getMinBufferSize(SR, CH_STEREO_IN, PCM16);
        AudioRecord rec = new AudioRecord(source, SR, CH_STEREO_IN, PCM16, Math.max(min, 4 * 1920));
        log("AudioRecord state=" + rec.getState() + " minBuf=" + min + " quelle=" + source);
        if (rec.getState() != 1) {
            if (fg) sh("am", "force-stop", PKG);
            log("AudioRecord nicht initialisiert - Abbruch");
            System.exit(2);
        }
        if (want != null) log("setPreferredDevice=" + rec.setPreferredDevice(want));
        rec.startRecording();
        if (fg) { Thread.sleep(300); sh("am", "force-stop", PKG); }
        log("recordingState=" + rec.getRecordingState());
        AudioDeviceInfo routed = rec.getRoutedDevice();
        log("geroutet: " + (routed == null ? "null" : "id=" + routed.getId() + " typ=" + routed.getType() + " name=" + routed.getProductName()));

        OutputStream out = new FileOutputStream(FileDescriptor.out);
        byte[] buf = new byte[1920]; // 10 ms
        long end = seconds > 0 ? System.currentTimeMillis() + seconds * 1000L : Long.MAX_VALUE;
        long lastLog = System.currentTimeMillis();
        int peak = 0; long bytes = 0;
        try {
            while (System.currentTimeMillis() < end) {
                int n = rec.read(buf, 0, buf.length);
                if (n < 0) { log("read-Fehler " + n); break; }
                for (int i = 0; i + 1 < n; i += 2) {
                    int v = Math.abs((short) ((buf[i] & 0xff) | (buf[i + 1] << 8)));
                    if (v > peak) peak = v;
                }
                bytes += n;
                if (toStdout) { out.write(buf, 0, n); out.flush(); }
                long now = System.currentTimeMillis();
                if (now - lastLog >= 1000) {
                    log(String.format("%.1f s Audio, Spitzenpegel %d (%.1f dBFS)", bytes / 192000.0, peak,
                            peak > 0 ? 20 * Math.log10(peak / 32768.0) : -99.0));
                    peak = 0; lastLog = now;
                }
            }
        } finally {
            rec.stop(); rec.release();
            log("beendet");
        }
    }
}
