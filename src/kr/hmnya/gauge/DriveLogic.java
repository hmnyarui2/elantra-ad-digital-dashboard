package kr.hmnya.gauge;

import java.util.ArrayList;
import java.util.List;

/** 시프트/레드존 경고, 레브매칭 판정, 오늘 주행 통계. 데이터 스레드에서 호출됨. */
public final class DriveLogic implements CanDecoder.Listener {

    public static final class Shot {
        public final long timeMs;
        public final int fromGear, toGear;
        public final int delta;     // 접점 rpm - 그 순간 정답 rpm (음수 = 블리핑 부족)
        public final int target;    // 접점 순간 정답 rpm
        public final int swing;     // 판정값: 접점 뒤 0.4초 안에 rpm이 접점 값에서 가장 멀리 간 폭. 부호는 delta 방향 (+ 높았음, − 낮았음)
        public final char grade;
        public final int biteRpm;   // 클러치가 물리기 시작한 순간 rpm
        public final int peakRpm;   // 클러치 밟는 동안 최고 rpm (블리핑 세기)
        public final int shock;     // 접점~완전 연결 사이 rpm 최대 변화율 (rpm/s, 자연 감속분 제외)
        public final boolean up;    // true = 업시프트
        public final int shiftMs;   // 클러치 밟음 → 완전 연결까지 걸린 시간
        Shot(long t, int from, int to, int delta, int target, int swing, char grade, int biteRpm, int peakRpm, int shock, int shiftMs) {
            this.timeMs = t; this.fromGear = from; this.toGear = to;
            this.delta = delta; this.target = target; this.swing = swing; this.grade = grade;
            this.biteRpm = biteRpm; this.peakRpm = peakRpm; this.shock = shock;
            this.up = to > from; this.shiftMs = shiftMs;
        }
    }

    /** 피크/평균 하나 */
    public static final class Stat {
        public float peak = Float.NaN;
        private double sum;
        private long n;
        void add(float v) {
            if (Float.isNaN(v)) return;
            if (Float.isNaN(peak) || v > peak) peak = v;
            sum += v; n++;
        }
        public float avg() { return n == 0 ? Float.NaN : (float) (sum / n); }
    }

    private final VehicleState s;
    private final Sound sound;

    // 경고 상태 (UI가 읽음)
    public volatile boolean shiftActive;
    public volatile boolean redlineActive;
    public volatile int targetRpm;          // 클러치 밟은 동안 목표 rpm (0 = 없음)
    public volatile int lastGear = 0;       // 마지막으로 판정된 1~6단 (클러치 밟는 동안 '현재 단' 표시용)
    private boolean blockWarned = false;    // 이번 클러치에서 '아랫단 불가' 경고를 이미 울렸나
    public volatile boolean targetUp;       // 목표가 업시프트 기준이면 true
    private long throttleHighMs;            // 액셀을 마지막으로 15% 넘게 밟은 시각 (업시프트 의도 판단)
    private boolean upIntent;
    private float idleRpm = 0;              // 정차 중 측정한 공회전 rpm (0 = 아직 모름)
    private long upFastMs = 0;              // 업시프트 빠른 연결 확인 시각 (액셀 밟고 0.1초 연결)
    private int upFastGear = 0;

    /** 지금 공회전 rpm: 정차 중 잰 값, 아직 못 쟀으면 수온으로 추정 (예열 후 약 700) */
    private float idleNow() {
        if (idleRpm > 0) return idleRpm;
        return s.coolantC >= 70 ? Config.IDLE_WARM_GUESS : Config.IDLE_COLD_GUESS;
    }
    public volatile Shot lastShot;          // 최근 결과 (UI가 3초간 표시)
    /** 화면 기어: -2 후진, -1 클러치 밟음, 0 중립, 1~6 단. 판정이 GEAR_HOLD_MS 동안 유지될 때만 바뀜 */
    public volatile int displayGear = 0;
    private int gearCand = Integer.MIN_VALUE;
    private long gearCandSince;

    // 예열: 0 냉간, 1 예열 중, 2 거의 완료, 3 완료 (수온 모르면 3으로 봄)
    public volatile int warmStage = 3;
    public volatile int redlineNow = Config.REDLINE_RPM;   // 지금 적용 중인 경고 rpm
    public volatile long warmupSec = -1;                    // 시동부터 예열 완료까지 (-1 = 아직/모름)
    private long engineStartMs = 0;
    private boolean warmAnnounced = false, coldAtStart = false;
    // 시동 점검: 시동 후 CHECK_MS 뒤 한 번 판정. checkMsg는 UI가 몇 초 표시
    public volatile String checkMsg = null;
    public volatile long checkMsgMs = 0;
    private boolean checkDone = false;

    // 레드존 예측용
    private float lastRpm;
    private long lastRpmMs;
    private float slopeRpmPerS;

    // 레브매칭 상태
    private enum St { IDLE, PRESSED, SETTLING }
    private St st = St.IDLE;
    private float stableRatio;              // 클러치 연결 상태의 rpm/속도
    private int gearBefore;
    private long pressMs, releaseMs;

    // 레브매칭 분석용 기록: 10ms 간격 rpm·바퀴속도 (약 5초)
    private static final int BUF = 512;
    private final long[] bT = new long[BUF];
    private final float[] bRpm = new float[BUF], bSpd = new float[BUF], bThr = new float[BUF];
    private final float[] bLongG = new float[BUF], bLatG = new float[BUF], bBrake = new float[BUF];   // ESP12 전후·횡 G, 브레이크 압력 (충격 분석용)
    private int bN = 0;                     // 지금까지 쓴 개수 (인덱스 = bN % BUF)
    /** 다운시프트마다 기록을 CSV로 남길 폴더 (MainActivity가 설정, 기준값 다듬기용) */
    public static volatile java.io.File logDir;
    private boolean prevClutch;

