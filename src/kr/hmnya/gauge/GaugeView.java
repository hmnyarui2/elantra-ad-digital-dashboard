package kr.hmnya.gauge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import java.util.List;
import java.util.Locale;

/** 게이지 화면 전체를 직접 그림. 설계 좌표 1480×720 (S8+ 2960×1440의 1/2) 기준으로 확대. */
public final class GaugeView extends View {
    public interface Host {
        void toggleSource();
        void toggleDemo();
        boolean demoOn();
        String sourceLabel();
        boolean sourceOk();
        void setDiag(boolean on);
        /** 동글 업데이트 확인 요청. 보냈으면 true */
        boolean dongleUpdate();
        /** 로그 파일 전부 zip으로 묶어 공유 창. 묶을 파일 수 (0 = 없음) */
        int shareLogs();
        /** 알림 중 카메라 '이 방향 아님' 저장. 알림 중 카메라 없으면 false */
        boolean camBlock();
        /** 방금 저장한 '이 방향 아님' 취소 */
        void camUnblock();
        int camBlockCount();
        void camBlockClear();
    }

    private static final float W = 1480, H = 720;
    private static final int BG = 0xFF050607, FG = 0xFFE9EDF0, MUTED = 0xFF8D98A3, DIM = 0xFF5E6974,
            TILE = 0xFF0E1215, LINE = 0xFF2A3138, TRACK = 0xFF1B2126, SEG_OFF = 0xFF15191D,
            WHITE = 0xFFF4F6F8, AMBER = 0xFFFFB020, AMBER_OFF = 0xFF2A2214, RED = 0xFFFF3B30,
            RED_OFF = 0xFF2E1513, CYAN = 0xFF3DD6F5, ORANGE = 0xFFFB923C, GREEN = 0xFF34D399,
            LIME = 0xFFA3E635, PINK = 0xFFF43F5E;

