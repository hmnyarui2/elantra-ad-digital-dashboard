package kr.hmnya.gauge;

import android.content.Context;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

/**
 * CAN 진단 (노트북 시리얼 요약표의 폰 버전).
 * 동글이 0.1초마다 보내는 전체 ID 요약을 받아 표로 보여주고, 원하면 CSV로 기록.
 * 기록 파일: /sdcard/Android/data/kr.hmnya.gauge/files/can_*.csv
 */
public final class CanDiag {
    public static final class Row {
        public int id, dlc;
        public final byte[] d = new byte[8];
        public final boolean[] chg = new boolean[8];
        public float hz;
        int lastCnt = -1;
        long lastT;
        boolean seen;

        Row copy() {
            Row r = new Row();
            r.id = id; r.dlc = dlc; r.hz = hz;
            System.arraycopy(d, 0, r.d, 0, 8);
            System.arraycopy(chg, 0, r.chg, 0, 8);
            return r;
        }
    }

    private final TreeMap<Integer, Row> rows = new TreeMap<Integer, Row>();
    private final File dir;
    private BufferedWriter log;
    private long logStart;
    public volatile int marker = 0;
    public volatile String logName = "";
    public volatile long lastPacketMs;

    public CanDiag(Context c) {
        File d = c.getExternalFilesDir(null);
        dir = d != null ? d : c.getFilesDir();
    }

    /** [id lo][id hi][dlc][d0..d7][cnt lo][cnt hi] × N */
    public synchronized void onPacket(byte[] p, long now) {
        lastPacketMs = now;
        for (int i = 0; i + 13 <= p.length; i += 13) {
            int id = (p[i] & 0xFF) | ((p[i + 1] & 0xFF) << 8);
            int dlc = Math.min(p[i + 2] & 0xFF, 8);
            int cnt = (p[i + 11] & 0xFF) | ((p[i + 12] & 0xFF) << 8);
            Row r = rows.get(id);
            if (r == null) { r = new Row(); r.id = id; rows.put(id, r); }
            boolean changed = false;
            for (int j = 0; j < 8; j++) {
                byte b = p[i + 3 + j];
                if (r.seen && r.d[j] != b) { r.chg[j] = true; changed = true; }
                r.d[j] = b;
            }
            r.dlc = dlc;
            if (r.lastCnt >= 0 && now > r.lastT) {
                int dc = (cnt - r.lastCnt) & 0xFFFF;
                float inst = dc * 1000f / (now - r.lastT);
                r.hz = r.hz == 0 ? inst : r.hz * 0.7f + inst * 0.3f;
            }
            r.lastCnt = cnt;
            r.lastT = now;
            if (log != null && (!r.seen || changed)) writeRow(r, now);
            r.seen = true;
        }
        if (log != null) try { log.flush(); } catch (Exception ignored) {}
    }

    private void writeRow(Row r, long now) {
        StringBuilder b = new StringBuilder(48);
        b.append(now - logStart).append(',').append(marker).append(',')
                .append(String.format(Locale.US, "%03X", r.id)).append(',').append(r.dlc);
        for (int j = 0; j < r.dlc; j++) b.append(',').append(String.format(Locale.US, "%02X", r.d[j] & 0xFF));
        try { log.write(b.toString()); log.newLine(); } catch (Exception e) { stopLogLocked(); }
    }

    public synchronized List<Row> snapshot() {
        List<Row> out = new ArrayList<Row>(rows.size());
        for (Row r : rows.values()) out.add(r.copy());
        return out;
    }

    public synchronized void clearChanges() {
        for (Row r : rows.values()) java.util.Arrays.fill(r.chg, false);
    }

    /** 테스트 단계 구분 (기록 중이면 파일에도 남김) */
    public synchronized void mark() {
        marker++;
        if (log != null) {
            try { log.write("#," + marker + ",표시," + (System.currentTimeMillis() - logStart)); log.newLine(); log.flush(); }
            catch (Exception ignored) {}
        }
    }

    public synchronized boolean logging() { return log != null; }

    public synchronized void toggleLog() {
        if (log != null) { stopLogLocked(); return; }
        try {
            String name = "can_" + new SimpleDateFormat("MMdd_HHmmss", Locale.US).format(new Date()) + ".csv";
            log = new BufferedWriter(new FileWriter(new File(dir, name)));
            log.write("t_ms,mark,id,dlc,b0,b1,b2,b3,b4,b5,b6,b7");
            log.newLine();
            logStart = System.currentTimeMillis();
            marker = 0;
            logName = name;
            for (Row r : rows.values()) r.seen = false;   // 시작 시점 값 전부 한 번 기록
        } catch (Exception e) {
            log = null;
            logName = "기록 실패";
        }
    }

    public synchronized void stopLog() { stopLogLocked(); }

    private void stopLogLocked() {
        if (log == null) return;
        try { log.close(); } catch (Exception ignored) {}
        log = null;
    }
}