    // 사운드 반복 타이밍
    private long lastShiftBeep, lastRedBeep, lastOverChime;

    // 통계
    public final List<Shot> shots = new ArrayList<>();
    public final Stat rpmStat = new Stat(), speedStat = new Stat(), boostStat = new Stat(),
            latStat = new Stat(), brakeGStat = new Stat(), brakeBarStat = new Stat(),
            coolantStat = new Stat(), iatStat = new Stat();
    public volatile long movingMs;
    public volatile double distanceKm;
    public volatile int redlineHits;
    private long over5000Ms;
    private long lastStatMs;
    private boolean wasRed;

    public DriveLogic(VehicleState s, Sound sound) {
        this.s = s;
        this.sound = sound;
    }

    public synchronized List<Shot> shotsCopy() { return new ArrayList<>(shots); }

    /** 기록 탭 "로그 삭제": 변속 로그(shift_*.csv, 옛 형식 포함)·기어 표시 로그(gear_*.csv) 전부 지우고 화면 기록도 비움. 지운 파일 수 */
    public int clearShiftLogs() {
        synchronized (this) { shots.clear(); }
        lastShot = null;
        int k = 0;
        java.io.File dir = logDir;
        java.io.File[] fs = dir != null ? dir.listFiles() : null;
        if (fs != null) for (java.io.File f : fs) {
            String nm = f.getName();
            if ((nm.startsWith("shift_") || nm.startsWith("gear_")) && nm.endsWith(".csv") && f.delete()) k++;
        }
        return k;
    }
    public float over5000Pct() { return movingMs == 0 ? 0 : over5000Ms * 100f / movingMs; }

    private boolean lastTurnOn;

    @Override
    public void onEngineUpdate(long now) {
        float rpm = s.rpm;
        // RPM 상승 속도 (지수 평활)
        if (lastRpmMs != 0 && now > lastRpmMs) {
            float inst = (rpm - lastRpm) * 1000f / (now - lastRpmMs);
            inst = Math.max(-20000f, Math.min(15000f, inst)); // 실제 엔진이 낼 수 없는 급변은 자름
            slopeRpmPerS = slopeRpmPerS * 0.7f + inst * 0.3f;
        }
        lastRpm = rpm;
        lastRpmMs = now;

        warmup(now, rpm);

        // ---- 레드존: 지연만큼 미리 (예열 전엔 낮춘 값) ----
        float predicted = rpm + Math.max(0, slopeRpmPerS) * Config.REDLINE_LEAD_MS / 1000f;
        boolean red = predicted >= redlineNow;
        redlineActive = red;
        if (red && now - lastRedBeep >= 120) { sound.redline(); lastRedBeep = now; }
        if (red && !wasRed) redlineHits++;
        wasRed = red;

        // ---- 시프트 알림 (레드존 아닐 때, 클러치 안 밟았을 때) ----
        boolean shift = !red && !s.clutch && rpm >= Math.min(Config.SHIFT_RPM, redlineNow - 500);
        shiftActive = shift;
        if (shift && now - lastShiftBeep >= 220) { sound.shift(); lastShiftBeep = now; }

        // ---- 방향지시등 소리: 화면 화살표와 같은 박자 (켜짐 A6, 꺼짐 F#6) ----
        boolean ton = s.turnOn(now);
        if (ton != lastTurnOn) {
            if (ton) sound.turnOn(); else if (s.turnDir(now) != 0) sound.turnOff();
            lastTurnOn = ton;
        }

        // ---- 단속 카메라 앞 제한속도 초과(구간단속은 평균 초과) 동안 킨콘 반복 ----
        if (s.overLimit(now) && now - lastOverChime >= 1150) { sound.overspeed(); lastOverChime = now; }

        gearFilter(now);
        gTrack(now);
        revMatch(now);
        stats(now);
    }

    /**
     * 기어 표시 안정화. 변속·반클러치 중에는 rpm/속도 비가 계속 변하니까
     * 같은 판정이 일정 시간 이어질 때만 표시를 바꿈.
     * 주행 중 N은 판정되면 클러치 밟을 때까지 고정 (감속 중 비율이 흘러 단수가 차례로 바뀌는 것 막음).
     * (정차 중 클러치를 떼고 시동이 살아 있으면 중립밖에 없음)
     */
    private float ratioEma = 0;
    private long badSince = 0;
    // 0.1초마다 비율·속도·rpm 기록 (최근 16칸 ≈ 1.6초)
    private final float[] ratioHist = new float[16], spdHist = new float[16], rpmHist = new float[16];
    private float spdEma = 0, rpmEma = 0;
    private long noMatchSince = 0;          // 공회전+액셀 0인데 어느 단과도 안 맞기 시작한 시각 (말타기 순간 튐 걸러냄)
    private int histIdx = 0;
    private long histLast = 0;
    private boolean coastN = false;         // 주행 중 N 판정됨 → 클러치 밟을 때까지 고정
    private long escSince = 0;              // N 고정 중 기어 복귀 조건이 이어지기 시작한 시각
    private long lastGasMs = 0;             // 액셀을 마지막으로 3% 넘게 밟은 시각
    // rpm 혼자 떨어짐 감시 (매 샘플): 최저값보다 15rpm 넘게 오르면 새로 시작 → 변속 후 출렁임은 못 이어감
    private long decT0 = 0;
    private float decRpm0, decSpd0, decMin;
    private boolean freshClutch = true;     // 클러치 뗀 뒤 아직 단을 못 정함 → 비율이 0.3초 안정해야 첫 단 표시
    private long freshT0 = 0;               // 클러치 뗀 뒤 첫 판정 시각
    private String gearWhy = "";            // 기어 표시 로그용: 이번 표시의 근거

