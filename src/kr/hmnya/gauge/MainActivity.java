package kr.hmnya.gauge;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

public final class MainActivity extends Activity implements GaugeView.Host {
    private VehicleState state;
    private DemoSource demo;
    private BleSource ble;
    private TcpSource pc;
    private Updater updater;
    private MapUpdater mapUpdater;
    private CanDiag diag;
    private GpsCal gps;
    /** 실제 입력: 1 PC 시뮬레이터, 2 BLE 동글 (마지막 선택 기억) */
    private int source = 2;
    /** 가짜 주행. 버튼으로만 켬 */
    private boolean demoOn = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setShowWhenLocked(true);   // 잠금 화면 위로 뜨고
        setTurnScreenOn(true);     // 앞으로 나올 때 화면 켬 (자동 깨우기)
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        state = new VehicleState();
        Sound sound = new Sound();
        DriveLogic logic = new DriveLogic(state, sound);
        CanDecoder dec = new CanDecoder(state, logic);
        demo = new DemoSource(dec);
        diag = new CanDiag(this);
        DriveLogic.logDir = getExternalFilesDir(null);   // 변속 기록 shift_yyyyMMdd.csv (하루 한 파일)
        ble = new BleSource(this, dec, diag);
        pc = new TcpSource(dec);
        source = getPreferences(MODE_PRIVATE).getInt("source", 2);

        gps = new GpsCal(this, state);
        gps.cam = new CamAlert(this, state, sound);
        mapUpdater = new MapUpdater(this, gps.cam);
        mapUpdater.start();
        setContentView(new GaugeView(this, state, logic, diag, this));
        sound.boot();
        updater = new Updater(this, state);
        updater.start();

