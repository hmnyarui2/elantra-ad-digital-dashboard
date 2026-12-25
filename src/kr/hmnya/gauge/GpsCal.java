package kr.hmnya.gauge;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;

/**
 * GPS로 차 속도 보정값을 자동으로 학습.
 * 바퀴 속도는 타이어 지름(마모, 사이즈)에 따라 실제보다 조금 낮거나 높게 나오고, 오차는 속도에 비례해 커짐.
 * 정속(2초 동안 ±2km/h) + 40km/h 이상 + GPS 속도 정확도 1m/s 안일 때만 GPS÷CAN 비율을 평균 내서
 * VehicleState.speedCal 에 넣고 저장. 화면 속도는 CAN 속도 × 보정값 (터널에서도 끊기지 않고 지연 없음).
 */
public final class GpsCal implements LocationListener {
    private final Context ctx;
    private final VehicleState s;
    private final SharedPreferences prefs;
    private LocationManager lm;
    private int n;
    // 정속 판단용: 2초 전 CAN 속도
    private final float[] hist = new float[3];
    private int histN;
    /** 단속카메라 알림 (없으면 null) */
    public CamAlert cam;

    public GpsCal(Context c, VehicleState s) {
        this.ctx = c.getApplicationContext();
        this.s = s;
        prefs = ctx.getSharedPreferences("gpscal", Context.MODE_PRIVATE);
        s.speedCal = prefs.getFloat("cal", 1f);
        n = prefs.getInt("n", 0);
        s.speedCalN = n;
    }

    public void start() {
        try {
            lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
        } catch (SecurityException ignored) {
            // 위치 권한 없으면 보정 안 함 (저장된 값은 그대로 사용)
        } catch (Exception ignored) {
        }
    }

    public void stop() {
        try { if (lm != null) lm.removeUpdates(this); } catch (Exception ignored) {}
        s.camLim = 0;
        s.secLim = 0;
    }

    /** 처음부터 다시 학습 */
    public void reset() {
        n = 0;
        s.speedCal = 1f;
        s.speedCalN = 0;
        prefs.edit().putFloat("cal", 1f).putInt("n", 0).apply();
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (cam != null) cam.onFix(loc);
        float can = s.rawSpeed();
        hist[histN % 3] = can;
        histN++;
        s.gpsKmh = loc.hasSpeed() ? loc.getSpeed() * 3.6f : Float.NaN;
        if (!loc.hasSpeed() || histN < 3) return;
        if (System.currentTimeMillis() - s.lastFrameMs > 500) return;          // CAN 끊김
        float gps = loc.getSpeed() * 3.6f;
        if (gps < 40 || can < 35) return;
        if (!loc.hasSpeedAccuracy() || loc.getSpeedAccuracyMetersPerSecond() > 1.0f) return;
        float min = Math.min(hist[0], Math.min(hist[1], hist[2])), max = Math.max(hist[0], Math.max(hist[1], hist[2]));
        if (max - min > 2) return;                                              // 정속 아님 (GPS는 늦게 반응)
        float r = gps / can;
        if (r < 0.85f || r > 1.15f) return;                                     // 튀는 값
        n++;
        float w = 1f / Math.min(n, 200);                                        // 처음엔 빨리, 나중엔 천천히
        s.speedCal = s.speedCal + (r - s.speedCal) * w;
        s.speedCalN = n;
        if (n % 20 == 0) prefs.edit().putFloat("cal", s.speedCal).putInt("n", n).apply();
    }

    @Override public void onStatusChanged(String p, int st, Bundle b) {}
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}
}