    private void resetRatio() {
        ratioEma = 0;
        spdEma = 0;
        rpmEma = 0;
        noMatchSince = 0;
        histIdx = 0;
        coastN = false;
        escSince = 0;
        decT0 = 0;
        freshClutch = true;
        freshT0 = 0;
    }

    /** k칸 이전 기록 (0 = 가장 최근) */
    private float h(float[] a, int k) { return a[(histIdx - 1 - k) & 15]; }

    /** rpm 혼자 떨어짐 (N으로 뺀 직후): 액셀 0으로 0.4초 넘게 rpm이 계속 내려가며 200 넘게 떨어졌는데 속도는 거의 그대로 */
    private boolean rpmFreeDecay(long now, float rpm, float spd) {
        if (s.throttlePct >= 3 || decT0 == 0 || rpm > decMin + 15) {
            decT0 = now; decRpm0 = rpm; decSpd0 = spd; decMin = rpm;
            return false;
        }
        decMin = Math.min(decMin, rpm);
        if (now - decT0 < Config.N_DECAY_STEPS * 100L || decRpm0 - rpm < Config.N_DECAY_RPM) return false;
        float dr = (float) Math.log(decRpm0 / rpm);
        float ds = (float) Math.abs(Math.log(spd / decSpd0));
        return ds < dr * Config.N_DECAY_SPD_FRAC;
    }

    /** 비율 흐름 (N으로 감속, rpm 800~1200에 머묾): 1초 동안 액셀 0, rpm 1300 미만, 비율이 한 방향으로만 4% 넘게 변함 */
    private boolean ratioDrift(long now) {
        int n = Config.N_DRIFT_STEPS;
        if (histIdx <= n || now - lastGasMs < n * 100L) return false;
        for (int k = 0; k <= n; k++) if (h(rpmHist, k) >= Config.N_DRIFT_MAX_RPM) return false;
        int sign = 0;
        for (int k = 0; k < n; k++) {
            float d = (float) Math.log(h(ratioHist, k) / h(ratioHist, k + 1));
            if (Math.abs(d) < 0.002f) continue;          // 거의 그대로인 칸은 방향 판단에서 뺌
            int sg = d > 0 ? 1 : -1;
            if (sign == 0) sign = sg;
            else if (sg != sign) return false;           // 오르내림 = 기어 물린 출렁임 (말타기)
        }
        return Math.abs(Math.log(h(ratioHist, 0) / h(ratioHist, n))) > Config.N_DRIFT;
    }

    private void gearFilter(long now) {
        int before = displayGear;
        gearFilterInner(now);
        if (displayGear != before) logGear(before, displayGear);
    }

