package kr.hmnya.gauge;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 앱 자동 업데이트.
 * 인터넷(Wi-Fi/핫스팟)이 잡혀 있으면 GitHub Releases의 version.json을 보고,
 * 더 새 버전이면 APK를 받아 두었다가 차가 멈춰 있을 때 설치 창을 띄움 ('설치' 한 번 탭).
 */
public final class Updater {
    /** 화면 오른쪽 아래 버전 옆에 표시 */
    public static volatile String status = "";

    private final Activity act;
    private final VehicleState st;
    private final long myCode;
    private volatile boolean running;
    /** 이번 실행에서 이미 설치 창을 띄운 버전 (취소하면 앱 다시 켤 때까지 안 물어봄) */
    private long prompted = -1;
    private Thread th;

    public Updater(Activity a, VehicleState s) {
        act = a;
        st = s;
        long c = 0;
        try { c = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).getLongVersionCode(); } catch (Exception ignored) {}
        myCode = c;
    }

    public void start() {
        if (running) return;
        running = true;
        th = new Thread(new Runnable() { @Override public void run() { loop(); } }, "updater");
        th.setDaemon(true);
        th.start();
    }

    public void stop() {
        running = false;
        if (th != null) th.interrupt();
    }

    private void loop() {
        sleep(5000);   // 부팅 직후엔 게이지 먼저
        while (running) {
            try {
                check();
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                status = "";   // 인터넷 끊김 등 → 다음에 다시
            }
            // 인터넷 없으면 1분마다, 있으면 10분마다
            sleep(online() ? Config.UPDATE_INTERVAL_MS : 60_000L);
        }
    }

    private void check() throws Exception {
        if (!online()) return;
        JSONObject o = new JSONObject(new String(get(Config.UPDATE_BASE + "version.json", null), "UTF-8"));
        long code = o.getLong("code");
        String name = o.optString("name", "" + code);
        if (code <= myCode) { status = ""; return; }
        if (code == prompted) return;

        File apk = new File(act.getCacheDir(), "update-" + code + ".apk");
        if (!apk.exists()) {
            File tmp = new File(act.getCacheDir(), "update.part");
            status = "업데이트 받는 중 " + name;
            get(Config.UPDATE_BASE + "avante-gauge.apk", tmp);
            if (!tmp.renameTo(apk)) throw new Exception("rename");
        }

        // 주행 중엔 설치 창 안 띄움
        while (moving()) {
            status = "업데이트 " + name + " (정차 후 설치)";
            Thread.sleep(3000);
        }

        if (!act.getPackageManager().canRequestPackageInstalls()) {
            status = "업데이트: '이 앱에서 설치 허용' 켜주세요";
            act.runOnUiThread(new Runnable() {
                @Override public void run() {
                    act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + act.getPackageName())));
                }
            });
            return;   // 다음 주기에 다시
        }

        status = "업데이트 " + name + " 설치";
        prompted = code;
        install(apk);
    }

    private boolean moving() {
        boolean live = System.currentTimeMillis() - st.lastFrameMs < 2000;
        return live && st.speedKmh > 1;
    }

    private boolean online() {
        ConnectivityManager cm = (ConnectivityManager) act.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
        return ni != null && ni.isConnected();
    }

    /** to가 null이면 바이트로 반환, 아니면 파일로 저장 */
    private byte[] get(String url, File to) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);   // github → objects.githubusercontent.com
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setUseCaches(false);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            InputStream in = c.getInputStream();
            OutputStream out = to == null ? new ByteArrayOutputStream() : new FileOutputStream(to);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.close();
            in.close();
            return to == null ? ((ByteArrayOutputStream) out).toByteArray() : null;
        } finally {
            c.disconnect();
        }
    }

    private void install(File apk) throws Exception {
        PackageInstaller pi = act.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(act.getPackageName());
        int id = pi.createSession(p);
        PackageInstaller.Session s = pi.openSession(id);
        try {
            OutputStream out = s.openWrite("app", 0, apk.length());
            InputStream in = new FileInputStream(apk);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            s.fsync(out);
            out.close();
            Intent i = new Intent(act, UpdateReceiver.class);
            PendingIntent pend = PendingIntent.getBroadcast(act, id, i, PendingIntent.FLAG_UPDATE_CURRENT);
            s.commit(pend.getIntentSender());
        } finally {
            s.close();
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
