package kr.hmnya.gauge;

/** CAN에서 해석한 현재 차량 상태. 디코더 스레드가 쓰고 UI가 읽음. */
public final class VehicleState {
    public volatile float rpm;
    public volatile float speedKmh;
    public volatile float coolantC = Float.NaN;
    public volatile float oilC = Float.NaN;   // 이 차는 고정값이라 안 씀
    /** 흡기온 (EMS15 0x547 또는 EMS5 0x2A0) */
    public volatile float iatC = Float.NaN;
    /** TPMS11 0x593: 앞왼, 앞오, 뒤왼, 뒤오 (원시값, 단위는 tpmsUnit) */
    public final int[] tpms = {-1, -1, -1, -1};
    public volatile int tpmsUnit = -1;
    public volatile boolean tpmsWarn;
    public volatile long tpmsMs;
    /** EMS14 0x545: 배터리 전압, 엔진 경고등(MIL) */
    public volatile float battV = Float.NaN;
    public volatile boolean mil;
    /** 후진 스위치 (CGW1 0x541 바이트6 0x40) */
    public volatile boolean reverse;
    /** 방향지시등 (CGW1): 램프가 켜졌던 마지막 시각. 깜빡이는 동안 계속 갱신 */
    public volatile long turnLMs, turnRMs, hazardMs;
    // 깜빡임 박자: CAN 램프 신호가 켜질 때마다 기준점을 30%씩 따라가고 주기도 실제 간격으로 고침 → 계기판과 어긋남이 쌓이지 않음
    private volatile long turnAnchor, lampRise;
    private volatile float turnPeriod = 700;
    private volatile boolean lampPrev;
    /** CAN → 동글 → 블루투스 지연만큼 앞당겨 켬 (영상 실측 약 0.08초) */
    public static final int TURN_LEAD_MS = 80;

    /** CanDecoder: CGW1 받을 때마다 램프 신호(좌·우·비상 중 하나라도) */
    public void turnLamp(boolean on, long now) {
        if (on && !lampPrev) {
            long gap = now - lampRise, a = turnAnchor;
            if (lampRise == 0 || gap > 1500 || a == 0) {
                turnAnchor = now;
                turnPeriod = 700;
            } else {
                if (gap > 550 && gap < 850) turnPeriod += 0.2f * (gap - turnPeriod);
                double P = turnPeriod;
                double pred = a + Math.round((now - a) / P) * P;
                turnAnchor = a + Math.round(0.3 * (now - pred));
            }
            lampRise = now;
        }
        lampPrev = on;
    }

    /** 방향지시등: -1 좌, 1 우, 2 비상등(양쪽), 0 없음. 램프 신호가 0.7초 안에 있었으면 켜진 것 */
    public int turnDir(long now) {
        boolean l = now - turnLMs < 700, r = now - turnRMs < 700, h = now - hazardMs < 700;
        if (h || (l && r)) return 2;
        return l ? -1 : r ? 1 : 0;
    }

    /** 깜빡임 켜짐 단계: 계기판 램프에 맞춘 박자 (기본 0.70초, 절반 켜짐). 화면 화살표·소리가 같이 씀 */
    public boolean turnOn(long now) {
        if (turnDir(now) == 0) { turnAnchor = 0; return false; }
        long a = turnAnchor;
        if (a == 0) turnAnchor = a = now;
        double P = turnPeriod, ph = (now + TURN_LEAD_MS - a) % P;
        if (ph < 0) ph += P;
        return ph < P / 2;
    }
    public volatile float boostBar = Float.NaN;
    public volatile float throttlePct;
    public volatile float brakeBar;
    public volatile boolean brakeValid;
    public volatile boolean brakeOn;
    public volatile boolean clutch;
    public volatile float latG = Float.NaN;
    public volatile float longG = Float.NaN;

    public volatile long lastFrameMs;
    public volatile long rpmMs;        // EMS11(rpm) 마지막 수신. 시동 꺼지면 EMS가 멈춰도 바디 프레임은 계속 올 수 있어서 따로 둠
    public volatile int framesPerSec;
    /** 동글 OTA 상태 (0x7FD): 0 대기 1 Wi-Fi 연결 중 2 Wi-Fi 못 찾음 3 확인 중 4 최신 5 받는 중 6 실패 7 주행 중이라 미룸 8 Wi-Fi 미설정 9 재부팅 */
    public volatile int dongleOta = 0, dongleOtaProg = 0;
    public volatile int dongleMinApp = 0;   // 동글이 요구하는 최소 앱 버전 (주*1000000+기능*1000+패치, 0 = 모름/옛 펌웨어)
    /** 동글 펌웨어 버전 (YYYYMMDDHHMM), 0이면 모름 */
    public volatile long dongleFw;