    private void gearFilterInner(long now) {
        if (s.throttlePct >= 3) lastGasMs = now;
        if (s.reverse) {                      // 후진 스위치가 켜져 있으면 클러치와 상관없이 R
            displayGear = -2;
            gearCand = -2;
            badSince = 0;
            gearWhy = "reverse";
            resetRatio();
            return;
        }
        if (s.clutch) {                       // 클러치는 바로 표시 (N 고정도 여기서 풀림)
            displayGear = -1;
            gearCand = -1;
            badSince = 0;
            gearWhy = "clutch";
            resetRatio();
            return;
        }
        float spd = s.gearSpeed(), rpm = s.rpm;
        int cand;
        if (spd < 3 || rpm < 600) {
            cand = 0;                         // 정차 + 클러치 뗌 + 시동 = 중립
            gearWhy = "stop";
            resetRatio();
        } else {
            // rpm·속도 비를 부드럽게 (약 0.05~0.1초)
            float r = spd / (rpm / 1000f);
            ratioEma = ratioEma == 0 ? r : ratioEma + 0.1f * (r - ratioEma);
            spdEma = spdEma == 0 ? spd : spdEma + 0.1f * (spd - spdEma);
            rpmEma = rpmEma == 0 ? rpm : rpmEma + 0.1f * (rpm - rpmEma);
            if (now - histLast >= 100) {
                ratioHist[histIdx & 15] = ratioEma;
                spdHist[histIdx & 15] = spdEma;
                rpmHist[histIdx & 15] = rpmEma;
                histIdx++;
                histLast = now;
            }
            float idle = idleNow();

            if (coastN) {
                // N 고정. 기어로 돌아가는 건: 액셀 밟았는데 비율이 한 단에 딱 붙어(±4%) 0.5초 넘게 안 흔들릴 때만
                float old5 = histIdx > 5 ? h(ratioHist, 5) : 0;
                float drift5 = old5 > 0 ? (float) Math.abs(Math.log(ratioEma / old5)) : 1;
                int eg = exactGear(ratioEma);
                boolean esc = s.throttlePct > Config.N_ESC_THROTTLE && rpm > idle + Config.N_ESC_MARGIN
                        && eg > 0 && drift5 < Config.N_ESC_DRIFT;
                if (!esc) escSince = 0;
                else if (escSince == 0) escSince = now;
                if (escSince == 0 || now - escSince < Config.N_ESC_MS) { displayGear = 0; gearCand = 0; return; }
                coastN = false;
                escSince = 0;
                gearWhy = "escape";
                displayGear = eg;
                gearCand = eg;
                gearCandSince = now;
                lastGear = eg;
                return;
            }

            // 1.5초 전과 비교: 기어가 물려 있으면 rpm이 속도를 같은 비율로 따라감, 중립이면 rpm은 공회전 고정인데 속도만 변함
            boolean have15 = histIdx > 15;
            float dSpd = have15 ? (float) Math.abs(Math.log(spdEma / spdHist[(histIdx - 16) & 15])) : 0;
            float dRpm = have15 ? (float) Math.abs(Math.log(rpmEma / rpmHist[(histIdx - 16) & 15])) : 0;
            boolean idleNoGas = Math.abs(rpm - idle) < Config.IDLE_BAND_RPM && s.throttlePct < 3;
            float spdOld = have15 ? spdHist[(histIdx - 16) & 15] : spdEma;
            boolean rpmFlatSpeedMoves = have15 && dSpd > 0.02f && Math.abs(spdEma - spdOld) >= Config.NEUTRAL_MIN_DSPD
                    && dRpm < 0.015f && dRpm < dSpd * 0.5f;
            boolean rpmTracksSpeed = have15 && dSpd > 0.02f && Math.abs(dRpm - dSpd) < 0.01f;           // 기어 특징
            // 어느 단과도 안 맞음: 1초 넘게 계속일 때만 중립 근거로 씀 (말타기 출렁임은 0.3~0.5초 주기라 못 넘음)
            boolean noMatch = idleNoGas && histIdx > 5 && nearestGear(ratioEma) == 0;
            if (!noMatch) noMatchSince = 0;
            else if (noMatchSince == 0) noMatchSince = now;
            boolean noMatchLong = noMatch && now - noMatchSince >= Config.NEUTRAL_NOMATCH_MS;

            boolean decay = rpmFreeDecay(now, rpm, spd);   // 매 샘플 갱신해야 해서 먼저 부름
            String nWhy = decay ? "decay"
                    : ratioDrift(now) ? "drift"
                    : idleNoGas && rpmFlatSpeedMoves ? "flat"
                    : noMatchLong ? "nomatch" : null;
            cand = nearestGear(ratioEma);
            // 공회전 rpm인데 3단 이상과 맞음: 처음 1.5초는 지켜보고, 그 뒤에도 rpm이 속도를 안 따라가면 중립
            if (nWhy == null && idleNoGas && cand >= 3) {
                if (!have15) return;
                // 냉간(공회전 900 근처)엔 3·4단 저속 주행 rpm이 공회전과 겹침 → 비율이 그 단에 1.5초 딱 붙어 있으면 기어
                float r15 = ratioHist[(histIdx - 16) & 15];
                boolean heldGear = exactGear(ratioEma) == cand && Math.abs(Math.log(ratioEma / r15)) < 0.015f;
                if (!rpmTracksSpeed && !heldGear) nWhy = "idle_hi";
            }
            if (nWhy != null) {
                coastN = true;
                escSince = 0;
                gearWhy = nWhy;
                displayGear = 0;
                gearCand = 0;
                return;
            }
            if (freshClutch && cand > 0) {
                // 클러치 뗀 직후: 비율이 그 단 ±4% 안에서 0.3초 안정해야 첫 단 표시 (N으로 감속 중 지나가는 단은 안 띄움).
                // 액셀 0 + 저rpm(N 감속 구간과 겹침)이면 1초 안정해야
                int win = s.throttlePct < 3 && rpm < Config.N_DRIFT_MAX_RPM ? Config.N_DRIFT_STEPS : 3;
                float oldW = histIdx > win ? h(ratioHist, win) : 0;
                boolean steady = oldW > 0 && Math.abs(Math.log(ratioEma / oldW)) < 0.015f && exactGear(ratioEma) == cand;
                if (freshT0 == 0) freshT0 = now;
                // 액셀 밟은 채 출렁임(말타기)으로 안정이 안 잡히면 1.5초 뒤엔 가까운 단으로 표시
                if (!steady && s.throttlePct >= 3 && now - freshT0 >= 1500) steady = true;
                // 액셀 0 + 3단 이상인데 1100rpm 미만: N 감속 중 우연히 비율이 맞은 것 (실제 그 단이면 거의 시동 꺼질 rpm)
                if (s.throttlePct < 3 && cand >= 3 && rpm < Config.FRESH_GEAR_MIN_RPM) steady = false;
                if (!steady) return;
                freshClutch = false;
                if (cand != gearCand) { gearCand = cand; gearCandSince = now - Config.GEAR_HOLD_MS; }   // 이미 안정 확인 → 바로 표시
            }
            if (cand == 0) {
                // 어느 단과도 안 맞음 (반클러치·휠스핀·순간 튐) → 1.5초 넘게 계속될 때만 중립
                if (badSince == 0) badSince = now;
                if (now - badSince < 1500 && displayGear != 0) return;   // 직전 단(또는 클러치 표시) 유지
                gearWhy = "nomatch_hold";
            } else {
                badSince = 0;
                gearWhy = "ratio";
            }
        }
        if (cand != gearCand) {
            gearCand = cand;
            gearCandSince = now;
        }
        // 같은 판정이 잠깐 이어질 때만 표시 바꿈
        if (now - gearCandSince >= Config.GEAR_HOLD_MS) {
            // 클러치 없이 다른 단 비율로 바뀜 + 액셀 0 = 기어 빼고 감속 중 다른 단 비율을 지나가는 것 (클러치 없이 넣지는 않음) → N
            if (displayGear > 0 && cand > 0 && cand != displayGear && !freshClutch && s.throttlePct < 3) {
                coastN = true;
                escSince = 0;
                gearWhy = "nocl";
                displayGear = 0;
                gearCand = 0;
                return;
            }
            displayGear = cand;
        }
        if (displayGear > 0) lastGear = displayGear;
    }

    private static String gearName(int g) {
        return g == -2 ? "R" : g == -1 ? "C" : g == 0 ? "N" : String.valueOf(g);
    }

