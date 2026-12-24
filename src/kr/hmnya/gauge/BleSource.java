package kr.hmnya.gauge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.UUID;

/** CAN 동글(ESP32)에 BLE로 붙어 프레임 패킷을 받음. 끊기면 자동 재연결. */
public final class BleSource {
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context ctx;
    private final CanDecoder dec;
    private final CanDiag diag;
    private static final UUID DIAG = UUID.fromString(Config.BLE_CHAR_DIAG);
    private BluetoothGattCharacteristic diagCh;
    private volatile boolean diagWanted, diagReady;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothGatt gatt;
    private BluetoothLeScanner scanner;
    private volatile boolean running;
    public volatile String status = "꺼짐";

    private final Runnable scanTask = new Runnable() { @Override public void run() { scan(); } };

    public BleSource(Context ctx, CanDecoder dec, CanDiag diag) {
        this.ctx = ctx.getApplicationContext();
        this.dec = dec;
        this.diag = diag;
    }

    /** CAN 진단 탭이 열려 있을 때만 동글에 전체 ID 요약을 요청 */
    public void setDiag(boolean on) {
        diagWanted = on;
        sendDiag();
    }

    /** 동글에 지금 바로 업데이트 확인하라고 요청. 연결 안 돼 있으면 false */
    public boolean dongleUpdate() {
        BluetoothGatt g = gatt;
        if (g == null || diagCh == null || !diagReady) return false;
        diagCh.setValue(new byte[]{2});
        diagCh.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        return g.writeCharacteristic(diagCh);
    }

    private void sendDiag() {
        BluetoothGatt g = gatt;
        if (g == null || diagCh == null || !diagReady) return;
        diagCh.setValue(new byte[]{(byte) (diagWanted ? 1 : 0)});
        diagCh.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        g.writeCharacteristic(diagCh);
    }

    public void start() {
        if (running) return;   // 절전 중 연결 유지한 채 다시 켜질 때 중복 스캔 방지
        running = true;
        scan();
    }

    public void stop() {
        running = false;
        try { if (scanner != null) scanner.stopScan(scanCb); } catch (Exception ignored) {}
        if (gatt != null) { gatt.close(); gatt = null; }
        status = "꺼짐";
    }

    private void scan() {
        if (!running) return;
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null || !ad.isEnabled()) {
            status = "블루투스 꺼짐";
            main.postDelayed(scanTask, 2000);
            return;
        }
        scanner = ad.getBluetoothLeScanner();
        if (scanner == null) { main.postDelayed(scanTask, 2000); return; }
        status = "동글 찾는 중";
        seen.clear();
        // 필터 없이 스캔하고 코드에서 이름/서비스 UUID로 골라냄 (삼성 하드웨어 필터 회피)
        ScanSettings set = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try {
            scanner.startScan(null, set, scanCb);
        } catch (SecurityException e) {
            status = "위치 권한 필요";
            return;
        }
        // 15초 안에 못 찾으면 스캔 다시 시작
        main.removeCallbacks(rescanTask);
        main.postDelayed(rescanTask, 15000);
    }

    private final java.util.HashSet<String> seen = new java.util.HashSet<String>();
    private static final android.os.ParcelUuid SVC = android.os.ParcelUuid.fromString(Config.BLE_SERVICE);

    private final Runnable rescanTask = new Runnable() {
        @Override public void run() {
            if (!running || gatt != null) return;
            try { scanner.stopScan(scanCb); } catch (Exception ignored) {}
            scan();
        }
    };

    private boolean isDongle(ScanResult r) {
        android.bluetooth.le.ScanRecord rec = r.getScanRecord();
        if (rec != null) {
            if (Config.BLE_NAME.equals(rec.getDeviceName())) return true;
            java.util.List<android.os.ParcelUuid> u = rec.getServiceUuids();
            if (u != null && u.contains(SVC)) return true;
        }
        return Config.BLE_NAME.equals(r.getDevice().getName());
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            if (gatt != null) return;
            if (!isDongle(r)) {
                // 주변 BLE 개수 표시: 0이면 위치/권한 문제, 0이 아니면 동글 광고 문제
                if (seen.add(r.getDevice().getAddress())) status = "동글 찾는 중 (주변 " + seen.size() + "개)";
                return;
            }
            main.removeCallbacks(rescanTask);
            try { scanner.stopScan(this); } catch (Exception ignored) {}
            connect(r.getDevice());
        }

        @Override
        public void onScanFailed(int code) {
            status = "스캔 실패 " + code;
            main.postDelayed(scanTask, 2000);
        }
    };

    private void connect(BluetoothDevice dev) {
        status = "연결 중";
        gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int st, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                g.requestMtu(247);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close();
                if (gatt == g) gatt = null;
                diagCh = null;
                diagReady = false;
                status = "끊김, 다시 찾는 중";
                main.postDelayed(scanTask, 1000);
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int st) {
            g.discoverServices();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int st) {
            BluetoothGattService svc = g.getService(UUID.fromString(Config.BLE_SERVICE));
            if (svc == null) { status = "서비스 없음"; return; }
            BluetoothGattCharacteristic ch = svc.getCharacteristic(UUID.fromString(Config.BLE_CHAR_FRAMES));
            if (ch == null) { status = "특성 없음"; return; }
            diagCh = svc.getCharacteristic(DIAG);   // 옛 펌웨어면 null
            diagReady = false;
            g.setCharacteristicNotification(ch, true);
            BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
            if (d != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d);
            }
            status = "연결됨";
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            // GATT 작업은 하나씩: 게이지 알림 켠 다음 진단 알림 켜기
            BluetoothGattCharacteristic c = d.getCharacteristic();
            if (!DIAG.equals(c.getUuid()) && diagCh != null) {
                g.setCharacteristicNotification(diagCh, true);
                BluetoothGattDescriptor dd = diagCh.getDescriptor(CCCD);
                if (dd != null) {
                    dd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(dd);
                }
            } else if (DIAG.equals(c.getUuid())) {
                diagReady = true;
                if (diagWanted) sendDiag();
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            byte[] v = ch.getValue();
            if (v == null) return;
            if (DIAG.equals(ch.getUuid())) diag.onPacket(v, System.currentTimeMillis());
            else dec.onPacket(v, System.currentTimeMillis());
        }
    };
}
