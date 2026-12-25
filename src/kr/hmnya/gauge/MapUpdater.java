package kr.hmnya.gauge;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.GZIPInputStream;

/**
 * 도로망 지도(roads.bin, 약 80MB) 받기. 앱 APK와 따로 GitHub 'roads' 릴리스에 있음 (./build.sh roads-release).
 * 인터넷이 잡히면(데이터 망도), roads.json의 버전이 폰에 있는 것보다 새로우면 roads.bin.gz를 받아 풀어서 저장.
 * 다 받으면 CamAlert가 바로 새 지도를 씀. 받는 중엔 상태바에 진행률.
 */
public final class MapUpdater {
    public static volatile String status = "";

    private final Context ctx;
    private final CamAlert cam;
    private volatile boolean running;
    private Thread th;

    public MapUpdater(Context c, CamAlert cam) {
        ctx = c.getApplicationContext();
        this.cam = cam;
    }

    public static File file(Context c) { return new File(c.getFilesDir(), "roads.bin"); }

    /** 폰에 있는 지도 버전 (없으면 0) */
    public static int localVersion(Context c) {
        File f = file(c);
        if (!f.exists()) return 0;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            return r.readInt() == 0x52445331 ? r.readInt() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public void start() {
        if (running) return;
        running = true;
        th = new Thread(this::loop, "maps");
        th.setDaemon(true);
        th.start();
    }

    public void stop() {
        running = false;
        if (th != null) th.interrupt();
    }

    private void loop() {
        sleep(20_000);   // 시동 직후엔 게이지·앱 업데이트 먼저
        while (running) {
            boolean done = false;
            try {
                done = check();
            } catch (Exception e) {
                status = "";
            }
            if (done) return;          // 최신이면 이번 실행에선 끝
            sleep(60_000);             // 인터넷 없음 / 실패 → 1분 뒤 다시
        }
    }

    /** true = 최신 확인 끝 */
    private boolean check() throws Exception {
        if (!online()) return false;
        JSONObject o = new JSONObject(new String(getBytes(Config.MAP_BASE + "roads.json"), "UTF-8"));
        int ver = o.getInt("version");
        long size = o.getLong("size");
        if (ver <= localVersion(ctx)) return true;

        File part = new File(ctx.getFilesDir(), "roads.part");
        HttpURLConnection c = (HttpURLConnection) new URL(Config.MAP_BASE + "roads.bin.gz").openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            long got = 0;
            int lastPct = -1;
            try (InputStream in = new GZIPInputStream(c.getInputStream(), 65536);
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (!running) throw new Exception("stopped");
                    out.write(buf, 0, n);
                    got += n;
                    int pct = (int) (got * 100 / Math.max(1, size));
                    if (pct != lastPct) { lastPct = pct; status = "지도 받는 중 " + pct + "%"; }
                }
            }
            if (got != size) throw new Exception("size");
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(file(ctx))) throw new Exception("rename");
        status = "";
        cam.loadMap();
        return true;
    }

    private boolean online() {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
        return ni != null && ni.isConnected();
    }

    private static byte[] getBytes(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setUseCaches(false);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