    /** 기어 표시 로그: 하루 한 파일 gear_yyyyMMdd.csv, 표시가 바뀔 때마다 한 줄 (N 판정 검증용) */
    private void logGear(int from, int to) {
        java.io.File dir = logDir;
        if (dir == null) return;
        java.util.Date d = new java.util.Date();
        java.io.File f = new java.io.File(dir, "gear_" + new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(d) + ".csv");
        String line = String.format(java.util.Locale.US, "%s,%s,%s,%s,%.0f,%.1f,%.0f,%.2f,%.0f%n",
                new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(d),
                gearName(from), gearName(to), gearWhy, s.rpm, s.gearSpeed(), s.throttlePct, ratioEma, idleNow());
        boolean fresh = !f.exists();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, true)) {
            if (fresh) out.write("time,from,to,why,rpm,kmh,thr,kmh_per_1000,idle\n".getBytes("UTF-8"));
            out.write(line.getBytes("UTF-8"));
        } catch (Exception ignored) {}
    }

    /** 가장 가까운 단 (로그 비율 기준). 가장 가까운 단과도 ±GEAR_TOLERANCE 넘게 다르면 0 */
    static int nearestGear(float kmhPer1000) {
        if (kmhPer1000 <= 0) return 0;
        int best = 0;
        double bestErr = Double.MAX_VALUE;
        for (int i = 0; i < Config.KMH_PER_1000.length; i++) {
            double err = Math.abs(Math.log(kmhPer1000 / Config.KMH_PER_1000[i]));
            if (err < bestErr) { bestErr = err; best = i + 1; }
        }
        return bestErr <= Math.log(1 + Config.GEAR_TOLERANCE) ? best : 0;
    }

    private void record(long now) {
        if (bN > 0 && now - bT[(bN - 1) % BUF] < 10) return;
        int i = bN % BUF;
        bT[i] = now;
        bRpm[i] = s.rpm;
        bSpd[i] = s.gearSpeed();
        bThr[i] = s.throttlePct;
        bLongG[i] = s.longG;
        bLatG[i] = s.latG;
        bBrake[i] = s.brakeValid ? s.brakeBar : Float.NaN;
        bN++;
    }

    /**
     * 다운·업시프트 판정 (같은 방식).
     * 클러치 스위치는 페달을 살짝만 밟아도 켜지고 끝까지 떼야 꺼지는 것으로 보여서,
     * "클러치 뗌" 신호 시점엔 이미 반클러치로 rpm이 맞춰져 있음. 그래서 신호 대신 데이터로 접점을 찾음:
     *  1) 클러치 뗌 신호 뒤 rpm·속도 비가 어느 단과 맞고 0.1초 안정 → 완전 연결, 들어간 단 확정
     *  2) 기록 전체에 오차(t) = rpm − 그 단 정답 rpm
     *  3) 완전 연결 전 1초 안에서 rpm 기울기가 가장 크게 꺾인 곳 = 접점 (자유 회전 → 강제로 끌려감)
     *  4) 등급 = 접점 오차, 충격 = 접점~연결 사이 오차의 최대 변화율
     */
    private void revMatch(long now) {
        record(now);
        // 공회전 학습: 정차 + 클러치 뗌 + 액셀 0 + 공회전 범위면 천천히 따라감 (냉간 고공회전도 반영)
        if (s.gearSpeed() < 1 && !s.clutch && s.throttlePct < 3 && s.rpm > 500 && s.rpm < 1600)
            idleRpm = idleRpm == 0 ? s.rpm : idleRpm * 0.98f + s.rpm * 0.02f;
        if (s.throttlePct > 15) throttleHighMs = now;
        boolean clutch = s.clutch;
        float spd = s.gearSpeed(), rpm = s.rpm;
        switch (st) {
            case IDLE:
                if (!clutch && spd > 10 && rpm > 900) {
                    float r = rpm / spd;
                    stableRatio = stableRatio == 0 ? r : stableRatio * 0.8f + r * 0.2f;
                }
                if (clutch && !prevClutch && spd > 10 && stableRatio > 0) {
                    gearBefore = gearFromRatio(1000f / stableRatio);
                    pressMs = now;
                    blockWarned = false;
                    // 가속하다(1초 안에 액셀) 브레이크 없이 클러치 → 업시프트 의도
                    upIntent = now - throttleHighMs < 1000 && !s.brakeOn;
                    st = St.PRESSED;
                }
                break;
            case PRESSED:
                // 목표: 브레이크 밟음 → 한 단 아래, 가속하다 클러치 → 한 단 위
                if (gearBefore >= 2 && s.brakeOn) {
                    targetRpm = Math.round(spd / Config.KMH_PER_1000[gearBefore - 2] * 1000f);
                    targetUp = false;
                } else if (upIntent && gearBefore >= 1 && gearBefore < Config.KMH_PER_1000.length) {
                    targetRpm = Math.round(spd / Config.KMH_PER_1000[gearBefore] * 1000f);
                    targetUp = true;
                } else {
                    targetRpm = 0;
                }
                // 바로 아랫단으로 내리면 경고 rpm을 넘는 상황 → 낮은음 경고 (클러치 한 번에 1회)
                if (!blockWarned && gearBefore >= 2 && s.brakeOn) {
                    float down = spd / Config.KMH_PER_1000[gearBefore - 2] * 1000f;
                    if (down > redlineNow - Config.GEAR_LIMIT_MARGIN) {
                        blockWarned = true;
                        sound.block();
                    }
                }
                if (!clutch) {
                    releaseMs = now;
                    upFastMs = 0;
                    upFastGear = 0;
                    st = St.SETTLING;
                }
                if (spd < 5) { st = St.IDLE; targetRpm = 0; }
                break;
            case SETTLING:
                if (clutch) { st = St.PRESSED; break; }
                targetRpm = 0;
                if (now - releaseMs > 2000 || spd < 5) {   // 2초 안에 안 붙음 (중립/반클러치 유지) → 판정 안 함
                    st = St.IDLE;
                    break;
                }
                // 다운(더 낮은 단)은 0.1초만 안정되면 연결.
                // 업은 액셀을 밟고 있으면 0.1초 연결 확인 → 접점 데이터가 다 쌓이게 0.15초 더 기다렸다 판정
                // (중립에서 액셀을 밟으면 rpm이 혼자 움직여 0.1초 안정을 못 넘음). 액셀 안 밟은 업·같은 단은 0.3초
                int g = lockedGear(now, Config.LOCK_STABLE_DOWN_MS);
                if (g != 0 && g > gearBefore && gearBefore != 0 && s.throttlePct > Config.UP_FAST_THROTTLE && upFastMs == 0) {
                    upFastMs = now;
                    upFastGear = g;
                }
                if (upFastMs != 0) {
                    if (now - upFastMs < Config.UP_FAST_EXTRA_MS) break;
                    g = upFastGear;
                } else if (g == 0 || g >= gearBefore) g = lockedGear(now, Config.LOCK_STABLE_MS);
                if (g != 0) {
                    if (g != gearBefore && gearBefore != 0) analyze(now, g);   // 다운·업 모두 (같은 단이면 판정 안 함)
                    stableRatio = rpm / spd;
                    st = St.IDLE;
                }
                break;
        }
        prevClutch = clutch;
    }

    /**
     * 완전 연결 판정: 최근 windowMs 동안 비율이 어느 단과 ±LOCK_TOLERANCE 안에서 계속 맞으면 그 단, 아니면 0.
     * 중립 공회전(rpm 일정, 속도만 줄어 비율이 흐름)이나 공회전 근처+액셀 0은 연결로 안 봄.
     */
    private int lockedGear(long now, int windowMs) {
        if (bN < 4) return 0;
        int i1 = (bN - 1) % BUF;
        float idleLim = idleNow() + Config.LOCK_IDLE_MARGIN;
        if (bRpm[i1] < idleLim && bThr[i1] < 5) return 0;   // 공회전 근처 + 액셀 0 = 중립일 가능성
        int g = 0, cnt = 0;
        float rMin = Float.MAX_VALUE, rMax = 0;
        for (int k = bN - 1; k >= Math.max(0, bN - BUF); k--) {
            int i = k % BUF;
            if (bT[i] < now - windowMs) break;
            if (bRpm[i] < 600 || bSpd[i] < 5) return 0;
            float r = bSpd[i] / (bRpm[i] / 1000f);
            int gi = exactGear(r);
            if (gi == 0 || (g != 0 && gi != g)) return 0;
            g = gi;
            rMin = Math.min(rMin, r); rMax = Math.max(rMax, r);
            cnt++;
        }
        if (cnt < windowMs / 20) return 0;   // 데이터가 충분히 쌓여야 (10ms 간격 기준 절반 이상)
        if (rMax / rMin - 1 > 0.015f) return 0;           // 그 사이 비율이 1.5% 넘게 흐르면 (중립 타력 주행) 아님
        return g;
    }

    /** 비율이 어느 단과 ±LOCK_TOLERANCE 안이면 그 단 (기어 표시용 nearestGear보다 엄격) */
    static int exactGear(float kmhPer1000) {
        for (int i = 0; i < Config.KMH_PER_1000.length; i++)
            if (Math.abs(kmhPer1000 / Config.KMH_PER_1000[i] - 1) <= Config.LOCK_TOLERANCE) return i + 1;
        return 0;
    }

    private void analyze(long now, int toGear) {
        float k = Config.KMH_PER_1000[toGear - 1];
        // 클러치 밟기 0.2초 전부터 지금까지
        int n = 0;
        int first = Math.max(0, bN - BUF);
        int start = bN - 1;
        while (start > first && bT[start % BUF] >= pressMs - 200) start--;
        n = bN - start;
        if (n < 20) return;
        long[] t = new long[n];
        float[] rp = new float[n], e = new float[n], tr = new float[n], lg = new float[n], la = new float[n], bk = new float[n];
        boolean up = toGear > gearBefore;
        for (int j = 0; j < n; j++) {
            int i = (start + j) % BUF;
            t[j] = bT[i];
            rp[j] = bRpm[i];
            tr[j] = bThr[i];
            lg[j] = bLongG[i];
            la[j] = bLatG[i];
            bk[j] = bBrake[i];
            e[j] = bRpm[i] - bSpd[i] / k * 1000f;
        }
        int lock = n - 1;
        // 접점 찾기 (12/16 로그 180건 기준):
        //  클러치 밟은 동안 rpm은 거의 일직선으로 떨어지다가(자유 감소), 붙는 순간 그 직선에서 확 벗어남.
        //  - 자유 감소 시작: 업 = 액셀 뗀 뒤, 다운 = 블립 정점 뒤
        //  - 클러치 뗌(스위치 꺼짐) 0.25초 전 ~ 0.5초 뒤 사이에서,
        //    직전 0.2초를 직선으로 맞추고 다음 3점이 모두 45rpm 넘게 벗어나는 첫 지점의 바로 앞 = 접점
        //  - 못 찾으면 뗌 30ms 전 (로그상 접점은 거의 항상 뗌 0~30ms 전)
        int p0 = 0;
        while (p0 < lock && t[p0] < pressMs) p0++;
        int rel = p0;
        while (rel < lock && t[rel] < releaseMs) rel++;
        int s0 = p0;
        if (up) {
            while (s0 < lock && tr[s0] > 3) s0++;
        } else {
            for (int j = p0; j <= rel; j++) if (rp[j] > rp[s0]) s0 = j;
        }
        long lo = Math.max(t[s0] + 80, releaseMs - Config.BITE_PRE_MS), hi = releaseMs + Config.BITE_POST_MS;
        int bite = -1;
        for (int j = s0 + 1; j <= lock - Config.BITE_DEV_COUNT + 1 && t[j] <= hi; j++) {
            if (t[j] < lo) continue;
            int a = j;
            while (a > s0 && t[j] - t[a] < Config.BITE_FIT_MS) a--;
            if (t[j] - t[a] < Config.BITE_FIT_MS / 2) continue;
            // a..j-1 직선 맞춤 (최소제곱)
            double mx = 0, my = 0;
            int m = j - a;
            for (int q = a; q < j; q++) { mx += t[q]; my += rp[q]; }
            mx /= m; my /= m;
            double sxx = 0, sxy = 0;
            for (int q = a; q < j; q++) { double dx = t[q] - mx; sxx += dx * dx; sxy += dx * (rp[q] - my); }
            double kk = sxx > 0 ? sxy / sxx : 0, bb = my - kk * mx;
            boolean dev = true;
            for (int q = j; q < j + Config.BITE_DEV_COUNT; q++)
                if (Math.abs(rp[q] - (kk * t[q] + bb)) <= Config.BITE_DEV_RPM) { dev = false; break; }
            if (dev) { bite = j - 1; break; }
        }
        boolean found = bite >= 0;
        if (!found) {
            bite = rel;
            while (bite > 0 && t[bite] > releaseMs - Config.BITE_FALLBACK_MS) bite--;
        }
        int delta = Math.round(e[bite]);
        int target = Math.round(rp[bite] - e[bite]);
        // 충격: 접점 이후 오차의 최대 변화율 (오차를 쓰니 감속에 따른 자연스러운 rpm 변화는 빠짐)
        float shock = 0;
        for (int j = bite; j + 3 <= lock; j++) {
            float dt = (t[j + 3] - t[j]) / 1000f;
            if (dt > 0) shock = Math.max(shock, Math.abs(e[j + 3] - e[j]) / dt);
        }
        float peak = 0;
        for (int j = 0; j < n; j++) if (t[j] >= pressMs && t[j] <= t[bite]) peak = Math.max(peak, rp[j]);

        // 튄 폭: 접점 뒤 SWING_MS 동안 rpm이 접점 값에서 가장 멀리 간 거리 (붙는 순간 오차 + 목표를 지나친 출렁임).
        // 12/19·12/22 로그 426건에서 실제 전후 G 흔들림과의 순위 상관: 붙는 순간 오차 0.65 → 튄 폭 0.77 (다운 0.54 → 0.74)
        float sw = 0;
        for (int j = bite; j <= lock && t[j] <= t[bite] + Config.SWING_MS; j++) sw = Math.max(sw, Math.abs(rp[j] - rp[bite]));
        int swing = Math.round(sw) * (delta < 0 ? -1 : 1);
        char gr = grade(swing);
        Shot shot = new Shot(now, gearBefore, toGear, delta, target, swing, gr, Math.round(rp[bite]), Math.round(peak),
                Math.round(shock), (int) (t[lock] - pressMs));
        synchronized (this) { shots.add(shot); }
        lastShot = shot;
        sound.grade(gr);
        writeLog(shot, t, rp, e, tr, lg, la, bk, bite, lock, found ? "found" : "fallback");
    }

    /**
     * 변속 기록: 하루 한 파일 shift_yyyyMMdd.csv 에 변속 한 건씩 덧붙임.
     * 한 건을 메모리에서 다 만든 뒤 한 번에 써서, 앱이 중간에 꺼져도 그 한 건만 잘리고 앞 기록은 안전.
     * 각 건은 "# up 3->4 grade ... time HH:mm:ss" 요약 줄로 시작 → 분석할 때 이 줄로 나눔.
     */
    private void writeLog(Shot sh, long[] t, float[] rp, float[] e, float[] tr, float[] lg, float[] la, float[] bk, int bite, int lock, String how) {
        java.io.File dir = logDir;
        if (dir == null) return;
        java.util.Date now = new java.util.Date();
        StringBuilder sb = new StringBuilder(t.length * 24 + 200);
        sb.append(String.format(java.util.Locale.US,
                "# %s %d->%d grade %c swing %d delta %d target %d bite %d peak %d shock %d shift_ms %d bite_how %s time %s%n",
                sh.up ? "up" : "down", sh.fromGear, sh.toGear, sh.grade, sh.swing, sh.delta, sh.target, sh.biteRpm, sh.peakRpm,
                sh.shock, sh.shiftMs, how, new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(now)));
        sb.append("t_ms,rpm,err,thr,long_g,lat_g,brake_bar,mark\n");
        for (int j = 0; j < t.length; j++) {
            String m = j == bite ? "bite" : j == lock ? "lock" : t[j] >= pressMs && (j == 0 || t[j - 1] < pressMs) ? "press"
                    : t[j] >= releaseMs && (j == 0 || t[j - 1] < releaseMs) ? "release" : "";
            sb.append(String.format(java.util.Locale.US, "%d,%.0f,%.0f,%.0f,%.3f,%.3f,%.1f,%s%n", t[j] - t[0], rp[j], e[j], tr[j], lg[j], la[j], bk[j], m));
        }
        String name = "shift_" + new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(now) + ".csv";
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, name), true)) {   // true = 이어 쓰기
            out.write(sb.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Exception ignored) {}
    }

    private void warmup(long now, float rpm) {
        // 시동 감지 (rpm이 처음 400을 넘은 때)
        if (engineStartMs == 0 && rpm > 400) {
            engineStartMs = now;
            coldAtStart = !Float.isNaN(s.coolantC) && s.coolantC < Config.WARM_MID_C;   // 식은 상태에서 시동했을 때만 예열 완료 알림
        }
        if (rpm < 100 && engineStartMs != 0 && now - engineStartMs > 5000 && s.speedKmh < 1) {
            // 시동 꺼짐 → 다음 시동 때 다시
            engineStartMs = 0;
            checkDone = false;
            warmAnnounced = false;
        }
        float t = s.coolantC;
        int stage = Float.isNaN(t) ? 3 : t < Config.WARM_COLD_C ? 0 : t < Config.WARM_MID_C ? 1 : t < Config.WARM_DONE_C ? 2 : 3;
        warmStage = stage;
        redlineNow = stage == 0 ? Config.LIMIT_COLD : stage == 1 ? Config.LIMIT_MID : stage == 2 ? Config.LIMIT_NEAR : Config.REDLINE_RPM;
        // 예열 완료 알림은 시동 한 번에 1회만 (80도 근처에서 오르내려도 다시 안 울림)
        if (stage == 3 && !warmAnnounced && coldAtStart && engineStartMs != 0) {
            warmAnnounced = true;
            warmupSec = (now - engineStartMs) / 1000;
            sound.warm();
            checkMsg = "예열 완료 · " + warmupSec / 60 + "분 " + warmupSec % 60 + "초";
            checkMsgMs = now;
        }

        // 시동 점검
        if (!checkDone && engineStartMs != 0 && now - engineStartMs >= Config.CHECK_MS) {
            checkDone = true;
            StringBuilder bad = new StringBuilder();
            if (s.mil) bad.append("엔진 경고등 ");
            if (!Float.isNaN(s.battV) && s.battV < Config.BATT_LOW_V)
                bad.append(String.format(java.util.Locale.US, "배터리 %.1fV ", s.battV));
            if (Float.isNaN(s.coolantC)) bad.append("수온 신호 없음 ");
            if (s.framesPerSec < Config.CHECK_MIN_FPS) bad.append("CAN " + s.framesPerSec + "fps ");
            if (bad.length() > 0) {
                checkMsg = "시동 점검: " + bad.toString().trim();
                sound.alert();
            } else {
                checkMsg = "시동 점검 정상" + (Float.isNaN(s.battV) ? "" : String.format(java.util.Locale.US, " · 배터리 %.1fV", s.battV));
            }
            checkMsgMs = now;
        }
    }

    static char grade(int delta) {
        int a = Math.abs(delta);
        if (a <= Config.GRADE_A) return 'A';
        if (a <= Config.GRADE_B) return 'B';
        if (a <= Config.GRADE_C) return 'C';
        return 'D';
    }

    static int gearFromRatio(float kmhPer1000) {
        int best = 0;
        float bestErr = Config.GEAR_TOLERANCE * 1.5f;
        for (int i = 0; i < Config.KMH_PER_1000.length; i++) {
            float ref = Config.KMH_PER_1000[i];
            float err = Math.abs(kmhPer1000 - ref) / ref;
            if (err < bestErr) { bestErr = err; best = i + 1; }
        }
        return best;
    }

    // ---- 주행 2 G 원: 평활 G, 최근 2초 궤적, 방향별 최고 (앱 켜진 동안) ----
    public static final int G_TRAIL = 40;
    public final float[] gTrailLat = new float[G_TRAIL], gTrailLong = new float[G_TRAIL];
    public volatile int gTrailN = 0;                       // 지금까지 쓴 점 수 (인덱스 = n % G_TRAIL)
    public final float[] gEnv = new float[Config.G_ENV_BINS];   // 방향별 최고 크기 (0 = 아직 없음)
    public volatile float gLat = Float.NaN, gLong = Float.NaN;    // 평활값. 가속 +, 제동 −
    public volatile float gPeakBrake = 0, gPeakAccel = 0, gPeakLat = 0;
    private long gTrailMs = 0;

    private void gTrack(long now) {
        float la = s.latG, lo = s.longG;
        if (Float.isNaN(la) || Float.isNaN(lo)) return;
        if (Float.isNaN(gLat)) { gLat = la; gLong = lo; }
        gLat += Config.G_EMA * (la - gLat);
        gLong += Config.G_EMA * (lo - gLong);
        if (now - gTrailMs >= Config.G_TRAIL_MS) {
            int i = gTrailN % G_TRAIL;
            gTrailLat[i] = gLat;
            gTrailLong[i] = gLong;
            gTrailN++;
            gTrailMs = now;
        }
        if (s.gearSpeed() < Config.G_PEAK_MIN_KMH) return;
        float m = (float) Math.hypot(gLat, gLong);
        if (m > 0.05f) {
            double a = Math.atan2(gLong, gLat);   // 0 = 오른쪽(+횡), 반시계
            int b = (int) Math.floor((a + Math.PI) / (2 * Math.PI) * Config.G_ENV_BINS) % Config.G_ENV_BINS;
            if (m > gEnv[b]) gEnv[b] = m;
        }
        if (-gLong > gPeakBrake) gPeakBrake = -gLong;
        if (gLong > gPeakAccel) gPeakAccel = gLong;
        if (Math.abs(gLat) > gPeakLat) gPeakLat = Math.abs(gLat);
    }

    private void stats(long now) {
        long dt = lastStatMs == 0 ? 0 : Math.min(now - lastStatMs, 200);
        lastStatMs = now;
        float spd = s.displaySpeed();
        if (spd < 3) return;
        movingMs += dt;
        distanceKm += spd * dt / 3_600_000.0;
        if (s.rpm >= 5000) over5000Ms += dt;
        rpmStat.add(s.rpm);
        speedStat.add(spd);
        boostStat.add(s.boostBar);
        if (!Float.isNaN(s.latG)) latStat.add(Math.abs(s.latG));
        if (!Float.isNaN(s.longG)) brakeGStat.add(Math.max(0, -s.longG));
        if (s.brakeValid) brakeBarStat.add(s.brakeBar);
        coolantStat.add(s.coolantC);
        iatStat.add(s.iatC);
    }
}
