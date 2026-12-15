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
        setContentView(new GaugeView(this, state, logic, diag, this));
        sound.boot();
        updater = new Updater(this, state);
        updater.start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        immersive();
        startSource();
        gps.start();
    }

    @Override
    protected void onDestroy() {
        updater.stop();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        super.onPause();
        demo.stop();
        ble.stop();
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
