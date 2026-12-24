package kr.hmnya.gauge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * 자동 깨우기: 충전기는 시동(ACC) 켤 때만 전원 → 충전 시작 = 차 켜짐.
 * 백그라운드에서 충전 시작을 기다렸다가 화면 켜고 게이지 띄움. 충전 끊김은 화면에 알려 절전.
 * (안드로이드 8+는 충전 연결 방송을 매니페스트로 못 받아서 상시 서비스로 받음)
 */
public final class WakeService extends Service {
    public static final String ACTION_SLEEP = "kr.hmnya.gauge.SLEEP";
    private static final String CH = "wait";

    public static void start(Context c) {
        try { c.startForegroundService(new Intent(c, WakeService.class)); } catch (Exception ignored) {}
    }

    /** 화면 켜고 게이지를 맨 앞으로 */
    public static void wake(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(POWER_SERVICE);
        @SuppressWarnings("deprecation")
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "gauge:wake");
        wl.acquire(5000);
        Intent it = new Intent(c, MainActivity.class);
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        it.putExtra("wake", true);
        try { c.startActivity(it); } catch (Exception ignored) {}
    }

    private final BroadcastReceiver power = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_POWER_CONNECTED.equals(i.getAction())) wake(c);
            else if (Intent.ACTION_POWER_DISCONNECTED.equals(i.getAction()))
                sendBroadcast(new Intent(ACTION_SLEEP).setPackage(getPackageName()));
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH, "게이지 대기", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("게이지 대기 중")
                .setContentText("시동 켜면 자동으로 화면이 켜져요")
                .setOngoing(true).build();
        startForeground(1, n);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_POWER_CONNECTED);
        f.addAction(Intent.ACTION_POWER_DISCONNECTED);
        registerReceiver(power, f);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) { return START_STICKY; }
    @Override public void onDestroy() { try { unregisterReceiver(power); } catch (Exception ignored) {} super.onDestroy(); }
    @Override public IBinder onBind(Intent i) { return null; }
}
