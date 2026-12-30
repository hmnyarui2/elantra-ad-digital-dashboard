package kr.hmnya.gauge;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.channels.FileChannel;
import java.util.HashMap;

/**
 * 전국 도로망(국토부 표준노드링크) + 단속카메라 — 맵매칭용. 파일은 roads.bin (앱 files 폴더, GitHub 'roads' 릴리스에서 받음).
 * 링크 = 한 방향 도로 조각(시작 노드 → 끝 노드). 왕복 도로는 방향마다 링크가 따로.
 * GPS 위치·진행 방향으로 지금 링크를 잡고, 그 링크 끝에서 가장 곧게 이어지는 링크를 따라 앞쪽 경로를 만든 뒤
 * 경로 위 링크에 붙은 카메라만 알림 → 옆길·(분리된 도로의) 반대 방향 카메라 안 잡음.
 * 파일을 통째로 메모리에 올리지 않고 mmap으로 필요한 칸만 읽음.
 *
 * 파일 구조 (빅엔디언): 헤더 16 int (magic 'RDS1', 버전, 링크 수, 노드 수, 카메라 수, 칸 원점 위도·경도(0.01° 단위), 행, 열)
 *  + 구간 시작 위치 11개: 칸 색인, 칸 링크 목록, 링크 좌표 위치, 좌표, 시작 노드, 끝 노드,
 *    노드 → 나가는 링크 색인·목록, 카메라(int 위도e6, int 경도e6, byte 제한, byte 종류, ushort 구간 길이 10m), 카메라 → 링크 색인·목록
 *  좌표: 링크마다 첫 점 int 위도e5·경도e5, 다음 점부터 short 차이(e5)
 */
public final class RoadMap {
    public final int version, nLinks, nCams;
    private final int lat0, lon0, rows, cols;
    private final IntBuffer tIdx, tList, ptOff, fNode, tNode, noIdx, noList, clIdx, clList;
    private final ByteBuffer pts, cams;
    /** 링크 → 붙은 카메라들 */
    private final HashMap<Integer, int[]> linkCams = new HashMap<>();

    private RoadMap(ByteBuffer b) {
        if (b.getInt(0) != 0x52445331) throw new IllegalArgumentException("not roads.bin");
        version = b.getInt(4);
        nLinks = b.getInt(8);
        nCams = b.getInt(16);
        lat0 = b.getInt(20);
        lon0 = b.getInt(24);
        rows = b.getInt(28);
        cols = b.getInt(32);
        int[] o = new int[12];
        for (int i = 0; i < 11; i++) o[i] = b.getInt(64 + i * 4);
        o[11] = b.capacity();
        tIdx = ints(b, o[0], o[1]);
        tList = ints(b, o[1], o[2]);
        ptOff = ints(b, o[2], o[3]);
        pts = slice(b, o[3], o[4]);
        fNode = ints(b, o[4], o[5]);
        tNode = ints(b, o[5], o[6]);
        noIdx = ints(b, o[6], o[7]);
        noList = ints(b, o[7], o[8]);
        cams = slice(b, o[8], o[9]);
        clIdx = ints(b, o[9], o[10]);
        clList = ints(b, o[10], o[11]);
        // 링크 → 카메라 (카메라 3만 개 정도라 메모리에)
        HashMap<Integer, int[]> m = linkCams;
        for (int c = 0; c < nCams; c++) {
            for (int k = clIdx.get(c); k < clIdx.get(c + 1); k++) {
                int li = clList.get(k);
                int[] a = m.get(li);
                if (a == null) a = new int[]{c};
                else { a = java.util.Arrays.copyOf(a, a.length + 1); a[a.length - 1] = c; }
                m.put(li, a);
            }
        }
    }

    private static ByteBuffer slice(ByteBuffer b, int from, int to) {
        ByteBuffer d = b.duplicate();
        d.position(from);
        d.limit(to);
        return d.slice();
    }

    private static IntBuffer ints(ByteBuffer b, int from, int to) { return slice(b, from, to).asIntBuffer(); }