    private final VehicleState s;
    private final DriveLogic logic;
    private final Host host;
    private final CanDiag diag;
    private final Typeface mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
    // CAN 탭 버튼 영역 [x0,x1] × 5 (초기화, 표시, 기록, 데모, 입력 전환)
    private final float[] diagBtn = new float[14];
    private long blockClearArmMs;
    /** 카메라 알림 영역 (탭 → '이 방향 아님'), 없으면 null. chip = 저장 뒤 5초 '취소' 영역 */
    private float[] camHit, chipHit;
    private int diagPage = 0, diagPages = 1;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface num = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final Typeface txt = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL);
    private final Typeface txtB = Typeface.create(Typeface.DEFAULT, Typeface.BOLD);
    // 주행 화면 숫자: 큰 숫자 Saira Bold Italic, 보조 숫자 Saira SemiBold (assets/fonts, SIL OFL)
    private final Typeface bigNum, subNum;
    private final Rect tb = new Rect();
    private final RectF r = new RectF();
    private final Path path = new Path();
    private final GestureDetector gestures;

    private static final int SCR_DRIVE = 0, SCR_DRIVE2 = 1, SCR_SUM = 2, SCR_REC = 3, SCR_CAN = 4;
    private int screen = SCR_DRIVE;
    /** 주행 화면(1·2): 상태바 평소 숨김 */
    private boolean driveScreen() { return screen == SCR_DRIVE || screen == SCR_DRIVE2; }
    private boolean mirror = false;  // HUD 반사용 좌우 반전
    private float scale = 1, ox = 0, oy = 0;

    private static final String[] TABS = {"주행", "주행 2", "오늘 요약", "레브매칭 기록", "CAN"};
    private final float[] tabX = new float[TABS.length + 1];
    private String version = "?";

    public GaugeView(Context c, VehicleState s, DriveLogic logic, CanDiag diag, Host host) {
        super(c);
        this.s = s;
        this.logic = logic;
        this.diag = diag;
        this.host = host;
        setBackgroundColor(BG);
        bigNum = asset(c, "fonts/Saira-BoldItalic.ttf", num);
        subNum = asset(c, "fonts/Saira-SemiBold.ttf", num);
        p.setFontFeatureSettings("tnum");   // 숫자 폭 고정 (자릿수·숫자 바뀌어도 안 흔들림)
        setKeepScreenOn(true);
        try { version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; } catch (Exception ignored) {}
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent e) { tap(e.getX(), e.getY()); return true; }
            @Override public void onLongPress(MotionEvent e) { mirror = !mirror; invalidate(); }
        });
    }

    private static Typeface asset(Context c, String path, Typeface fallback) {
        try { return Typeface.createFromAsset(c.getAssets(), path); } catch (Exception e) { return fallback; }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) { return gestures.onTouchEvent(e); }

    private void tap(float sx, float sy) {
        float x = (sx - ox) / scale, y = (sy - oy) / scale;
        if (mirror) x = W - x;
        if (y < 70) {
            long now = System.currentTimeMillis();
            if (driveScreen() && !headerVisible(now)) {   // 숨겨진 상태바 → 먼저 보여 주기만
                headerUntil = now + HEADER_SHOW_MS;
                invalidate();
                return;
            }
            headerUntil = now + HEADER_SHOW_MS;
            for (int i = 0; i < TABS.length; i++) if (x >= tabX[i] && x < tabX[i + 1]) {
                screen = i;
                host.setDiag(screen == SCR_CAN);
                invalidate();
                return;
            }
            return;
        }
        if (driveScreen()) {
            long now = System.currentTimeMillis();
            float[] ch = chipHit;
            if (ch != null && now - s.camBlockMs < 5000 && in(ch, x, y)) { host.camUnblock(); chipHit = null; invalidate(); return; }
            float[] h = camHit;
            if (h != null && in(h, x, y) && host.camBlock()) { chipHit = h; invalidate(); return; }
        }
        if (screen == SCR_DRIVE && y >= 540 && x >= 1104) { showLatG = !showLatG; return; }   // TPMS ↔ 횡G
        if (screen == SCR_DRIVE2 && x >= G_BTN_X && x < G_BTN_X + G_BTN_W && y >= G_BTN_Y - 16 && y < G_BTN_Y + G_BTN_H + 16) {
            gMode = !gMode;   // 왼쪽 4칸: 엔진 값 ↔ G 값
            return;
        }
        if (screen == SCR_REC && y >= 90 && y < 200 && x >= 36 && x < 236) { recUp = !recUp; return; }   // 다운 ↔ 업
        if (screen == SCR_REC && y >= DEL_Y && y < DEL_Y + DEL_H && x >= SHARE_X && x < SHARE_X + SHARE_W
                && System.currentTimeMillis() - logDelArmMs >= 3000) {   // 로그 공유 (삭제 확인 중엔 그 자리가 삭제 버튼)
            logShareCount = host.shareLogs();
            logShareMs = System.currentTimeMillis();
            return;
        }
        if (screen == SCR_REC && y >= DEL_Y && y < DEL_Y + DEL_H && x < DEL_X + DEL_W) {   // 로그 삭제 (두 번 눌러야)
            long now = System.currentTimeMillis();
            boolean armed = now - logDelArmMs < 3000;
            if (armed && x >= DEL_X - 80) {
                logDelCount = logic.clearShiftLogs();
                logDelDoneMs = now;
                logDelArmMs = 0;
            } else if (!armed && x >= DEL_X) {
                logDelArmMs = now;
                logDelDoneMs = 0;
            }
            return;
        }
        if (screen == SCR_CAN && y >= 84 && y < 136) {
            if (x >= diagBtn[0] && x < diagBtn[1]) diag.clearChanges();
            else if (x >= diagBtn[2] && x < diagBtn[3]) diag.mark();
            else if (x >= diagBtn[4] && x < diagBtn[5]) diag.toggleLog();
            else if (x >= diagBtn[6] && x < diagBtn[7]) host.toggleDemo();
            else if (x >= diagBtn[8] && x < diagBtn[9]) host.toggleSource();
            else if (x >= diagBtn[12] && x < diagBtn[13]) {   // '이 방향 아님' 전부 지우기 (두 번 눌러야)
                long now = System.currentTimeMillis();
                if (now - blockClearArmMs < 3000) { host.camBlockClear(); blockClearArmMs = 0; }
                else blockClearArmMs = now;
            }
            else if (x >= diagBtn[10] && x < diagBtn[11]) {
                dongleReqMs = System.currentTimeMillis();
                s.dongleOta = 0;   // 이전 결과(예: 최신) 지우고 새 응답 기다림
                dongleReqOk = host.dongleUpdate();
            }
        } else if (screen == SCR_CAN && y >= 150) {
            diagPage = (diagPage + 1) % Math.max(1, diagPages);   // 표 누르면 다음 쪽
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        scale = Math.min(getWidth() / W, getHeight() / H);
        ox = (getWidth() - W * scale) / 2;
        oy = (getHeight() - H * scale) / 2;
        c.save();
        c.translate(ox, oy);
        c.scale(scale, scale);
        if (mirror) c.scale(-1, 1, W / 2, 0);

        long now = System.currentTimeMillis();
        boolean stale = now - s.lastFrameMs > Config.STALE_MS;
        lastStale = stale;
        headerMsg(now);   // 알림 바뀜 추적 (상태바 자동 표시용)
        if (driveScreen()) {
            // 주행: 상태바는 평소 숨김 → 그 자리에 RPM 1,000 단위 숫자. 탭·알림·신호 끊김 때만 위에 덮어서 표시
            if (screen == SCR_DRIVE) drive(c, now, stale);
            else drive2(c, now);
            // 단속 카메라 앞에서 제한속도 넘으면(구간단속 중엔 구간 평균이 넘으면) 화면 전체 빨갛게 0.3초 깜빡
            if (s.overLimit(now) && (now / 300) % 2 == 0) {   // 킨콘과 같은 기준 (구간 끝 카메라 300m 안은 순간 속도도)
                p.setColor(0x47FF2828);
                c.drawRect(0, 0, W, H, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(14);
                p.setColor(0xF2FF3B30);
                c.drawRect(7, 7, W - 7, H - 7, p);
                p.setStyle(Paint.Style.FILL);
            }
            if (headerVisible(now)) { rect(c, 0, 0, W, 64, 0, BG); header(c, stale); }
            else {
                p.setColor(host.sourceOk() ? GREEN : RED);
                c.drawCircle(W - SAFE + 20, 24, 6, p);
            }
        } else {
            header(c, stale);
            if (screen == SCR_SUM) summary(c);
            else if (screen == SCR_REC) records(c);
            else diagScreen(c, now);
        }

        if (logic.redlineActive && (now / 70) % 2 == 0) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(18);
            p.setColor(RED);
            c.drawRect(9, 9, W - 9, H - 9, p);
            p.setStyle(Paint.Style.FILL);
        }
        c.restore();
        postInvalidateOnAnimation();
    }

    // ---------------- 단속카메라 ----------------

    /** 지금 보여줄 제한속도 (0 = 알림 없음). GPS가 20초 넘게 안 들어오면 끔 */
    private int camLim(long now) {
        int l = s.camLim;
        return l > 0 && now - s.camFixMs < 20_000 ? l : 0;
    }

    /** 제한속도 표지판: 흰 원 + 빨간 테두리 + 검은 숫자 (세 자리는 글자 조금 작게) */
    private void camSign(Canvas c, float cx, float cy, float rr, int lim) {
        p.setColor(WHITE);
        c.drawCircle(cx, cy, rr, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rr * 0.2f);
        p.setColor(RED);
        c.drawCircle(cx, cy, rr - rr * 0.1f, p);
        p.setStyle(Paint.Style.FILL);
        String t = String.valueOf(lim);
        textVC(c, t, cx, cy, t.length() >= 3 ? rr * 0.82f : rr * 0.95f, 0xFF111111, bigNum, Paint.Align.CENTER);
    }

    /** 구간단속 중 */
    private int secLim(long now) {
        int l = s.secLim;
        return l > 0 && now - s.secFixMs < 20_000 ? l : 0;
    }

    /** 구간단속 칸: 표지판, 오른쪽 위 남은 거리(km), 아래 구간 평균, 밑에 진행 막대. 평균이 제한 넘으면 빨강.
     *  남은 거리 모르면(데이터에 구간 길이 없음) 거리·막대 없이 평균만 */
    private void secBlock(Canvas c, long now, float sx, float sy, float rr, int lim, float gap,
                          float remDy, float remSize, float avgDy, float avgSize, float bx, float bw, float by) {
        float avg = s.secAvg;
        int col = avg > lim ? RED : AMBER;
        camSign(c, sx, sy, rr, lim);
        float rem = s.secRemain;
        if (rem >= 0) {
            rem = Math.max(0, rem - s.displaySpeed() / 3.6f * (now - s.secFixMs) / 1000f);
            text(c, String.format(java.util.Locale.US, "%.1fkm", rem / 1000f), sx + rr + gap, sy + remDy, remSize, col, txtB, Paint.Align.LEFT);
            float tot = s.secTotal;
            rect(c, bx, by, bw, 8, 4, TRACK);
            if (tot > 0) rect(c, bx, by, bw * Math.max(0, Math.min(1, 1 - rem / tot)), 8, 4, col);
        }
        text(c, fmtInt(avg), sx + rr + gap, sy + avgDy, avgSize, col, subNum, Paint.Align.LEFT);
    }

    /** 남은 거리 "650 m": 마지막 GPS 뒤 지난 시간만큼 지금 속도로 줄임, 10m 단위 */
    private void camDist(Canvas c, long now, float x, float y, float size, float unitSize, float gap) {
        if (s.camDist < 0) return;
        float d = s.camDist - s.displaySpeed() / 3.6f * (now - s.camFixMs) / 1000f;
        String t = fmtInt(Math.max(0, Math.round(d / 10f) * 10));
        text(c, t, x, y, size, WHITE, subNum, Paint.Align.LEFT);
        text(c, "m", x + gap + width(t, size, subNum), y, unitSize, MUTED, txt, Paint.Align.LEFT);
    }

    // ---------------- 공통 ----------------

    /** 202612092139 → 1209-2139 (앱 버전과 같은 모양) */
    /** 앱 versionName "1.2.1" / "1.2.1-dev" / 옛 "1.1-1213-0330"(→1.1.0) → 1002001. 못 읽으면 0 */
    private int appVer() {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?").matcher(version);
        if (!m.find()) return 0;
        int pat = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
        return Integer.parseInt(m.group(1)) * 1_000_000 + Integer.parseInt(m.group(2)) * 1000 + pat;
    }

    private static String verName(int v) { return (v / 1_000_000) + "." + (v / 1000 % 1000) + "." + (v % 1000); }

    private static String fwName(long code) {
        String t = Long.toString(code);
        return t.length() == 12 ? t.substring(4, 8) + "-" + t.substring(8) : t;
    }

    private void text(Canvas c, String t, float x, float y, float size, int color, Typeface tf, Paint.Align a) {
        p.setTypeface(tf);
        p.setTextSize(size);
        p.setColor(color);
        p.setTextAlign(a);
        c.drawText(t, x, y, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private float width(String t, float size, Typeface tf) {
        p.setTypeface(tf);
        p.setTextSize(size);
        return p.measureText(t);
    }

    private void rect(Canvas c, float x, float y, float w, float h, float rad, int color) {
        p.setColor(color);
        r.set(x, y, x + w, y + h);
        c.drawRoundRect(r, rad, rad, p);
    }

    // 곡면 화면 가장자리 피하는 여백 (글자만 적용)
    private static final float SAFE = 96;

    private void header(Canvas c, boolean stale) {
        float x = SAFE;
        float total = 10;
        for (String t : TABS) total += width(t, 17, txtB) + 36 + 6;
        rect(c, x, 14, total, 50, 12, TILE);
        float cx = x + 5;
        for (int i = 0; i < TABS.length; i++) {
            float w = width(TABS[i], 17, txtB) + 36;
            tabX[i] = cx;
            if (i == screen) rect(c, cx, 19, w, 40, 9, FG);
            text(c, TABS[i], cx + w / 2, 45, 17, i == screen ? BG : MUTED, i == screen ? txtB : txt, Paint.Align.CENTER);
            cx += w + 6;
        }
        tabX[TABS.length] = cx;

        // 오른쪽: 버전(또는 업데이트 상태) + 연결 상태. 연결되면 초록 (CAN 신호가 아직 없어도 연결 자체는 초록)
        boolean linked = host.sourceOk();
        String st = host.sourceLabel() + (stale ? " · 신호 없음" : " · " + s.framesPerSec + " fps");
        float sw = width(st, 17, txt);
        float right = W - SAFE;
        text(c, st, right, 46, 17, linked ? GREEN : MUTED, txt, Paint.Align.RIGHT);
        p.setColor(linked ? GREEN : (stale ? RED : AMBER));
        c.drawCircle(right - sw - 16, 40, 7, p);
        String ver = headerMsg(System.currentTimeMillis());
        text(c, ver, right - sw - 40, 46, hdrBold ? 18 : 16, hdrCol, hdrBold ? txtB : txt, Paint.Align.RIGHT);
    }

    // ---- 상태바 문구 / 자동 표시 ----
    private static final long HEADER_SHOW_MS = 4000, ALERT_SHOW_MS = 8000;
    private long headerUntil = 0, alertMs = 0;
    private String lastAlert = null;
    private boolean lastStale = false, hdrBold = false;
    private int hdrCol = MUTED;

    /** 상태바 오른쪽 문구. 알림(업데이트·점검·동글·호환)이면 hdrBold/hdrCol 설정 + 바뀐 시각 기록 */
    private String headerMsg(long now) {
        String up = Updater.status;
        if (up.isEmpty()) up = MapUpdater.status;   // 도로망 지도 받는 중
        String chk = logic.checkMsg;
        boolean showChk = chk != null && now - logic.checkMsgMs < 8000;
        String ver; int vc; boolean alert = true;
        String dongleMsg = dongleOtaText(now);
        if (dongleMsg != null) { ver = dongleMsg; vc = s.dongleOta == 4 || s.dongleOta == 9 ? GREEN : AMBER; showChk = true; }
        else if (showChk) { ver = chk; vc = chk.contains("정상") || chk.startsWith("예열 완료") ? GREEN : AMBER; }
        else if (!up.isEmpty()) { ver = up; vc = AMBER; }
        else if (s.dongleFw > 0 && s.dongleMinApp > 0 && appVer() > 0 && appVer() < s.dongleMinApp) {
            ver = "앱 업데이트 필요 (동글은 " + verName(s.dongleMinApp) + "+)"; vc = AMBER;
        } else if (s.dongleFw > 0 && Config.MIN_DONGLE_FOR_APP > 0 && s.dongleMinApp < Config.MIN_DONGLE_FOR_APP) {
            ver = "동글 업데이트 필요 (CAN 탭)"; vc = AMBER;
        } else {
            ver = "앱 " + version + " · 동글 " + (s.dongleFw > 0 ? fwName(s.dongleFw)
                    + (s.dongleMinApp > 0 ? " (" + verName(s.dongleMinApp) + "+)" : "") : "--");
            vc = MUTED;
            alert = false;
        }
        hdrCol = vc;
        hdrBold = showChk;
        if (!alert) lastAlert = null;
        else if (!ver.equals(lastAlert)) { lastAlert = ver; alertMs = now; }   // 새 알림 → 잠깐 자동 표시
        return ver;
    }

    /** 주행 화면 상태바 표시 여부: 탭 후 4초, 새 알림 8초, 신호 끊김·연결 안 됨은 계속 */
    private boolean headerVisible(long now) {
        return now < headerUntil || lastStale || !host.sourceOk()
                || (lastAlert != null && now - alertMs < ALERT_SHOW_MS);
    }

    /** 글자 실제 높이 기준으로 cy에 세로 가운데 */
    private void textVC(Canvas c, String t, float x, float cy, float size, int color, Typeface tf, Paint.Align a) {
        p.setTypeface(tf);
        p.setTextSize(size);
        p.getTextBounds(t, 0, t.length(), tb);
        text(c, t, x, cy - (tb.top + tb.bottom) / 2f, size, color, tf, a);
    }

    private static String fmtInt(float v) {
        return Float.isNaN(v) ? "--" : String.format(Locale.US, "%,d", Math.round(v));
    }

    private static String fmt(float v, int dp) {
        if (Float.isNaN(v)) return "--";
        return dp == 0 ? fmtInt(v) : String.format(Locale.US, "%." + dp + "f", v);
    }

    // 레브매칭 등급 색 (게이지의 다른 색과 겹치지 않게)
    private static final int GRADE_A = 0xFFA78BFA, GRADE_B = 0xFFF472B6, GRADE_C = 0xFFFDE047, GRADE_D = 0xFFEF4444;

    private static int gradeColor(char g) {
        switch (g) {
            case 'A': return GRADE_A;
            case 'B': return GRADE_B;
            case 'C': return GRADE_C;
            default: return GRADE_D;
        }
    }

    private static int gradeTextColor(char g) {
        switch (g) {
            case 'A': return 0xFF1E1243;
            case 'B': return 0xFF4A0E2B;
            case 'C': return 0xFF3A3005;
            default: return 0xFFFFFFFF;
        }
    }

    // ---------------- 주행 화면 ----------------
    private static final int SKY = 0xFF9ED8F5, BLUE = 0xFF5B8DEF, WARN_BG = 0xFFFBBF24,
            WARN_LABEL = 0xFF3A2A05, WARN_VAL = 0xFF1A1203, CHIP = 0xFF1E293B;
    private boolean showLatG = false;
    private boolean recUp = false;
    // 동글 업데이트 버튼: 누른 시각과 전송 성공 여부 (상단에 상태 표시)
    private long dongleReqMs = 0;
    private boolean dongleReqOk = false;

    /** 동글 OTA 상태 문구. 표시할 게 없으면 null */
    private String dongleOtaText(long now) {
        if (now - dongleReqMs > 90_000) {
            // 버튼 안 눌렀어도 받는 중·재부팅은 보여 줌 (자동 업데이트)
            if (s.dongleOta == 5) return "동글 업데이트 받는 중 " + s.dongleOtaProg + "%";
            if (s.dongleOta == 9) return "동글 업데이트 완료 · 재부팅";
            return null;
        }
        if (!dongleReqOk) return "동글 업데이트: BLE로 연결된 동글이 없어요";
        switch (s.dongleOta) {
            case 1: return "동글: Wi-Fi(핫스팟) 연결 중…";
            case 2: return "동글: Wi-Fi 못 찾음 · 핫스팟 켜져 있나요?";
            case 3: return "동글: 새 버전 확인 중…";
            case 4: return "동글: 이미 최신 버전";
            case 5: return "동글 업데이트 받는 중 " + s.dongleOtaProg + "%";
            case 6: return "동글: 업데이트 실패 · 다시 눌러 주세요";
            case 7: return "동글: 주행 중이라 미룸 (정차 후 다시)";
            case 8: return "동글: 저장된 Wi-Fi 없음 (시리얼로 설정)";
            case 9: return "동글 업데이트 완료 · 재부팅";
            default: return now - dongleReqMs < 25_000 ? "동글: 요청 보냄 (최대 20초)" : null;
        }
    }      // 레브매칭 기록 탭: false 다운, true 업   // 오른쪽 아래 타일: TPMS ↔ 횡G (탭으로 전환)

    private void drive(Canvas c, long now, boolean stale) {
        float rpm = s.rpm;
        turnBg(c, now);

        // ---- 단별 위치: 지금 속도로 각 단에 넣으면 몇 rpm인지 ----
        //  역할 색 — 현재 단: 최대출력이면 레몬, 연비면 초록, 아니면 하늘
        //  나머지 단 우선순위: 최대출력(레몬) > 바로 아랫단(연두) > 연비(초록) > 기타(회색)
        //  한계(레드라인-300) 넘는 단은 숨김, 1000~1200rpm은 흐려지다 사라짐
        float spd = s.gearSpeed();
        int lim = logic.redlineNow - Config.GEAR_LIMIT_MARGIN;
        int cur = logic.displayGear > 0 ? logic.displayGear : logic.lastGear;
        int nG = Config.KMH_PER_1000.length;
        float[] gr = new float[nG];
        for (int k = 0; k < nG; k++) gr[k] = spd > 2 ? spd / Config.KMH_PER_1000[k] * 1000f : 0;
        int pow = 0, eco = 0;
        for (int k = 1; k <= nG; k++) if (gr[k - 1] >= Config.GEAR_MARK_MIN_RPM && gr[k - 1] <= lim) { pow = k; break; }
        for (int k = nG; k >= 1; k--) if (gr[k - 1] >= Config.ECO_MIN_RPM && gr[k - 1] <= lim) { eco = k; break; }
        int n = Config.RPM_MAX / 100;
        int[] segGear = new int[n];   // 그 칸에 표시할 단 (0 = 없음)
        for (int k = nG; k >= 1; k--) {
            float r = gr[k - 1];
            if (r < Config.GEAR_MARK_MIN_RPM || r > lim) continue;
            int si = Math.min(n - 1, (int) (r / 100));
            if (segGear[si] == 0) segGear[si] = k;
        }
        // 지금 단 색: RPM 바 켜진 부분 + 큰 기어 상자 (R/N/– 은 하늘)
        int g = logic.displayGear;
        int litCol = g > 0 ? gearRoleColor(g, g, pow, eco) : CUR_COL;
        int litText = g > 0 ? gearRoleText(g, g, pow, eco) : BG;

        // ---- RPM 바: 0~RPM_MAX를 100rpm 칸으로, 1000 단위마다 간격 넓게 ----
        int groups = (n - 1) / 10;
        float bx = 36, bw = W - 72, gs = 4, gl = 16;
        float sw = (bw - (n - 1 - groups) * gs - groups * gl) / n;
        float x = bx;
        float[] segX = new float[n];
        // 빨간 칸 시작 = 시프트 rpm, 예열 전엔 그때 경고 rpm까지 당김
        int redStart = Math.min(Config.SHIFT_RPM, logic.redlineNow);
        for (int i = 0; i < n; i++) {
            int v = i * 100;
            if (i > 0) x += (i % 10 == 0) ? gl : gs;
            segX[i] = x;
            // 히스테리시스: 켜질 땐 +25, 꺼질 땐 −25rpm 넘어야 바뀜 → 경계에서 rpm이 조금 흔들려도 끝 칸이 안 깜빡임
            boolean on = segLit[i] ? rpm > v - Config.RPM_SEG_HYST : rpm > v + Config.RPM_SEG_HYST;
            segLit[i] = on;
            int col;
            if (v >= redStart) col = on ? RED : RED_OFF;
            else if (v >= redStart - 1000) col = on ? AMBER : SEG_OFF;
            else col = on ? litCol : SEG_OFF;
            if (logic.redlineActive && on) col = RED;
            rect(c, x, 72, sw, 58, 3, col);
            int gk = segGear[i];
            if (gk != 0) {
                // 단 위치 칸: 너비는 같게, 위아래로 조금 길게 + 역할 색
                int rc = gearRoleColor(gk, cur, pow, eco);
                rect(c, x, 64, sw, 74, 3, withAlpha(rc, gearFade(gr[gk - 1], lim)));
            }
            x += sw;
        }
        // RPM 바 위 1,000 단위 숫자 (상태바 자리, 상태바가 뜨면 그 아래로 가려짐)
        for (int k = 0; k * 10 < n; k++) {
            float kx = k == 0 ? segX[0] + sw / 2 : segX[k * 10] - gl / 2;
            int v = k * 1000;
            int kc = v >= redStart ? RED : v >= redStart - 1000 ? AMBER : FG;
            text(c, String.valueOf(k), kx, 60, 46, kc, bigNum, Paint.Align.CENTER);
        }
        // 단 번호 상자 + 그 단의 rpm. 너무 붙으면 상자만 좌우로 밀어내고 연결선으로 이음
        int mc = 0;
        int[] mg = new int[nG];
        float[] mcx = new float[nG], mbx = new float[nG];
        for (int i = 0; i < n; i++) if (segGear[i] != 0) { mg[mc] = segGear[i]; mcx[mc] = segX[i] + sw / 2; mbx[mc] = mcx[mc]; mc++; }
        // 상자 간격 = 80px 또는 양쪽 rpm 숫자 폭 + 12px 중 큰 값 (숫자끼리 붙지 않게)
        float[] lw = new float[nG];
        for (int j = 0; j < mc; j++) lw[j] = width(fmtInt(Math.round(gr[mg[j] - 1] / 10f) * 10), 28, subNum);
        for (int it = 0; it < 40; it++) {
            boolean moved = false;
            for (int j = 1; j < mc; j++) {
                float need = Math.max(GEAR_BOX_GAP, (lw[j] + lw[j - 1]) / 2 + 12);
                float d = mbx[j] - mbx[j - 1];
                if (d < need - 0.5f) { float pz = (need - d) / 2; mbx[j] += pz; mbx[j - 1] -= pz; moved = true; }
            }
            for (int j = 0; j < mc; j++) mbx[j] = Math.max(40, Math.min(W - 40, mbx[j]));
            if (!moved) break;
        }
        int camLim = camLim(now), secLim = camLim > 0 ? 0 : secLim(now), anyLim = camLim > 0 ? camLim : secLim;
        for (int j = 0; j < mc; j++) {
            int gk = mg[j];
            if (anyLim > 0 && gr[gk - 1] >= 3500 && gr[gk - 1] <= 5000) continue;   // 단속 알림 자리 (속도 칸 위)
            int rc = gearRoleColor(gk, cur, pow, eco);
            int a = gearFade(gr[gk - 1], lim);
            float cx = mbx[j];
            if (Math.abs(cx - mcx[j]) > 2) {
                p.setColor(withAlpha(rc, a));
                p.setStrokeWidth(3);
                c.drawLine(mcx[j], 140, cx, 156, p);
            }
            rect(c, cx - 29, 156, 58, 54, 10, withAlpha(rc, a));
            textVC(c, String.valueOf(gk), cx, 183, 38, withAlpha(gearRoleText(gk, cur, pow, eco), a), bigNum, Paint.Align.CENTER);
            int rr = Math.round(gr[gk - 1] / 10f) * 10;
            int lc = rc == OTHER_COL ? 0xFFC9D1D9 : rc;
            text(c, fmtInt(rr), cx, 236, 28, withAlpha(lc, a), subNum, Paint.Align.CENTER);   // 페달 값과 안 겹치게 244→236
        }
        // 깜빡이 화살표: rpm 바 아래 양끝. 그 자리에 단수 칸이 오면 단수 칸 우선 (화살표 생략, 배경 초록은 그대로)
        int td = s.turnDir(now);
        if (td != 0 && s.turnOn(now)) {
            for (int side = -1; side <= 1; side += 2) {
                if (td != 2 && td != side) continue;
                float ax = side < 0 ? 95 : 1385;
                boolean hit = false;
                for (int j = 0; j < mc; j++) {
                    int gk = mg[j];
                    if (anyLim > 0 && gr[gk - 1] >= 3500 && gr[gk - 1] <= 5000) continue;
                    if (Math.abs(mbx[j] - ax) < 29 + 36 + 8) hit = true;
                }
                if (!hit) turnArrow(c, ax, 200, side, 72);
            }
        }

        // ---- 기어: 둥근 상자 (현재 단 역할 색) + 어두운 숫자 ----
        rect(c, 40, 258, 240, 232, 28, litCol);
        String gs1 = g == -2 ? "R" : g < 0 ? "–" : g == 0 ? "N" : String.valueOf(g);
        // 상자(258~490) 세로 가운데, 기울임 때문에 오른쪽으로 쏠려 보여서 6px 왼쪽
        textVC(c, gs1, 160 - 6, 374, 210, stale ? DIM : litText, bigNum, Paint.Align.CENTER);

        // ---- RPM·속도: 고정 칸 가운데, 칸 안에서 오른쪽 맞춤 (자릿수 바뀌어도 끝자리 고정) ----
        int numCol = stale ? DIM : WHITE;
        text(c, fmtInt(rpm), 705, 418, 120, logic.redlineActive ? RED : numCol, bigNum, Paint.Align.RIGHT);
        text(c, "rpm", 525, 456, 24, MUTED, txt, Paint.Align.CENTER);
        float dsp = s.displaySpeed();
        int camCol = dsp > anyLim ? RED : AMBER;
        text(c, fmtInt(dsp), 1075, 418, 120, anyLim > 0 && !stale ? camCol : numCol, bigNum, Paint.Align.RIGHT);
        text(c, "km/h", 955, 456, 24, MUTED, txt, Paint.Align.CENTER);
        camHit = null;
        if (camLim > 0) {   // 속도 칸 위: 표지판 + 종류 + 남은 거리 (누르면 '이 방향 아님')
            float sx = 872, sy = 214, rr = 60;
            camSign(c, sx, sy, rr, camLim);
            text(c, s.camKind, sx + rr + 22, sy - 14, 24, camCol, txtB, Paint.Align.LEFT);
            camDist(c, now, sx + rr + 22, sy + 46, 58, 24, 6);
            camHit = new float[]{sx - rr - 10, sy - rr - 10, 1200, sy + rr + 10};
        } else if (now - s.camBlockMs < 5000) {
            blockChip(c, 812, 164, 388, 100);
        } else if (secLim > 0) {   // 구간단속 중: 표지판 + 남은 거리 + 구간 평균 + 진행 막대
            secBlock(c, now, 872, 214, 60, secLim, 22, -12, 36, 46, 58, 812, 1150 - 812, 290);
        }
        rect(c, 790 - 1.5f, 300, 3, 170, 1.5f, numCol);   // RPM | 속도 구분선

        // ---- 레브매칭 결과 칩 (2.5초). 목표는 RPM 바의 단 위치 칸이 대신함 ----
        DriveLogic.Shot shot = logic.lastShot;
        if (shot != null && now - shot.timeMs < 2500) {
            rect(c, 355, 468, 340, 64, 12, gradeColor(shot.grade));
            String d = (shot.swing > 0 ? "+" : shot.swing < 0 ? "−" : "±") + Math.abs(shot.swing);
            text(c, (shot.up ? "↑ " : "↓ ") + shot.grade + "  " + d, 525, 515, 42, gradeTextColor(shot.grade), num, Paint.Align.CENTER);
        }

        // ---- 페달 세로 막대: 숫자는 막대 위 고정 위치에 흰색 ----
        // 실제 페달 순서대로: 왼쪽 브레이크, 오른쪽 스로틀
        float brakeFrac = s.brakeValid ? s.brakeBar / Config.BRAKE_FULL_BAR : (s.brakeOn ? 0.3f : 0);
        pedal(c, 1160, brakeFrac, ORANGE, s.brakeValid ? fmtInt(s.brakeBar) : (s.brakeOn ? "ON" : "0"), "브레이크 bar");
        pedal(c, 1310, s.throttlePct / 100f, BLUE, fmtInt(s.throttlePct), "스로틀 %");

        // ---- 아래 큰 타일 4개 ----
        coolantTile(c, 36, 338);
        bigTile(c, 392, 338, "흡기온", fmt(s.iatC, 0) + "°", s.iatC >= Config.IAT_WARN_C);
        bigTile(c, 748, 338, "부스트 bar", fmt(s.boostBar, 2), false);
        if (showLatG) bigTile(c, 1104, 340, "횡G", fmt(Float.isNaN(s.latG) ? Float.NaN : Math.abs(s.latG), 2), false);
        else tpmsTile(c, 1104, 340, now);
    }

    // ---------------- 주행 2: G 원 + 세로 RPM 쐐기 ----------------
    private static final float G_BTN_X = 372, G_BTN_Y = 640, G_BTN_W = 150, G_BTN_H = 48;
    private boolean gMode = false;   // 왼쪽 4칸: false 엔진 값(수온·흡기온·부스트·타이어), true G 값

    private void drive2(Canvas c, long now) {
        float rpm = s.rpm;
        turnBg(c, now);
        float spd = s.gearSpeed();
        int lim = logic.redlineNow - Config.GEAR_LIMIT_MARGIN;
        int cur = logic.displayGear > 0 ? logic.displayGear : logic.lastGear;
        int nG = Config.KMH_PER_1000.length;
        float[] gr = new float[nG];
        for (int k = 0; k < nG; k++) gr[k] = spd > 2 ? spd / Config.KMH_PER_1000[k] * 1000f : 0;
        int pow = 0, eco = 0;
        for (int k = 1; k <= nG; k++) if (gr[k - 1] >= Config.GEAR_MARK_MIN_RPM && gr[k - 1] <= lim) { pow = k; break; }
        for (int k = nG; k >= 1; k--) if (gr[k - 1] >= Config.ECO_MIN_RPM && gr[k - 1] <= lim) { eco = k; break; }
        int g = logic.displayGear;
        int litCol = g > 0 ? gearRoleColor(g, g, pow, eco) : CUR_COL;
        int litText = g > 0 ? gearRoleText(g, g, pow, eco) : BG;

        // ---- 왼쪽 세로 4칸 ----
        float tx = 36, tw = 300, ty = 36, th = (648 - 3 * 12) / 4f;
        for (int i = 0; i < 4; i++) {
            float y = ty + i * (th + 12);
            String lab, val;
            int col = FG;
            boolean warn = false;
            if (gMode) {
                float lo = logic.gLong, la = logic.gLat;
                switch (i) {
                    case 0: lab = "종G · " + (!Float.isNaN(lo) && lo < 0 ? "제동" : "가속"); val = fmt(Float.isNaN(lo) ? Float.NaN : Math.abs(lo), 2);
                        if (!Float.isNaN(lo) && lo < 0) col = ORANGE; break;
                    case 1: lab = "횡G"; val = fmt(Float.isNaN(la) ? Float.NaN : Math.abs(la), 2); break;
                    case 2: lab = "최고 제동G"; val = fmt(logic.gPeakBrake, 2); col = ORANGE; break;
                    default: lab = "최고 횡G"; val = fmt(logic.gPeakLat, 2); break;
                }
            } else {
                switch (i) {
                    case 0: lab = "수온"; val = fmt(s.coolantC, 0) + "°"; warn = !Float.isNaN(s.coolantC) && s.coolantC >= Config.COOLANT_WARN_C; break;
                    case 1: lab = "흡기온"; val = fmt(s.iatC, 0) + "°"; warn = s.iatC >= Config.IAT_WARN_C; break;
                    case 2: lab = "부스트 bar"; val = fmt(s.boostBar, 2); break;
                    default: lab = null; val = null; break;
                }
            }
            if (lab == null) { tpms2(c, tx, y, tw, th, now); continue; }
            rect(c, tx, y, tw, th, 14, warn ? WARN_BG : TILE);
            text(c, warn ? lab + " · 높음" : lab, tx + 24, y + 38, 22, warn ? WARN_LABEL : MUTED, txt, Paint.Align.LEFT);
            text(c, val, tx + 24, y + th - 22, 64, warn ? WARN_VAL : col, subNum, Paint.Align.LEFT);
        }

        // ---- 가운데 G 원 ----
        gCircle(c, 632, 366, 262);
        rect(c, G_BTN_X, G_BTN_Y, G_BTN_W, G_BTN_H, 24, gMode ? FG : TILE);
        text(c, gMode ? "엔진 값" : "G 값", G_BTN_X + G_BTN_W / 2, G_BTN_Y + 32, 20, gMode ? BG : MUTED, txtB, Paint.Align.CENTER);

        // ---- 오른쪽: RPM, 속도, 기어, 레브매칭 칩 ----
        camHit = null;
        float ix = 950, iw = 270;
        text(c, fmtInt(rpm), ix + iw, 110, 100, logic.redlineActive ? RED : WHITE, bigNum, Paint.Align.RIGHT);
        text(c, "rpm", ix + iw, 144, 22, MUTED, txt, Paint.Align.RIGHT);
        int camLim = camLim(now), secLim = camLim > 0 ? 0 : secLim(now), anyLim = camLim > 0 ? camLim : secLim;
        float dsp = s.displaySpeed();
        int camCol = dsp > anyLim ? RED : AMBER;
        text(c, fmtInt(dsp), ix + iw, 254, 100, anyLim > 0 ? camCol : WHITE, bigNum, Paint.Align.RIGHT);
        if (anyLim > 0) {
            float sw = width(fmtInt(dsp), 100, bigNum), r2 = 40;
            camSign(c, ix + iw - sw - 14 - r2, 214, r2, anyLim);   // 속도 왼쪽 작은 표지판
        }
        if (secLim > 0) {
            float sx = ix + 52;
            secBlock(c, now, sx, 630, 52, secLim, 18, -8, 32, 40, 48, sx - 52, 1236 - (sx - 52), 692);
        } else if (camLim > 0) {
            float sx = ix + 52, sy = 634, rr = 52;                  // 아래: 표지판 + 종류 + 남은 거리 (누르면 '이 방향 아님')
            camSign(c, sx, sy, rr, camLim);
            text(c, s.camKind, sx + rr + 18, sy - 12, 22, camCol, txtB, Paint.Align.LEFT);
            camDist(c, now, sx + rr + 18, sy + 40, 48, 22, 6);
            camHit = new float[]{ix - 10, sy - rr - 10, 1240, sy + rr + 10};
        } else if (now - s.camBlockMs < 5000) {
            blockChip(c, ix - 6, 590, 1236 - ix + 6, 88);
        }
        text(c, "km/h", ix + iw, 288, 22, MUTED, txt, Paint.Align.RIGHT);
        rect(c, ix + iw - 170, 310, 170, 170, 22, litCol);
        String gs = g == -2 ? "R" : g < 0 ? "–" : g == 0 ? "N" : String.valueOf(g);
        textVC(c, gs, ix + iw - 85 - 4, 395, 140, litText, bigNum, Paint.Align.CENTER);
        DriveLogic.Shot shot = logic.lastShot;
        if (shot != null && now - shot.timeMs < 2500) {
            rect(c, ix, 500, iw, 64, 12, gradeColor(shot.grade));
            String d = (shot.swing > 0 ? "+" : shot.swing < 0 ? "−" : "±") + Math.abs(shot.swing);
            text(c, (shot.up ? "↑ " : "↓ ") + shot.grade + "  " + d, ix + iw / 2, 547, 42, gradeTextColor(shot.grade), num, Paint.Align.CENTER);
        }

        // ---- 맨 오른쪽: 세로 RPM 쐐기 (아래 0 → 위 RPM_MAX, 위로 갈수록 넓어짐) ----
        float y0 = 684, top = 36, R = 1444;
        int redStart = Math.min(Config.SHIFT_RPM, logic.redlineNow), amb = redStart - 1000;
        float bx = 1380;
        p.setColor(SEG_OFF);
        wedge(c, R, 0, Config.RPM_MAX, y0, top);
        if (rpm > 0) {
            p.setColor(litCol);
            wedge(c, R, 0, Math.min(rpm, amb), y0, top);
            if (rpm > amb) { p.setColor(AMBER); wedge(c, R, amb, Math.min(rpm, redStart), y0, top); }
            if (rpm > redStart) { p.setColor(RED); wedge(c, R, redStart, Math.min(rpm, Config.RPM_MAX), y0, top); }
        }
        for (int v = 1000; v < Config.RPM_MAX; v += 1000) {   // 1000마다 가로선: 채운 곳 검정, 빈 곳 회색
            float w = wedgeW(v);
            rect(c, R - w, wy(v, y0, top) - 1.5f, w, 3, 0, v < rpm ? BG : 0xFF3A424A);
        }
        float rw = wedgeW(Math.min(rpm, Config.RPM_MAX));
        rect(c, R - rw - 4, wy(Math.min(rpm, Config.RPM_MAX), y0, top) - 2, rw + 4, 4, 0, WHITE);   // 바늘
        for (int v = 0; v <= Config.RPM_MAX; v += 250) {   // 눈금: 1000 길게, 500 중간, 250 짧게
            boolean major = v % 1000 == 0, mid = v % 500 == 0;
            float len = major ? 18 : mid ? 12 : 7, yy = wy(v, y0, top);
            int col = v >= redStart ? RED : v >= amb ? AMBER : major ? FG : DIM;
            rect(c, bx - 4 - len, yy - (major ? 1.5f : 1), len, major ? 3 : 2, 0, col);
        }
        for (int k = 0; k * 1000 <= Config.RPM_MAX; k++) {
            int v = k * 1000;
            textVC(c, String.valueOf(k), bx - 28, wy(v, y0, top), 32, v >= redStart ? RED : v >= amb ? AMBER : FG, bigNum, Paint.Align.RIGHT);
        }
        // 단 위치: 막대 가로 색선 + 왼쪽 상자 (겹치면 위아래로 밀기)
        int mc = 0;
        int[] mg = new int[nG];
        float[] my = new float[nG], mb = new float[nG];
        for (int k = 1; k <= nG; k++) {   // 1단(높은 rpm) → 6단 순 = 위 → 아래
            float rr = gr[k - 1];
            if (rr < Config.GEAR_MARK_MIN_RPM || rr > lim) continue;
            mg[mc] = k;
            my[mc] = wy(rr, y0, top);
            mb[mc] = my[mc];
            mc++;
        }
        for (int it = 0; it < 40; it++) {
            boolean mv = false;
            for (int j = 1; j < mc; j++) {
                float d = mb[j] - mb[j - 1];
                if (d < 42) { float pz = (42 - d) / 2; mb[j] += pz; mb[j - 1] -= pz; mv = true; }
            }
            if (!mv) break;
        }
        for (int j = 0; j < mc; j++) {
            int gk = mg[j];
            int rc = gearRoleColor(gk, cur, pow, eco);
            int a = gearFade(gr[gk - 1], lim);
            rect(c, bx - 4, my[j] - 3, R - bx + 4, 6, 0, withAlpha(rc, a));
            float mx = 1252, cy = mb[j];
            p.setColor(withAlpha(rc, a));
            p.setStrokeWidth(3);
            c.drawLine(mx + 46, cy, bx - 4, my[j], p);
            rect(c, mx, cy - 19, 46, 38, 8, withAlpha(rc, a));
            textVC(c, String.valueOf(gk), mx + 23, cy, 28, withAlpha(gearRoleText(gk, cur, pow, eco), a), bigNum, Paint.Align.CENTER);
        }
        // 깜빡이 화살표: G 원 위 '제동' 글자 양옆
        int td = s.turnDir(now);
        if (td != 0 && s.turnOn(now)) {
            if (td == -1 || td == 2) turnArrow(c, 470, 62, -1, 64);
            if (td == 1 || td == 2) turnArrow(c, 795, 62, 1, 64);
        }
    }

    // ---------------- 방향지시등 ----------------

    private final android.graphics.Matrix gm = new android.graphics.Matrix();
    private android.graphics.LinearGradient turnGrad;

    /** 켠 쪽 화면 절반: 가장자리 → 가운데로 옅어지는 초록 배경 (다른 것보다 먼저 그림) */
    private void turnBg(Canvas c, long now) {
        int td = s.turnDir(now);
        if (td == 0 || !s.turnOn(now)) return;
        if (turnGrad == null)
            turnGrad = new android.graphics.LinearGradient(0, 0, W / 2f, 0,
                    new int[]{0x6B34D399, 0x2934D399, 0x0034D399}, new float[]{0f, 0.35f, 1f},
                    android.graphics.Shader.TileMode.CLAMP);
        p.setStyle(Paint.Style.FILL);
        for (int side = -1; side <= 1; side += 2) {
            if (td != 2 && td != side) continue;
            gm.reset();
            if (side > 0) { gm.setScale(-1, 1); gm.postTranslate(W, 0); }
            turnGrad.setLocalMatrix(gm);
            p.setShader(turnGrad);
            if (side < 0) c.drawRect(0, 0, W / 2f, H, p); else c.drawRect(W / 2f, 0, W, H, p);
            p.setShader(null);
        }
    }

    private static boolean in(float[] r, float x, float y) { return x >= r[0] && x < r[2] && y >= r[1] && y < r[3]; }

    /** '이 방향 아님' 저장 뒤 5초: 안내 + 취소 버튼 (누르면 되돌림) */
    private void blockChip(Canvas c, float x, float y, float w, float h) {
        rect(c, x, y, w, h, 16, TILE);
        text(c, "이 방향 아님 저장", x + 22, y + h / 2 - 4, 24, FG, txtB, Paint.Align.LEFT);
        text(c, "이 방향에선 다시 안 알림", x + 22, y + h / 2 + 26, 18, MUTED, txt, Paint.Align.LEFT);
        float bw = 110;
        rect(c, x + w - bw - 14, y + 14, bw, h - 28, 12, AMBER);
        text(c, "취소", x + w - bw / 2 - 14, y + h / 2 + 9, 24, BG, txtB, Paint.Align.CENTER);
        chipHit = new float[]{x, y, x + w, y + h};
    }

    private final Path arrowPath = new Path();

    /** 초록 화살표 (dir -1 왼쪽, 1 오른쪽), sz = 가로 길이 */
    private void turnArrow(Canvas c, float cx, float cy, int dir, float sz) {
        float w = sz, h = sz * 0.86f, t = sz * 0.34f, k = dir;
        float tip = cx + k * w / 2, neck = cx + k * (w / 2 - h * 0.55f), tail = cx - k * w / 2;
        arrowPath.reset();
        arrowPath.moveTo(tip, cy);
        arrowPath.lineTo(neck, cy - h / 2);
        arrowPath.lineTo(neck, cy - t / 2);
        arrowPath.lineTo(tail, cy - t / 2);
        arrowPath.lineTo(tail, cy + t / 2);
        arrowPath.lineTo(neck, cy + t / 2);
        arrowPath.lineTo(neck, cy + h / 2);
        arrowPath.close();
        p.setStyle(Paint.Style.FILL);
        p.setColor(GREEN);
        c.drawPath(arrowPath, p);
    }

    private static float wedgeW(float v) { return 14 + v / Config.RPM_MAX * 50; }
    private static float wy(float v, float y0, float top) { return y0 - v / Config.RPM_MAX * (y0 - top); }

    /** 쐐기 v0~v1 구간 채우기 (오른쪽 끝 R 기준, 색은 p에 미리) */
    private void wedge(Canvas c, float R, float v0, float v1, float y0, float top) {
        if (v1 <= v0) return;
        path.reset();
        path.moveTo(R, wy(v0, y0, top));
        path.lineTo(R - wedgeW(v0), wy(v0, y0, top));
        path.lineTo(R - wedgeW(v1), wy(v1, y0, top));
        path.lineTo(R, wy(v1, y0, top));
        path.close();
        c.drawPath(path, p);
    }

    /** G 원: 0.5·1.0G 링, 십자, 방향별 최고 외곽선(주황), 최근 2초 궤적, 지금 점. 종G는 몸 쏠리는 방향(제동 위, 가속 아래) */
    private void gCircle(Canvas c, float cx, float cy, float R) {
        float sc = R / Config.G_MAX;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2);
        p.setColor(DIM);
        c.drawCircle(cx, cy, 0.5f * sc, p);
        c.drawCircle(cx, cy, 1.0f * sc, p);
        c.drawLine(cx - R, cy, cx + R, cy, p);
        c.drawLine(cx, cy - R, cx, cy + R, p);
        // 외곽선: 값 있는 칸만 이음
        path.reset();
        int nb = Config.G_ENV_BINS, cnt = 0;
        for (int b = 0; b < nb; b++) {
            float m = logic.gEnv[b];
            if (m <= 0) continue;
            double a = -Math.PI + (b + 0.5) * 2 * Math.PI / nb;
            float x = cx + (float) (Math.cos(a) * m * sc), y = cy + (float) (Math.sin(a) * m * sc);   // 몸 쏠리는 방향: 제동 위
            if (cnt++ == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        if (cnt >= 3) {
            path.close();
            p.setColor(AMBER);
            p.setStrokeWidth(3);
            c.drawPath(path, p);
        }
        p.setStyle(Paint.Style.FILL);
        text(c, "0.5", cx + 0.5f * sc * 0.71f + 6, cy - 0.5f * sc * 0.71f - 6, 18, MUTED, txt, Paint.Align.LEFT);
        text(c, "1.0", cx + 1.0f * sc * 0.71f + 6, cy - 1.0f * sc * 0.71f - 6, 18, MUTED, txt, Paint.Align.LEFT);
        text(c, "제동", cx, cy - R - 14, 20, MUTED, txt, Paint.Align.CENTER);   // 몸 쏠리는 방향 (레이싱 G 미터 방식)
        text(c, "가속", cx, cy + R + 30, 20, MUTED, txt, Paint.Align.CENTER);
        text(c, "좌", cx - R - 14, cy + 7, 20, MUTED, txt, Paint.Align.RIGHT);
        text(c, "우", cx + R + 14, cy + 7, 20, MUTED, txt, Paint.Align.LEFT);
        // 궤적 (오래된 점일수록 흐리게)
        int n = logic.gTrailN, len = Math.min(n, DriveLogic.G_TRAIL);
        for (int k = 0; k < len; k++) {
            int i = (n - len + k) % DriveLogic.G_TRAIL;
            float a = (k + 1f) / len;
            p.setColor(withAlpha(SKY, Math.round((0.15f + 0.5f * a) * 255)));
            c.drawCircle(cx + clampG(logic.gTrailLat[i]) * sc, cy + clampG(logic.gTrailLong[i]) * sc, 6, p);
        }
        float la = logic.gLat, lo = logic.gLong;
        if (!Float.isNaN(la)) {
            p.setColor(WHITE);
            c.drawCircle(cx + clampG(la) * sc, cy + clampG(lo) * sc, 16, p);
        }
    }

    private static float clampG(float v) { return Math.max(-Config.G_MAX, Math.min(Config.G_MAX, v)); }

    /** 주행 2 왼쪽 타이어 칸: 네 바퀴 값만 */
    private void tpms2(Canvas c, float x, float y, float w, float h, long now) {
        boolean live = now - s.tpmsMs < 5000;
        boolean warn = live && s.tpmsWarn;
        rect(c, x, y, w, h, 14, warn ? RED : TILE);
        String unit = s.tpmsUnit == 1 ? "kPa" : s.tpmsUnit == 2 ? "bar" : "psi";
        text(c, "타이어 " + unit + (warn ? " · 경고" : ""), x + 24, y + 38, 22, warn ? WHITE : MUTED, txt, Paint.Align.LEFT);
        for (int k = 0; k < 4; k++) {
            int v = s.tpms[k];
            String t = live && v >= 0 ? String.valueOf(v) : "--";
            boolean low = live && v >= 0 && s.tpmsUnit == 0 && v < Config.TPMS_LOW_PSI;
            float px = x + 60 + (k % 2) * 130, py = y + 92 + (k / 2) * 44;
            if (low) rect(c, px - 6, py - 36, width(t, 40, subNum) + 12, 46, 8, WARN_BG);
            text(c, t, px, py, 40, low ? WARN_VAL : (warn ? WHITE : FG), subNum, Paint.Align.LEFT);
        }
    }

    private void tile(Canvas c, float x, float y, float w, float h, String label, String val) {
        rect(c, x, y, w, h, 12, TILE);
        text(c, label, x + 16, y + 30, 14, MUTED, txt, Paint.Align.LEFT);
        text(c, val, x + 16, y + h - 16, h > 90 ? 44 : 34, FG, num, Paint.Align.LEFT);
    }

    /** 수온 + 예열 단계: 냉간 파랑, 예열 중 연하늘 + 진행 막대, 과열 노랑 */
    private void coolantTile(Canvas c, float x, float w) {
        float t = s.coolantC;
        int st = logic.warmStage;
        if (!Float.isNaN(t) && t >= Config.COOLANT_WARN_C) { bigTile(c, x, w, "수온", fmt(t, 0) + "°", true); return; }
        if (st >= 2) { bigTile(c, x, w, "수온", fmt(t, 0) + "°", false); return; }
        boolean cold = st == 0;
        int bg = cold ? BLUE : SKY, fgc = cold ? WHITE : BG, lab = cold ? 0xFFDCE6FB : 0xFF0B3A52;
        rect(c, x, 540, w, 150, 14, bg);
        text(c, "수온 · 예열 중 (~" + fmtInt(logic.redlineNow) + ")", x + 24, 580, 22, lab, txt, Paint.Align.LEFT);
        text(c, fmt(t, 0) + "°", x + 24, 668, 80, fgc, subNum, Paint.Align.LEFT);
        float frac = Math.max(0, Math.min(1, (t - 30f) / (Config.WARM_DONE_C - 30f)));
        rect(c, x + 170, 636, w - 194, 14, 7, cold ? 0x553A5BA8 : 0x5507415E);
        rect(c, x + 170, 636, (w - 194) * frac, 14, 7, fgc);
    }

    private void pedal(Canvas c, float x, float frac, int color, String val, String label) {
        text(c, val, x + 60, 274, 36, WHITE, subNum, Paint.Align.CENTER);   // 단 표시 숫자와 안 겹치게 268→274
        float top = 280, h = 210;
        rect(c, x, top, 120, h, 12, TRACK);
        frac = Math.max(0, Math.min(1, frac));
        if (frac > 0.01f) rect(c, x, top + h * (1 - frac), 120, h * frac, 12, color);
        text(c, label, x + 60, 518, 20, MUTED, txt, Paint.Align.CENTER);
    }

    // 단 위치 칸 역할 색
    private static final int CUR_COL = 0xFF9ED8F5, NEXT_COL = 0xFFD4EC9E, POW_COL = 0xFFFFE45C,
            ECO_COL = 0xFF34D399, OTHER_COL = 0xFF5A636C;
    private static final float GEAR_BOX_GAP = 80f;
    private final boolean[] segLit = new boolean[Config.RPM_MAX / 100];   // RPM 바 칸 켜짐 상태 (히스테리시스용)   // 단 상자끼리 최소 간격(px)

    /** 현재 단: 최대출력 > 연비 > 하늘. 나머지: 최대출력 > 바로 아랫단 > 연비 > 회색 */
    private static int gearRoleColor(int g, int cur, int pow, int eco) {
        if (g == cur) return g == pow ? POW_COL : g == eco ? ECO_COL : CUR_COL;
        if (g == pow) return POW_COL;
        if (cur > 1 && g == cur - 1) return NEXT_COL;
        if (g == eco) return ECO_COL;
        return OTHER_COL;
    }

    private static int gearRoleText(int g, int cur, int pow, int eco) {
        int c = gearRoleColor(g, cur, pow, eco);
        if (c == CUR_COL) return 0xFF050607;
        if (c == NEXT_COL) return 0xFF1A2604;
        if (c == POW_COL) return 0xFF2A2200;
        if (c == ECO_COL) return 0xFF04281A;
        return 0xFFFFFFFF;
    }

    /** 1,200 → 1,000rpm 사이에서 서서히 투명해짐 */
    /** 단 위치 표시 투명도: 1,000~1,200rpm에서 서서히 나타나고, (한계 − 300)~한계에서 서서히 사라짐 */
    private static int gearFade(float rpm, int lim) {
        float in = (rpm - Config.GEAR_MARK_MIN_RPM) / (Config.GEAR_MARK_FADE_RPM - Config.GEAR_MARK_MIN_RPM);
        float out = (lim - rpm) / Config.GEAR_MARK_FADE_OUT_RPM;
        float f = Math.min(1, Math.min(in, out));
        return Math.max(0, Math.min(255, Math.round(f * 255)));
    }

    private static int withAlpha(int color, int a) {
        return (color & 0x00FFFFFF) | (Math.min(255, Math.max(0, a)) << 24);
    }

    private void bigTile(Canvas c, float x, float w, String label, String val, boolean warn) {
        rect(c, x, 540, w, 150, 14, warn ? WARN_BG : TILE);
        text(c, warn ? label + " · 높음" : label, x + 24, 580, 24, warn ? WARN_LABEL : MUTED, txt, Paint.Align.LEFT);
        text(c, val, x + 24, 668, 80, warn ? WARN_VAL : FG, subNum, Paint.Align.LEFT);
    }

    /** 4바퀴 공기압. 값은 TPMS11 원시값, 단위는 UNIT 필드(추정: 0 psi, 1 kPa, 2 bar) */
    private void tpmsTile(Canvas c, float x, float w, long now) {
        boolean live = now - s.tpmsMs < 5000;
        boolean warn = live && s.tpmsWarn;
        rect(c, x, 540, w, 150, 14, warn ? RED : TILE);
        String unit = s.tpmsUnit == 1 ? "kPa" : s.tpmsUnit == 2 ? "bar" : "psi";
        text(c, "타이어 " + unit + (warn ? " · 경고" : ""), x + 24, 570, 18, warn ? WHITE : MUTED, txt, Paint.Align.LEFT);
        float cx = x + w / 2 + 50;   // 왼쪽 위 라벨과 안 겹치게 차 그림을 오른쪽으로
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(DIM);
        r.set(cx - 22, 568, cx + 22, 674);
        c.drawRoundRect(r, 14, 14, p);
        p.setStyle(Paint.Style.FILL);
        rect(c, cx - 30, 578, 10, 22, 3, DIM);
        rect(c, cx + 20, 578, 10, 22, 3, DIM);
        rect(c, cx - 30, 642, 10, 22, 3, DIM);
        rect(c, cx + 20, 642, 10, 22, 3, DIM);
        float[][] pos = {{cx - 40, 604}, {cx + 44, 604}, {cx - 40, 668}, {cx + 44, 668}};
        for (int k = 0; k < 4; k++) {
            int v = s.tpms[k];
            String t = live && v >= 0 ? String.valueOf(v) : "--";
            boolean low = live && v >= 0 && s.tpmsUnit == 0 && v < Config.TPMS_LOW_PSI;
            boolean leftSide = (k % 2) == 0;
            float tx = pos[k][0], ty = pos[k][1];
            if (low) {
                float tw = width(t, 40, subNum);
                rect(c, leftSide ? tx - tw - 6 : tx - 6, ty - 38, tw + 12, 48, 8, WARN_BG);
            }
            text(c, t, tx, ty, 40, low ? WARN_VAL : (warn ? WHITE : FG), subNum, leftSide ? Paint.Align.RIGHT : Paint.Align.LEFT);
        }
    }

    // ---------------- 오늘 요약 ----------------

    private void summary(Canvas c) {
        long m = logic.movingMs / 60000;
        long wu = logic.warmupSec;
        String line = String.format(Locale.US, "주행 %d:%02d   거리 %.1f km   레드존 진입 %d회   5,000rpm 이상 %.0f%%   예열 %s",
                m / 60, m % 60, logic.distanceKm, logic.redlineHits, logic.over5000Pct(),
                wu < 0 ? "--" : String.format(Locale.US, "%d:%02d", wu / 60, wu % 60));
        text(c, line, SAFE, 100, 18, MUTED, txt, Paint.Align.LEFT);
        Object[][] g = {
                {"RPM", "rpm", (float) Config.RPM_MAX, logic.rpmStat, 0, 0xFFD9DEE2},
                {"속도", "km/h", 200f, logic.speedStat, 0, 0xFFD9DEE2},
                {"부스트", "bar", 1.5f, logic.boostStat, 2, CYAN},
                {"횡G", "G", 1.2f, logic.latStat, 2, CYAN},
                {"제동G", "G", 1.2f, logic.brakeGStat, 2, ORANGE},
                {"브레이크 유압", "bar", 150f, logic.brakeBarStat, 0, ORANGE},
                {"수온", "°C", 130f, logic.coolantStat, 0, GREEN},
                {"흡기온", "°C", 80f, logic.iatStat, 0, GREEN},
        };
        float tw = (W - 72 - 48) / 4f, th = 280;
        for (int i = 0; i < 8; i++) {
            float x = 36 + (i % 4) * (tw + 16), y = 124 + (i / 4) * (th + 16);
            DriveLogic.Stat st = (DriveLogic.Stat) g[i][3];
            arcTile(c, x, y, tw, th, (String) g[i][0], (String) g[i][1], (Float) g[i][2], st.peak, st.avg(), (Integer) g[i][4], (Integer) g[i][5]);
        }
    }

    private void arcTile(Canvas c, float x, float y, float w, float h, String label, String unit,
                         float max, float peak, float avg, int dp, int color) {
        rect(c, x, y, w, h, 16, TILE);
        text(c, label, x + 20, y + 32, 15, MUTED, txt, Paint.Align.LEFT);
        text(c, unit, x + w - 20, y + 32, 15, MUTED, txt, Paint.Align.RIGHT);
        float cx = x + w / 2, cy = y + 170, rad = 92;
        r.set(cx - rad, cy - rad, cx + rad, cy + rad);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(14);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(TRACK);
        c.drawArc(r, 180, 180, false, p);
        float fp = Float.isNaN(peak) ? 0 : Math.min(1, Math.max(0, peak / max));
        float fa = Float.isNaN(avg) ? 0 : Math.min(1, Math.max(0, avg / max));
        p.setColor((color & 0x00FFFFFF) | 0x5A000000);
        if (fp > 0) c.drawArc(r, 180, 180 * fp, false, p);
        p.setColor(color);
        if (fa > 0) c.drawArc(r, 180, 180 * fa, false, p);
        if (fp > 0) {
            double a = Math.PI * (1 - fp);
            p.setColor(WHITE);
            p.setStrokeWidth(4);
            c.drawLine(cx + 76 * (float) Math.cos(a), cy - 76 * (float) Math.sin(a),
                    cx + 106 * (float) Math.cos(a), cy - 106 * (float) Math.sin(a), p);
        }
        p.setStyle(Paint.Style.FILL);
        p.setStrokeCap(Paint.Cap.BUTT);
        text(c, "최고", cx - 6 - width(fmt(peak, dp), 52, num) / 2 - 8, cy + 6, 13, MUTED, txt, Paint.Align.RIGHT);
        text(c, fmt(peak, dp), cx, cy + 10, 52, FG, num, Paint.Align.CENTER);
        text(c, "평균 " + fmt(avg, dp), cx, cy + 50, 22, color, num, Paint.Align.CENTER);
    }

    // ---------------- 레브매칭 기록 ----------------

    // ---------------- CAN 진단 ----------------
    private float button(Canvas c, float x, String label, boolean on, int idx) {
        float w = width(label, 17, txtB) + 40;
        rect(c, x, 86, w, 46, 12, on ? AMBER : TILE);
        text(c, label, x + w / 2, 116, 17, on ? BG : FG, txtB, Paint.Align.CENTER);
        diagBtn[idx * 2] = x;
        diagBtn[idx * 2 + 1] = x + w;
        return x + w + 12;
    }

    private static boolean known(int id) {
        return id == 0x316 || id == 0x329 || id == 0x220 || id == 0x492 || id == 0x18F
                || id == 0x386 || id == 0x547 || id == 0x2A0 || id == 0x593 || id == 0x541;
    }

    private void diagScreen(Canvas c, long now) {
        boolean rec = diag.logging();
        float x = button(c, SAFE, "바뀜 초기화", false, 0);
        x = button(c, x, "표시 " + diag.marker, false, 1);
        x = button(c, x, rec ? "기록 중지" : "기록 시작", rec, 2);
        x = button(c, x + 24, "데모", host.demoOn(), 3);
        x = button(c, x, "입력: " + host.sourceLabel().split(" ")[0], false, 4);
        x = button(c, x + 24, "동글 업데이트", false, 5);
        int nb = host.camBlockCount();
        x = button(c, x + 24, now - blockClearArmMs < 3000 ? "한 번 더: 전부 지움" : "이 방향 아님 " + nb + "개",
                now - blockClearArmMs < 3000, 6);

        List<CanDiag.Row> rows = diag.snapshot();
        boolean live = now - diag.lastPacketMs < 1000;
        String info = !live ? (s.dongleFw > 0 ? "진단 데이터 없음 · CAN 신호 없거나 동글 펌웨어가 옛 버전"
                                              : "진단 데이터 없음 · 동글 연결 확인")
                : "ID " + rows.size() + "개" + (rec ? " · 기록: " + diag.logName : "")
                  + String.format(Locale.US, " · %.1f km/h per 1000rpm · 속도 보정 ×%.3f (%d회)%s",
                        s.kmhPer1000(), s.speedCal, s.speedCalN,
                        Float.isNaN(s.gpsKmh) ? "" : String.format(Locale.US, " · GPS %.0f", s.gpsKmh));
        text(c, info, SAFE, 147, 15, live ? MUTED : RED, txt, Paint.Align.LEFT);   // 버튼 줄 아래 (버튼이 늘어서)

        // 2열 표. 노란 바이트 = '바뀜 초기화' 이후 값이 바뀐 바이트
        final float top = 176, rowH = 21.5f, colW = (W - 72) / 2f;
        final int perCol = (int) ((H - 40 - top) / rowH), perPage = perCol * 2;
        diagPages = Math.max(1, (rows.size() + perPage - 1) / perPage);
        if (diagPage >= diagPages) diagPage = 0;
        for (int col = 0; col < 2; col++) {
            float cx = 36 + col * colW;
            text(c, "ID     Hz   데이터 (노랑 = 바뀜)", cx, top - 14, 14, DIM, txt, Paint.Align.LEFT);
        }
        int start = diagPage * perPage;
        for (int k = 0; k < perPage && start + k < rows.size(); k++) {
            CanDiag.Row r = rows.get(start + k);
            float cx = 36 + (k / perCol) * colW, y = top + (k % perCol) * rowH + 6;
            text(c, String.format(Locale.US, "%03X", r.id), cx, y, 17, known(r.id) ? CYAN : FG, mono, Paint.Align.LEFT);
            text(c, String.format(Locale.US, "%4.0f", r.hz), cx + 46, y, 17, MUTED, mono, Paint.Align.LEFT);
            for (int j = 0; j < r.dlc; j++) {
                text(c, String.format(Locale.US, "%02X", r.d[j] & 0xFF), cx + 112 + j * 34, y, 17,
                        r.chg[j] ? AMBER : DIM, mono, Paint.Align.LEFT);
            }
        }
        if (diagPages > 1) text(c, (diagPage + 1) + " / " + diagPages + " 쪽 · 표를 누르면 다음 쪽",
                W - 80, H - 34, 14, MUTED, txt, Paint.Align.RIGHT);
    }

    // 기록 탭 "로그 삭제" 버튼 (최근 20회 패널 오른쪽 위). 한 번 → 확인(3초), 한 번 더 → 삭제
    private static final float DEL_W = 170, DEL_H = 40, DEL_X = W - 36 - 20 - DEL_W, DEL_Y = 226;
    private long logDelArmMs = 0, logDelDoneMs = 0;
    private int logDelCount = 0;
    // 삭제 버튼 왼쪽 "로그 공유" (삭제 확인 때 넓어지는 빨간 칸 80px과 안 겹치게)
    private static final float SHARE_W = 150, SHARE_X = DEL_X - 80 - 12 - SHARE_W;
    private long logShareMs = 0;
    private int logShareCount = 0;

    private void deleteButton(Canvas c) {
        long now = System.currentTimeMillis();
        if (now - logShareMs < 2000) {
            boolean none = logShareCount == 0;
            rect(c, SHARE_X, DEL_Y, SHARE_W, DEL_H, 10, none ? TRACK : 0xFF0F2A1F);
            text(c, none ? "로그 없음" : logShareCount + "개 파일 공유", SHARE_X + SHARE_W / 2, DEL_Y + 26, 16, none ? MUTED : GREEN, txtB, Paint.Align.CENTER);
        } else {
            rect(c, SHARE_X, DEL_Y, SHARE_W, DEL_H, 10, TRACK);
            text(c, "로그 공유", SHARE_X + SHARE_W / 2, DEL_Y + 26, 17, MUTED, txtB, Paint.Align.CENTER);
        }
        if (now - logDelArmMs < 3000) {
            rect(c, DEL_X - 80, DEL_Y, DEL_W + 80, DEL_H, 10, RED);
            text(c, "한 번 더 누르면 삭제", DEL_X - 80 + (DEL_W + 80) / 2, DEL_Y + 26, 17, WHITE, txtB, Paint.Align.CENTER);
        } else if (now - logDelDoneMs < 2000) {
            rect(c, DEL_X, DEL_Y, DEL_W, DEL_H, 10, 0xFF0F2A1F);
            text(c, "삭제됨 · " + logDelCount + "개 파일", DEL_X + DEL_W / 2, DEL_Y + 26, 16, GREEN, txtB, Paint.Align.CENTER);
        } else {
            rect(c, DEL_X, DEL_Y, DEL_W, DEL_H, 10, TRACK);
            text(c, "로그 삭제", DEL_X + DEL_W / 2, DEL_Y + 26, 17, MUTED, txtB, Paint.Align.CENTER);
        }
    }

    private void records(Canvas c) {
        List<DriveLogic.Shot> shots = new java.util.ArrayList<DriveLogic.Shot>();
        for (DriveLogic.Shot s0 : logic.shotsCopy()) if (s0.up == recUp) shots.add(s0);
        int[] cnt = new int[4];
        long sum = 0;
        for (DriveLogic.Shot s0 : shots) { cnt["ABCD".indexOf(s0.grade)]++; sum += s0.swing; }
        int n = shots.size();
        // 다운 / 업 전환 (눌러서)
        rect(c, 36, 90, 200, 110, 14, recUp ? BLUE : 0xFF2A2140);
        text(c, recUp ? "↑ 업시프트" : "↓ 다운시프트", 136, 148, 24, WHITE, txtB, Paint.Align.CENTER);
        text(c, "눌러서 전환", 136, 178, 14, 0xCCFFFFFF, txt, Paint.Align.CENTER);
        tile(c, 252, 90, 160, 110, "횟수", String.valueOf(n));
        tile(c, 428, 90, 160, 110, "평균 튄 폭", n == 0 ? "--" : String.valueOf(Math.round(sum / (float) n)));
        rect(c, 604, 90, W - 640, 110, 14, TILE);
        text(c, "등급 비율", 624, 120, 14, MUTED, txt, Paint.Align.LEFT);
        float bx = 624, bw = W - 680;
        int[] cols = {GRADE_A, GRADE_B, GRADE_C, GRADE_D};
        if (n == 0) rect(c, bx, 140, bw, 34, 6, TRACK);
        for (int i = 0; i < 4 && n > 0; i++) {
            float w = bw * cnt[i] / n;
            if (w <= 0) continue;
            rect(c, bx, 140, w, 34, 0, cols[i]);
            if (w > 40) text(c, "ABCD".charAt(i) + " " + cnt[i], bx + 10, 165, 18, BG, num, Paint.Align.LEFT);
            bx += w;
        }

        // 기어별 평균 튄 폭
        rect(c, 36, 216, 520, 470, 14, TILE);
        text(c, "기어별 평균 튄 폭 (rpm)", 56, 248, 14, MUTED, txt, Paint.Align.LEFT);
        float y = 290;
        for (int row = 0; row < 5; row++) {
            int from = recUp ? row + 1 : 6 - row;
            long sm = 0; int k = 0;
            for (DriveLogic.Shot s0 : shots) if (s0.fromGear == from) { sm += s0.swing; k++; }
            text(c, from + "→" + (recUp ? from + 1 : from - 1), 56, y + 8, 24, FG, num, Paint.Align.LEFT);
            float tx = 130, tw = 330;
            rect(c, tx, y - 9, tw, 18, 4, 0xFF15191D);
            rect(c, tx + tw / 2 - 1, y - 9, 2, 18, 0, DIM);
            if (k > 0) {
                float avg = sm / (float) k;
                float w = Math.min(Math.abs(avg), 500) / 500f * tw / 2;
                int col = gradeColor(DriveLogic.grade(Math.round(avg)));
                rect(c, avg < 0 ? tx + tw / 2 - w : tx + tw / 2, y - 7, w, 14, 3, col);
                text(c, (avg > 0 ? "+" : avg < 0 ? "−" : "") + Math.round(Math.abs(avg)), 536, y + 8, 24, col, num, Paint.Align.RIGHT);
            } else {
                text(c, "--", 536, y + 8, 24, DIM, num, Paint.Align.RIGHT);
            }
            y += 70;
        }

        // 최근 20회
        float px = 572, pw = W - 36 - px, py = 216, ph = 470;
        rect(c, px, py, pw, ph, 14, TILE);
        text(c, "최근 20회 · 위 = 접점 rpm 높음 · 아래 = 낮음", px + 20, py + 32, 14, MUTED, txt, Paint.Align.LEFT);
        float cx0 = px + 20, cw = pw - 40, mid = py + 60 + (ph - 100) / 2f, half = (ph - 100) / 2f;
        rect(c, cx0, mid, cw, 1, 0, DIM);
        int start = Math.max(0, n - 20);
        float slot = cw / 20f;
        for (int i = start; i < n; i++) {
            DriveLogic.Shot s0 = shots.get(i);
            float hh = Math.min(Math.abs(s0.swing), 500) / 500f * half;
            float x = cx0 + (i - start) * slot + 4;
            int col = gradeColor(s0.grade);
            if (s0.swing >= 0) rect(c, x, mid - hh, slot - 8, hh, 3, col);
            else rect(c, x, mid, slot - 8, hh, 3, col);
        }
        if (n == 0) text(c, recUp ? "아직 업시프트 기록이 없어요" : "아직 다운시프트 기록이 없어요", px + pw / 2, mid - 12, 20, DIM, txt, Paint.Align.CENTER);
        else {
            // 최근 1회 상세: 오차가 블리핑 세기 탓인지 타이밍 탓인지 구분용
            DriveLogic.Shot l = shots.get(n - 1);
            String d = recUp
                    ? String.format(Locale.US, "최근 %d→%d · 접점 %,d · 목표 %,d · 충격 %,d rpm/s · 변속 %.1f초",
                        l.fromGear, l.toGear, l.biteRpm, l.target, l.shock, l.shiftMs / 1000f)
                    : String.format(Locale.US, "최근 %d→%d · 블리핑 최고 %,d · 접점 %,d · 목표 %,d · 충격 %,d rpm/s",
                        l.fromGear, l.toGear, l.peakRpm, l.biteRpm, l.target, l.shock);
            text(c, d, px + 20, py + ph - 18, 16, FG, txt, Paint.Align.LEFT);
        }
        deleteButton(c);
    }
}