    /** 앞바퀴(구동륜) 평균 속도, WHL_SPD11 0x386. 0.03125km/h 단위라 저속에서도 정밀 */
    public volatile float wheelKmh;
    public volatile long wheelMs;

    /** GPS 보정값 (GpsCal이 학습): 화면 속도 = CAN 속도 × speedCal */
    public volatile float speedCal = 1f;
    public volatile int speedCalN = 0;
    public volatile float gpsKmh = Float.NaN;

    /** 단속카메라 알림 (CamAlert): camLim 0이면 없음. camDist = camFixMs 때 거리(m), -1이면 거리 없음(구간단속 중) */
    public volatile int camLim;
    public volatile String camKind = "";
    public volatile float camDist = -1;
    public volatile long camFixMs;
    /** 알림 중인 카메라 / 구간단속이 어린이보호구역 */
    public volatile boolean camSchool, secSchool;
    /** 알림 중인 카메라의 '킨'(잡음) 소리가 울렸는지 — 울린 뒤에만 제한속도 초과 킨콘·화면 깜빡임 */
    public volatile boolean camArmed;
    /** 패싱(상향등 당김) 1.5초 안에 두 번 한 때 (CanDecoder) → 알림 중 카메라 '이 방향 아님' */
    public volatile long passDoubleMs;
    /** '이 방향 아님' 저장한 때 (화면에 5초 '취소') */
    public volatile long camBlockMs;

    /** 경고 여유 km/h: 어린이보호구역·제한 30 이하는 0, 70 이하는 +3, 80 이상은 +5 */
    public static float margin(int lim, boolean school) {
        if (school || lim <= 30) return 0;
        return lim <= 70 ? 3 : 5;
    }
    /** 구간단속 중 (CamAlert): secLim 0이면 아님. secRemain = secFixMs 때 남은 거리(m), -1이면 모름 */
    public volatile int secLim;
    public volatile float secAvg, secRemain = -1, secTotal;
    public volatile long secFixMs;
    /** 구간단속 중 끝 카메라까지 거리 (secEndFixMs 때, -1 = 안 잡힘) */
    public volatile float secEndDist = -1;
    public volatile long secEndFixMs;

    /** 단속 카메라 앞에서 제한속도 + 여유(margin) 넘음(구간단속 중엔 구간 평균이 넘음). GPS 20초 넘게 없으면 아님 — 화면 깜빡임·킨콘과 같은 기준 */
    public boolean overLimit(long now) {
        int cl = camLim > 0 && camArmed && now - camFixMs < 20_000 ? camLim : 0;
        if (cl > 0) return displaySpeed() > cl + margin(cl, camSchool);
        int sl = secLim > 0 && now - secFixMs < 20_000 ? secLim : 0;
        if (sl <= 0) return false;
        float sm = sl + margin(sl, secSchool);
        if (secAvg > sm) return true;
        // 끝 카메라 300m 안: 지점 속도도 찍으니 순간 속도도 봄
        float ed = secEndDist;
        if (ed >= 0 && now - secEndFixMs < 20_000) {
            ed -= displaySpeed() / 3.6f * (now - secEndFixMs) / 1000f;
            if (ed <= 300 && displaySpeed() > sm) return true;
        }
        return false;
    }

    /** 보정 전 CAN 속도: 바퀴 속도(정밀) 우선, 없으면 EMS11 */
    public float rawSpeed() {
        return System.currentTimeMillis() - wheelMs < 500 ? wheelKmh : speedKmh;
    }

    /** 화면·통계용 속도 (GPS 보정 적용) */
    public float displaySpeed() {
        return rawSpeed() * speedCal;
    }

    /** 기어 판정용 속도: 바퀴 속도가 들어오면 그걸, 아니면 EMS11 속도(1km/h 단위). 보정 안 함 (rpm과의 비율이 기준) */
    public float gearSpeed() {
        return System.currentTimeMillis() - wheelMs < 500 ? wheelKmh : speedKmh;
    }

    /** 현재 1000rpm당 속도 (기어비 보정용 디버그 값) */
    public float kmhPer1000() {
        return rpm > 500 ? gearSpeed() / (rpm / 1000f) : 0f;
    }
}