        // 자동 깨우기·절전
        WakeService.start(this);
        registerReceiver(sleepRx, new android.content.IntentFilter(WakeService.ACTION_SLEEP));
        main.post(powerTick);
        askAdminOnce();
    }

    // ---------------- 절전 / 자동 깨우기 ----------------
    // 충전기는 시동(ACC) 켤 때만 전원: 충전 시작 → WakeService가 깨움.
    // 엔진 꺼짐(rpm 0 또는 rpm 안 들어옴)이 1분 → 절전 (키를 빼서 충전이 끊겨도 1분 기다림).
    // 화면을 만지고 있으면 마지막 터치 1분 뒤까지 미룸. 꺼진 뒤 만져서 화면이 켜지면 다시 깨어 있음.
    // 키 ACC로 절전한 뒤 다시 시동 걸리면(rpm 들어옴) 깨움.
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean asleep = false;
    private long engineOffSince = 0;
    private long lastTouch = 0;

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        lastTouch = System.currentTimeMillis();
        if (asleep) wakeUp();
    }

    private final android.content.BroadcastReceiver sleepRx = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, android.content.Intent i) { goSleep(); }
    };

    private boolean charging() {
        android.content.Intent b = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        return b != null && b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0;
    }

    private final Runnable powerTick = new Runnable() {
        @Override public void run() {
            main.postDelayed(this, 1000);
            if (demoOn || source != 2) { engineOffSince = 0; return; }   // 시뮬레이터·가짜 주행 땐 안 건드림
            long now = System.currentTimeMillis();
            boolean engineOn = now - state.rpmMs < 3000 && state.rpm > 300;
            if (engineOn) {
                engineOffSince = 0;
                if (asleep && charging()) WakeService.wake(MainActivity.this);
                return;
            }
            if (engineOffSince == 0) engineOffSince = now;
            if (!asleep && now - engineOffSince >= Config.SLEEP_AFTER_ENGINE_OFF_MS
                    && now - lastTouch >= Config.SLEEP_AFTER_ENGINE_OFF_MS) goSleep();
        }
    };

    private void goSleep() {
        if (asleep) return;
        asleep = true;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        android.app.admin.DevicePolicyManager dpm = (android.app.admin.DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        android.content.ComponentName adm = new android.content.ComponentName(this, AdminReceiver.class);
        if (dpm != null && dpm.isAdminActive(adm)) {
            try { dpm.lockNow(); } catch (Exception ignored) {}   // 권한 있으면 바로 화면 끔, 없으면 화면 꺼짐 시간대로
        }
    }

    private void wakeUp() {
        asleep = false;
        engineOffSince = 0;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** 처음 한 번만: 절전 때 화면 바로 끄는 권한 요청 (거절하면 다시 안 물음) */
    private void askAdminOnce() {
        android.content.SharedPreferences sp = getPreferences(MODE_PRIVATE);
        if (sp.getBoolean("adminAsked", false)) return;
        sp.edit().putBoolean("adminAsked", true).apply();
        android.content.Intent it = new android.content.Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        it.putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, new android.content.ComponentName(this, AdminReceiver.class));
        it.putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION, "시동이 꺼지면 게이지 화면을 바로 끄는 데만 써요.");
        try { startActivity(it); } catch (Exception ignored) {}
    }

    @Override
    protected void onNewIntent(android.content.Intent i) {
        super.onNewIntent(i);
        if (i != null && i.getBooleanExtra("wake", false)) wakeUp();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (asleep && (charging() || demoOn || source != 2)) wakeUp();   // 직접 화면 켜고 들어와도 다시 켜짐 유지
        immersive();
        startSource();
        gps.start();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(powerTick);
        try { unregisterReceiver(sleepRx); } catch (Exception ignored) {}
        updater.stop();
        mapUpdater.stop();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        super.onPause();
        demo.stop();
        // 엔진만 꺼진 절전(충전은 그대로 = 키 ACC)이면 동글 연결 유지 → 다시 시동 걸면 rpm 보고 깨움
        if (!(asleep && charging())) ble.stop();
        pc.stop();
        diag.stopLog();
        gps.stop();
    }

    private void startSource() {
        if (demoOn) {
            pc.stop();
            ble.stop();
            demo.start();
            return;
        }
        demo.stop();
        if (source != 1) pc.stop();
        if (source != 2) ble.stop();
        if (source == 1) pc.start();
        else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
                return;
            }
            ble.start();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED && source == 2 && !demoOn) ble.start();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) immersive();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    // ---- GaugeView.Host ----
    @Override
    public void toggleSource() {
        source = source == 1 ? 2 : 1;
        getPreferences(MODE_PRIVATE).edit().putInt("source", source).apply();
        demoOn = false;
        startSource();
    }

    @Override
    public void toggleDemo() {
        demoOn = !demoOn;
        startSource();
    }

    @Override
    public boolean demoOn() { return demoOn; }

    @Override
    public void setDiag(boolean on) { ble.setDiag(on); }

    /**
     * 기록 탭 "로그 공유": shift_*.csv·gear_*.csv·cam_*.csv 전부를 zip 하나로 묶어 공유 창(카톡·드라이브 등) 띄움.
     * 묶을 파일 수 (0이면 공유 안 함). zip은 백그라운드에서 만들고 다 되면 공유 창.
     */
    @Override
    public int shareLogs() {
        final java.io.File dir = DriveLogic.logDir;
        java.io.File[] all = dir != null ? dir.listFiles() : null;
        final java.util.List<java.io.File> fs = new java.util.ArrayList<>();
        if (all != null) for (java.io.File f : all) {
            String nm = f.getName();
            if ((nm.startsWith("shift_") || nm.startsWith("gear_") || nm.startsWith("cam_")) && nm.endsWith(".csv")) fs.add(f);
        }
        if (fs.isEmpty()) return 0;
        new Thread(() -> {
            try {
                java.io.File cache = getCacheDir();
                java.io.File[] old = cache.listFiles();
                if (old != null) for (java.io.File f : old) if (f.getName().startsWith("logs_")) f.delete();
                String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US).format(new java.util.Date());
                java.io.File zip = new java.io.File(cache, "logs_" + stamp + ".zip");
                try (java.util.zip.ZipOutputStream zo = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))) {
                    byte[] buf = new byte[16384];
                    for (java.io.File f : fs) {
                        zo.putNextEntry(new java.util.zip.ZipEntry(f.getName()));
                        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                            int n;
                            while ((n = in.read(buf)) > 0) zo.write(buf, 0, n);
                        }
                        zo.closeEntry();
                    }
                }
                final android.net.Uri uri = LogProvider.uriFor(zip);
                runOnUiThread(() -> {
                    android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
                    it.setType("application/zip");
                    it.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                    it.putExtra(android.content.Intent.EXTRA_SUBJECT, "아반떼 게이지 로그 " + stamp);
                    it.setClipData(android.content.ClipData.newRawUri("logs", uri));
                    it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try { startActivity(android.content.Intent.createChooser(it, "로그 공유")); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }).start();
        return fs.size();
    }

    @Override
    public boolean camBlock() { return gps.cam.blockActive(); }

    @Override
    public void camUnblock() { gps.cam.unblockLast(); }

    @Override
    public int camBlockCount() { return gps.cam.blockCount(); }

    @Override
    public void camBlockClear() { gps.cam.clearBlocks(); }

    @Override
    public boolean dongleUpdate() { return source == 2 && ble.dongleUpdate(); }

    @Override
    public String sourceLabel() {
        if (demoOn) return "데모 주행 중";
        if (source == 1) return "PC " + pc.status;
        return "BLE " + ble.status;
    }

    @Override
    public boolean sourceOk() {
        if (demoOn) return true;
        if (source == 1) return "연결됨".equals(pc.status);
        return "연결됨".equals(ble.status);
    }
}
