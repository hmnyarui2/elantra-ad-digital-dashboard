package kr.hmnya.gauge;

import android.content.Context;
import android.location.Location;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * 고정식 단속카메라 알림.
 * 데이터: assets/cams.bin (전국무인교통단속카메라표준데이터에서 주정차 단속 빼고 제한속도 있는 것만)
 *   int 'CAM2', int 개수, 그 다음 카메라마다 int 위도×1e6, int 경도×1e6, byte 제한속도,
 *   byte 종류(0 과속 1 신호·과속 2 구간 시작 3 구간 끝), ushort 구간 길이(10m 단위, 구간 시작만, 0 = 모름)
 * 도로망 지도(roads.bin, MapUpdater가 받음)가 있으면: 맵매칭으로 지금 도로·방향을 잡고 앞쪽 경로 위 링크에 붙은 카메라만 (RoadMap).
 *   → 옆길·분리된 도로의 반대 방향 카메라 안 잡음. 경로에서 사라질 때 80m 안이었으면 "지나감".
 * 지도 없으면(받기 전): 카메라 방향 정보가 없어서 "진행 방향 ±30° 안, 앞쪽 일정 거리 안"의 가장 가까운 카메라를 잡음.
 *   지나가면(뒤로 감 / 25m 안 / 멀어짐) 끝.
 * 지나간 카메라는 2분 동안 다시 안 잡음.
 * 결과는 VehicleState.cam* 에 넣고, 화면은 GPS 사이 시간을 속도로 채워 거리를 줄여 보여줌.
 */
public final class CamAlert {
    public static final int SPD = 0, SIG = 1, SEC_S = 2, SEC_E = 3;
    private static final String[] KIND = {"과속 단속", "신호·과속 단속", "구간단속 시작", "구간단속 끝"};

    private final VehicleState s;
    private final Sound sound;
    private final Context app;
    /** 도로망 지도 (없으면 null → 예전 방식) */
    private volatile RoadMap map;
    private RoadMap mm;               // 이번 GPS에서 쓰는 지도 (카메라 번호가 지도 기준인지)
    private int mActive = -1;         // 지도 방식: 알림 중인 카메라
    private float mLastD;             //            그 카메라까지 마지막 거리
    private boolean foundPlayed;      // 지금 카메라의 '잡음' 소리를 울렸는지 (화면은 40초 전, 소리는 25초 전)
    private boolean secSchool;        // 구간단속이 어린이보호구역인지
    private volatile boolean ready;
    private int[] la, lo;
    private byte[] lim, type;
    private char[] secLen;
    private final HashMap<Long, int[]> grid = new HashMap<>();

    private int active = -1;          // 지금 알림 중인 카메라
    private float minD;               // 그 카메라까지 가장 가까웠던 거리
    private final HashMap<Integer, Long> passed = new HashMap<>();
    // 구간단속: 시작 지나면 끝 지날 때까지 (최대 30분, 길이 알면 길이 + 2km까지)
    private int secLim = 0;
    private long secStart, secLast, secUntil;
    private float secRun;     // 시작 뒤 달린 거리 (m)
    private float secTotal;   // 구간 길이 (m), 0 = 모름

    public CamAlert(Context c, VehicleState s, Sound sound) {
        this.s = s;
        this.sound = sound;
        app = c.getApplicationContext();
        new Thread(() -> { load(app); loadMap(); loadBlocks(); }, "cams").start();
    }

    /** 폰에 받아 둔 도로망 지도 열기 (MapUpdater가 새로 받은 뒤에도 부름) */
    public void loadMap() {
        try {
            java.io.File f = MapUpdater.file(app);
            if (f.exists()) map = RoadMap.open(f);
        } catch (Throwable ignored) {
            // 깨진 파일 → 예전 방식
        }
    }