    public static RoadMap open(File f) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            ByteBuffer b = raf.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
            return new RoadMap(b);
        }
    }

    // ---------------- 카메라 ----------------
    public double camLat(int c) { return cams.getInt(c * 12) / 1e6; }
    public double camLon(int c) { return cams.getInt(c * 12 + 4) / 1e6; }
    public int camLim(int c) { return cams.get(c * 12 + 8); }
    public int camType(int c) { return cams.get(c * 12 + 9) & 0x0F; }
    /** 어린이보호구역 카메라 (경고 여유 없음) */
    public boolean camSchool(int c) { return (cams.get(c * 12 + 9) & 0x10) != 0; }
    /** 구간 길이 m (구간 시작만, 0 = 모름) */
    public float camSecLen(int c) { return (cams.getShort(c * 12 + 10) & 0xffff) * 10f; }

    // ---------------- 링크 좌표 (위치 기준 평면 m) ----------------
    private int nPts(int li) { return 1 + (ptOff.get(li + 1) - ptOff.get(li) - 8) / 4; }

    /** 링크 좌표를 기준점(y0,x0) 둘레 m 단위로 xs, ys에. 점 개수 반환 */
    private int load(int li, double y0, double x0, double cosLat, float[] xs, float[] ys) {
        int o = ptOff.get(li), n = Math.min(nPts(li), xs.length);
        int a = pts.getInt(o), b = pts.getInt(o + 4);
        o += 8;
        for (int i = 0; i < n; i++) {
            if (i > 0) { a += pts.getShort(o); b += pts.getShort(o + 2); o += 4; }
            ys[i] = (float) ((a / 1e5 - y0) * 110540);
            xs[i] = (float) ((b / 1e5 - x0) * 111320 * cosLat);
        }
        return n;
    }

    private final float[] xs = new float[4096], ys = new float[4096];

    /** 투영 결과 */
    private float pDist, pAlong, pLen, pBrg;

    /** 점(0,0)을 링크 li에 투영: 거리, 링크 시작부터 거리, 링크 길이, 그 자리 방향 */
    private void project(int li, double y0, double x0, double cosLat) {
        int n = load(li, y0, x0, cosLat, xs, ys);
        float best = Float.MAX_VALUE, acc = 0, along = 0, brg = 0;
        for (int i = 0; i + 1 < n; i++) {
            float dx = xs[i + 1] - xs[i], dy = ys[i + 1] - ys[i];
            float L2 = dx * dx + dy * dy, L = (float) Math.sqrt(L2);
            float t = L2 == 0 ? 0 : Math.max(0, Math.min(1, -(xs[i] * dx + ys[i] * dy) / L2));
            float qx = xs[i] + t * dx, qy = ys[i] + t * dy;
            float d = (float) Math.sqrt(qx * qx + qy * qy);
            if (d < best) { best = d; along = acc + t * L; brg = bearing(dx, dy); }
            acc += L;
        }
        if (n == 1) best = (float) Math.sqrt(xs[0] * xs[0] + ys[0] * ys[0]);
        pDist = best; pAlong = along; pLen = acc; pBrg = brg;
    }

    private static float bearing(float dx, float dy) {
        float b = (float) Math.toDegrees(Math.atan2(dx, dy));
        return b < 0 ? b + 360 : b;
    }

    static float angDiff(float a, float b) {
        float d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }

    /** 링크 시작·끝 방향 (마지막 구간 / 첫 구간) */
    private float endBrg(int li, boolean end) {
        int n = load(li, 37, 127, 0.8, xs, ys);
        if (n < 2) return 0;
        return end ? bearing(xs[n - 1] - xs[n - 2], ys[n - 1] - ys[n - 2]) : bearing(xs[1] - xs[0], ys[1] - ys[0]);
    }

    private float length(int li) {
        int n = load(li, 37, 127, 0.8, xs, ys);
        float acc = 0;
        for (int i = 0; i + 1 < n; i++) acc += (float) Math.hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i]);
        return acc;
    }

    // ---------------- 맵매칭 ----------------
    /** 지금 링크 (-1 = 못 잡음), 링크 시작부터 거리 */
    public int curLink = -1;
    public float curAlong;
    private long curMs;

    /**
     * GPS 한 번. hdgOk = 진행 방향 믿을 만함(속도 있음).
     * 반경 35m 안, 방향 차이 50° 안 링크 중 거리 + 방향 차이로 고름. 지금 링크·그 다음 링크면 가산점.
     */
    public void match(double lat, double lon, float heading, boolean hdgOk, long now) {
        double cosLat = Math.cos(Math.toRadians(lat));
        int cy = (int) Math.floor(lat * 100) - lat0, cx = (int) Math.floor(lon * 100) - lon0;
        // 칸 안 위치 (가장자리 40m 안이면 옆 칸도)
        double fy = lat * 100 - Math.floor(lat * 100), fx = lon * 100 - Math.floor(lon * 100);
        int y0 = fy < 0.04 ? -1 : 0, y1 = fy > 0.96 ? 1 : 0, x0 = fx < 0.05 ? -1 : 0, x1 = fx > 0.95 ? 1 : 0;
        int prevEnd = curLink >= 0 ? tNode.get(curLink) : -1;
        int best = -1;
        float bestScore = Float.MAX_VALUE, bestAlong = 0;
        for (int dy = y0; dy <= y1; dy++) for (int dx = x0; dx <= x1; dx++) {
            int r = cy + dy, c = cx + dx;
            if (r < 0 || r >= rows || c < 0 || c >= cols) continue;
            int t = r * cols + c;
            for (int k = tIdx.get(t), e = tIdx.get(t + 1); k < e; k++) {
                int li = tList.get(k);
                if (li == best) continue;
                project(li, lat, lon, cosLat);
                if (pDist > 35) continue;
                float ad = hdgOk ? angDiff(pBrg, heading) : 0;
                if (ad > 50) continue;
                float score = pDist + ad * 0.4f;
                if (li == curLink) score -= 12;
                else if (prevEnd >= 0 && fNode.get(li) == prevEnd) score -= 8;
                if (score < bestScore) { bestScore = score; best = li; bestAlong = pAlong; }
            }
        }
        if (best >= 0) {
            curLink = best;
            curAlong = bestAlong;
            curMs = now;
        } else if (now - curMs > 5000) {
            curLink = -1;   // 5초 넘게 못 잡으면 놓음
        }
    }

    /** 앞쪽 경로 위 가장 가까운 카메라 (없으면 -1). aheadDist에 경로 따라 거리(m) */
    public float aheadDist;

    public int camAhead(float range, HashMap<Integer, Long> skip, long now) {
        if (curLink < 0) return -1;
        int li = curLink;
        float offset = -curAlong;   // 지금 위치 기준 링크 시작 위치
        int bestCam = -1;
        float bestD = Float.MAX_VALUE;
        int prevFrom = -1;
        for (int step = 0; step < 40 && offset < range; step++) {
            int[] cs = linkCams.get(li);
            if (cs != null) {
                for (int c : cs) {
                    Long t = skip.get(c);
                    if (t != null && now - t < 120_000) continue;
                    double la = camLat(c), lo = camLon(c);
                    project(li, la, lo, Math.cos(Math.toRadians(la)));
                    float d = offset + pAlong;
                    if (d > -5 && d < range && d < bestD) { bestD = d; bestCam = c; }
                }
            }
            if (bestCam >= 0) break;   // 이 링크에서 찾았으면 더 멀리 안 봄
            // 다음 링크: 끝 노드에서 나가는 링크 중 가장 곧게 이어지는 것 (되돌아가는 링크 제외, 60° 안)
            float len = length(li);
            offset += len;
            int end = tNode.get(li), from = fNode.get(li);
            float eb = endBrg(li, true);
            int next = -1;
            float nd = 60;
            for (int k = noIdx.get(end), e = noIdx.get(end + 1); k < e; k++) {
                int n2 = noList.get(k);
                if (tNode.get(n2) == from || n2 == prevFrom) continue;
                float a = angDiff(endBrg(n2, false), eb);
                if (a < nd) { nd = a; next = n2; }
            }
            if (next < 0) break;
            prevFrom = li;
            li = next;
        }
        aheadDist = bestD;
        return bestCam;
    }
}