    private void load(Context c) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(c.getAssets().open("cams.bin"), 65536))) {
            if (in.readInt() != 0x43414D32) return;
            int n = in.readInt();
            int[] a = new int[n], b = new int[n];
            byte[] l = new byte[n], t = new byte[n];
            char[] sl = new char[n];
            HashMap<Long, ArrayList<Integer>> g = new HashMap<>();
            for (int i = 0; i < n; i++) {
                a[i] = in.readInt();
                b[i] = in.readInt();
                l[i] = in.readByte();
                t[i] = in.readByte();
                sl[i] = in.readChar();
                long k = key(a[i] / 10000, b[i] / 10000);
                ArrayList<Integer> L = g.get(k);
                if (L == null) g.put(k, L = new ArrayList<>());
                L.add(i);
            }
            for (java.util.Map.Entry<Long, ArrayList<Integer>> e : g.entrySet()) {
                ArrayList<Integer> L = e.getValue();
                int[] arr = new int[L.size()];
                for (int i = 0; i < arr.length; i++) arr[i] = L.get(i);
                grid.put(e.getKey(), arr);
            }
            la = a; lo = b; lim = l; type = t; secLen = sl;
            ready = true;
        } catch (Exception ignored) {
            // 데이터 없으면 알림 없음
        }
    }

    /** 0.01° 칸 (위도 약 1.1km, 경도 약 0.9km) */
    private static long key(int cy, int cx) { return ((long) cy << 32) ^ (cx & 0xffffffffL); }

    /** GPS 1초마다 (메인 스레드) */
    public void onFix(Location loc) {
        RoadMap m = map;
        if (m != mm) {   // 지도 새로 열림 → 카메라 번호 바뀜
            mm = m;
            active = mActive = -1;
            passed.clear();
        }
        if (m == null && !ready) return;
        s.secEndDist = -1;   // 이번 GPS에서 구간 끝 카메라 잡히면 publish가 다시 넣음
        long now = System.currentTimeMillis();
        double y = loc.getLatitude(), x = loc.getLongitude();
        float kmh = loc.hasSpeed() ? loc.getSpeed() * 3.6f : 0;
        boolean hdg = loc.hasBearing() && kmh > 15;
        float heading = loc.getBearing();
        double cosLat = Math.cos(Math.toRadians(y));
        if (hdg) lastHdg = heading;
        // 패싱 두 번 → 알림 중 카메라 '이 방향 아님'
        long pd = s.passDoubleMs;
        if (pd != passHandled) { passHandled = pd; if (now - pd < 3000) blockActive(); }

        // 구간단속 중: 달린 거리 쌓기 (GPS 속도, 없으면 계기 속도)
        if (secLim > 0) {
            float mps = loc.hasSpeed() ? loc.getSpeed() : s.displaySpeed() / 3.6f;
            secRun += mps * Math.min(5000, now - secLast) / 1000f;
            secLast = now;
            if (now > secUntil || (secTotal > 0 && secRun > secTotal + 2000)) secLim = 0;
        }

        // 화면 표시: 카메라까지 40초 남았을 때 (300~1500m), '잡음' 소리: 25초 남았을 때 (200~1000m)
        float range = Math.max(300, Math.min(1500, kmh / 3.6f * 40));
        float soundRange = Math.max(200, Math.min(1000, kmh / 3.6f * 25));

        // ---- 지도 방식 ----
        if (m != null) {
            m.match(y, x, heading, hdg, now);
            // 알림 중인 카메라는 속도를 줄여 범위가 줄어도 지나갈 때까지 유지
            float r2 = mActive >= 0 ? Math.max(range, mLastD + 100) : range;
            int c = m.curLink >= 0 ? m.camAhead(r2, passed, now) : -1;
            for (int k = 0; k < 4 && c >= 0 && isBlocked(m.camLat(c), m.camLon(c), lastHdg); k++) {
                passed.put(c, now);   // '이 방향 아님' → 건너뛰고 그다음 카메라
                c = m.camAhead(r2, passed, now);
            }
            float d = m.aheadDist;
            if (mActive >= 0 && c != mActive) {   // 경로에서 사라짐: 바로 앞이었으면 지나간 것
                if (mLastD < 80) passCam(mActive, now);
                if (c < 0 && foundPlayed) sound.camLeave();   // 바로 다른 카메라로 넘어가면 '잡음' 소리만
                mActive = -1;
            }
            if (c >= 0) {
                if (c != mActive) foundPlayed = false;
                mActive = c;
                mLastD = d;
                found(c, d, soundRange);
                publish(c, Math.max(0, d), now);
            } else {
                s.camLim = 0;
            }
            publishSec(now);
            log(loc, kmh, now, m, c, d);
            return;
        }

        // ---- 알림 중인 카메라: 지났는지 ----
        if (active >= 0) {
            float d = dist(y, x, active, cosLat);
            float diff = hdg ? angDiff(brg(y, x, active, cosLat), heading) : 0;
            if (d < 25 || diff > 100 || d > minD + 60) {
                passCam(active, now);
                if (foundPlayed) sound.camLeave();
                active = -1;
            } else {
                minD = Math.min(minD, d);
                found(active, d, soundRange);
                publish(active, d, now);
                publishSec(now);
                log(loc, kmh, now, null, active, d);
                return;
            }
        }

        // ---- 새 카메라 찾기: 앞쪽 ±30°, 속도에 따라 300~1000m ----
        if (hdg) {
            int cy = (int) (y * 100), cx = (int) (x * 100);
            int best = -1;
            float bestD = Float.MAX_VALUE;
            for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
                int[] L = grid.get(key(cy + dy, cx + dx));
                if (L == null) continue;
                for (int i : L) {
                    float d = dist(y, x, i, cosLat);
                    if (d > range || d >= bestD || d < 25) continue;
                    if (angDiff(brg(y, x, i, cosLat), heading) > 30) continue;
                    if (isBlocked(la[i] / 1e6, lo[i] / 1e6, heading)) continue;
                    Long t = passed.get(i);
                    if (t != null && now - t < 120_000) continue;
                    best = i;
                    bestD = d;
                }
            }
            if (best >= 0) {
                active = best;
                minD = bestD;
                foundPlayed = false;
                found(best, bestD, soundRange);
                publish(best, bestD, now);
                publishSec(now);
                log(loc, kmh, now, null, best, bestD);
                return;
            }
        }

        s.camLim = 0;
        publishSec(now);
        log(loc, kmh, now, null, -1, -1);
    }

    // ---------------- 주행 기록: cam_yyyyMMdd.csv (GPS마다 한 줄, 놓친 카메라 원인 찾기용) ----------------
    private String logMark = "";   // 이번 줄 표시 (block / unblock)
    private java.io.Writer logW;
    private String logDay;
    private int logN;

    private void log(Location loc, float kmh, long now, RoadMap m, int cam, float d) {
        java.io.File dir = DriveLogic.logDir;
        if (dir == null) return;
        try {
            java.util.Date t = new java.util.Date(now);
            String day = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(t);
            if (logW == null || !day.equals(logDay)) {
                if (logW != null) logW.close();
                java.io.File f = new java.io.File(dir, "cam_" + day + ".csv");
                boolean fresh = !f.exists();
                logW = new java.io.BufferedWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(f, true), "UTF-8"));
                logDay = day;
                if (fresh) logW.write("time,lat,lon,acc_m,gps_kmh,bearing,bearing_ok,kmh,map_ver,link,along_m,cam,cam_lim,cam_m,found,over,mark\n");
                cleanOldLogs(dir, now);
            }
            logW.write(String.format(java.util.Locale.US, "%s,%.6f,%.6f,%.0f,%.1f,%.0f,%d,%.0f,%d,%d,%.0f,%d,%d,%.0f,%d,%d,%s%n",
                    new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(t),
                    loc.getLatitude(), loc.getLongitude(), loc.hasAccuracy() ? loc.getAccuracy() : -1f,
                    kmh, loc.hasBearing() ? loc.getBearing() : -1f, loc.hasBearing() ? 1 : 0, s.displaySpeed(),
                    m != null ? m.version : 0, m != null ? m.curLink : -1, m != null ? m.curAlong : -1f,
                    cam, cam >= 0 ? cLim(cam) : 0, d, foundPlayed ? 1 : 0, s.overLimit(now) ? 1 : 0, logMark));
            logMark = "";
            if (++logN % 10 == 0) logW.flush();
        } catch (Exception e) {
            logW = null;
        }
    }

    // ---------------- '이 방향 아님': 카메라 좌표 + 들어온 방향으로 폰에 저장 (지도 새로 받아도 유지) ----------------
    private final ArrayList<float[]> blocks = new ArrayList<>();   // {위도, 경도, 방향(-1 = 모름)}
    private float lastHdg = -1;
    private long passHandled;

    private java.io.File blockFile() { return new java.io.File(app.getFilesDir(), "cam_blocks.txt"); }

    private void loadBlocks() {
        ArrayList<float[]> L = new ArrayList<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(blockFile()))) {
            String ln;
            while ((ln = r.readLine()) != null) {
                String[] a = ln.split(",");
                if (a.length >= 3) L.add(new float[]{Float.parseFloat(a[0]), Float.parseFloat(a[1]), Float.parseFloat(a[2])});
            }
        } catch (Exception ignored) {}
        synchronized (blocks) { blocks.clear(); blocks.addAll(L); }
    }

    private void saveBlocks() {
        StringBuilder sb = new StringBuilder();
        synchronized (blocks) {
            for (float[] b : blocks) sb.append(String.format(java.util.Locale.US, "%.6f,%.6f,%.0f%n", b[0], b[1], b[2]));
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(blockFile())) {
            out.write(sb.toString().getBytes("UTF-8"));
        } catch (Exception ignored) {}
    }

    /** 30m 안, 방향 60° 안이면 '이 방향 아님' (반대 방향에서 오면 그대로 알림) */
    private boolean isBlocked(double cy, double cx, float hdg) {
        synchronized (blocks) {
            if (blocks.isEmpty()) return false;
            double cosLat = Math.cos(Math.toRadians(cy));
            for (float[] b : blocks) {
                double dy = (b[0] - cy) * 110540, dx = (b[1] - cx) * 111320 * cosLat;
                if (dx * dx + dy * dy > 900) continue;
                if (b[2] < 0 || hdg < 0 || angDiff(b[2], hdg) <= 60) return true;
            }
        }
        return false;
    }

    /** 알림 중 카메라를 '이 방향 아님'으로 저장 (화면 표지판 탭 / 패싱 두 번). 알림 중 카메라가 없으면 false */
    public boolean blockActive() {
        double cy, cx;
        int c;
        if (mm != null && mActive >= 0) { c = mActive; cy = mm.camLat(c); cx = mm.camLon(c); }
        else if (mm == null && active >= 0) { c = active; cy = la[c] / 1e6; cx = lo[c] / 1e6; }
        else return false;
        synchronized (blocks) { blocks.add(new float[]{(float) cy, (float) cx, lastHdg}); }
        saveBlocks();
        long now = System.currentTimeMillis();
        passed.put(c, now);
        mActive = active = -1;
        foundPlayed = false;
        s.camLim = 0;
        s.camBlockMs = now;
        logMark = "block";
        sound.camLeave();
        return true;
    }

    /** 방금 저장한 '이 방향 아님' 취소 */
    public void unblockLast() {
        synchronized (blocks) { if (!blocks.isEmpty()) blocks.remove(blocks.size() - 1); }
        saveBlocks();
        passed.clear();
        s.camBlockMs = 0;
        logMark = "unblock";
    }

    public int blockCount() { synchronized (blocks) { return blocks.size(); } }

    public void clearBlocks() {
        synchronized (blocks) { blocks.clear(); }
        saveBlocks();
    }

    /** cam_*.csv는 30일 지난 것 지움 */
    private static void cleanOldLogs(java.io.File dir, long now) {
        java.io.File[] fs = dir.listFiles();
        if (fs == null) return;
        for (java.io.File f : fs)
            if (f.getName().startsWith("cam_") && now - f.lastModified() > 30L * 86400_000L) f.delete();
    }

    /** 구간단속 화면값: 제한, 평균속도, 남은 거리 */
    private void publishSec(long now) {
        if (secLim <= 0) { s.secLim = 0; return; }
        float sec = (now - secStart) / 1000f;
        s.secAvg = sec >= 2 ? secRun / sec * 3.6f : s.displaySpeed();
        s.secTotal = secTotal;
        s.secRemain = secTotal > 0 ? Math.max(0, secTotal - secRun) : -1;
        s.secFixMs = now;
        s.secSchool = secSchool;
        s.secLim = secLim;
    }

    /** '잡음' 소리: 카메라까지 25초 안으로 들어오면 한 번 (구간 안 끝 카메라는 안 울림) */
    private void found(int c, float d, float soundRange) {
        if (foundPlayed || d > soundRange) return;
        foundPlayed = true;
        if (!(secLim > 0 && cType(c) == SEC_E)) sound.cam();
    }

    private void passCam(int i, long now) {
        passed.put(i, now);
        if (passed.size() > 200) passed.clear();
        if (cType(i) == SEC_S) {
            secLim = cLim(i);
            secStart = secLast = now;
            secUntil = now + 30 * 60_000L;
            secRun = 0;
            secTotal = mm != null ? mm.camSecLen(i) : secLen[i] * 10f;
            secSchool = mm != null && mm.camSchool(i);
        } else if (cType(i) == SEC_E) secLim = 0;
    }

    private int cType(int i) { return mm != null ? mm.camType(i) : type[i]; }
    private int cLim(int i) { return mm != null ? mm.camLim(i) : lim[i]; }

    private void publish(int i, float d, long now) {
        int t = cType(i);
        if (secLim > 0 && t == SEC_E) {   // 구간 안: 끝 카메라는 구간 화면 그대로, 거리만 (300m 안 순간 속도 경고용)
            s.camLim = 0;
            s.secEndDist = d;
            s.secEndFixMs = now;
            return;
        }
        s.camArmed = foundPlayed;
        s.camKind = KIND[t >= 0 && t < KIND.length ? t : 0];
        s.camSchool = mm != null && mm.camSchool(i);
        s.camLim = cLim(i);
        s.camDist = d;
        s.camFixMs = now;
    }

    private float dist(double y, double x, int i, double cosLat) {
        double dy = (la[i] / 1e6 - y) * 110540, dx = (lo[i] / 1e6 - x) * 111320 * cosLat;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private float brg(double y, double x, int i, double cosLat) {
        double dy = (la[i] / 1e6 - y) * 110540, dx = (lo[i] / 1e6 - x) * 111320 * cosLat;
        double b = Math.toDegrees(Math.atan2(dx, dy));
        return (float) (b < 0 ? b + 360 : b);
    }

    private static float angDiff(float a, float b) {
        float d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }
}
