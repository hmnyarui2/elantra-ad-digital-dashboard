package kr.hmnya.gauge;

/** 튜닝 값 모음. 실차 테스트 후 여기 숫자만 바꾸면 됨. */
public final class Config {
    private Config() {}

    // ---- RPM ----
    public static final int RPM_MAX = 6500;          // RPM 바 끝 (100rpm 칸)
    public static final int SHIFT_RPM = 6000;        // 시프트 알림 시작
    public static final int REDLINE_RPM = 6500;      // 레드존 경고 (임시값: 실차 레드존 확인 후 수정)
    /** 무선 지연 보정: RPM 상승 속도 × 이 시간만큼 미리 경고 (ms) */
    public static final int REDLINE_LEAD_MS = 80;

    // ---- 레브매칭 등급 (rpm 오차 절대값) ----
    public static final int GRADE_A = 100;
    public static final int GRADE_B = 250;
    public static final int GRADE_C = 500;
    public static final int SWING_MS = 400;              // 판정 = 접점 뒤 이 시간 동안 rpm 튄 폭 (A ±100 / B ±250 / C ±500)
    public static final long SLEEP_AFTER_ENGINE_OFF_MS = 60_000;   // 충전 중인데 rpm 0(엔진 꺼짐)이 이만큼이면 절전
    /** 클러치 연결 후 몇 ms 뒤 RPM을 '실제 목표'로 볼지 */
    public static final int SETTLE_MS = 300;
    /** 연결 후 rpm/속도 비가 이 배수 이상 커지면 다운시프트로 판정 */
    public static final float DOWNSHIFT_RATIO = 1.12f;

    // ---- 기어 판정: 1000rpm당 속도(km/h), 1~6단 ----
    // 레브매치 페이지의 AD 스포츠 기어비(3.308/1.962/1.294/0.976/0.778/0.633, 종감속 4.467, 225/40R18)로 계산한 값.
    // 실차에서 각 단 일정 속도로 달리며 화면 디버그 값(km/h per 1000rpm)과 비교해 보정할 것.
    public static final float[] KMH_PER_1000 = {7.88f, 13.29f, 20.16f, 26.72f, 33.53f, 41.20f};
    public static final float GEAR_TOLERANCE = 0.15f; // 가장 가까운 단과 ±15% 안이면 그 단 (단 사이 간격 20%+)
    /** 같은 단(또는 중립) 판정이 이 시간 동안 유지돼야 화면 기어 표시를 바꿈 (ms) */
    public static final int GEAR_HOLD_MS = 400;
    /** 이 rpm 아래 + 액셀 안 밟음 = 공회전 (냉간 시 공회전이 높으면 올릴 것) */

    // ---- CAN 신호 해석 ----
    /** EMS12 CLU_ACK 비트가 1일 때 클러치를 밟은 상태인지 (실차 확인 후 뒤집을 수 있음) */
    public static final boolean CLUTCH_BIT_MEANS_PRESSED = true;
    public static final float BRAKE_FULL_BAR = 100f;  // 브레이크 바가 꽉 차는 유압
    public static final float AMBIENT_HPA = 1013f;    // 부스트 = 흡기압 - 대기압 (EMS19 단위 확인 필요)

    // ---- BLE (동글 펌웨어와 맞출 값) ----
    public static final String BLE_NAME = "AVANTE-CAN";
    public static final String BLE_SERVICE = "a0c4e5f0-6a1d-4b8e-9f3a-1c2d3e4f5a60";
    public static final String BLE_CHAR_FRAMES = "a0c4e5f1-6a1d-4b8e-9f3a-1c2d3e4f5a60";
    /** CAN 진단: 앱이 1/0을 써서 켜고 끔, 동글이 전체 ID 요약을 알림으로 보냄 */
    public static final String BLE_CHAR_DIAG = "a0c4e5f2-6a1d-4b8e-9f3a-1c2d3e4f5a60";
    /** 신호가 이 시간 이상 안 오면 '신호 없음' 표시 */
    public static final int STALE_MS = 200;

    // ---- 앱 자동 업데이트 (GitHub Releases) ----
    /** 최신 릴리스 파일 주소. version.json, avante-gauge.apk 두 개를 올림 */
    public static final String UPDATE_BASE = "https://github.com/hmnyarui2/elantra-ad-digital-dashboard/releases/latest/download/";
    /** 도로망 지도 (단속카메라 맵매칭): 고정 릴리스 'roads' (./build.sh roads-release) */
    public static final String MAP_BASE = "https://github.com/hmnyarui2/elantra-ad-digital-dashboard/releases/download/roads/";
    /** 인터넷 연결돼 있을 때 확인 주기 */
    public static final long UPDATE_INTERVAL_MS = 10 * 60 * 1000L;

    // ---- 타일 경고 ----
    public static final float COOLANT_WARN_C = 105f;
    public static final float IAT_WARN_C = 55f;
    /** 공기압이 이 아래면 해당 바퀴 노랑 (단위 psi일 때만) */
    public static final int TPMS_LOW_PSI = 30;

    // ---- 예열 (이 차는 유온이 안 나와서 수온 기준, 수온이 유온보다 빨리 오르니 보수적으로) ----
    public static final float WARM_COLD_C = 50f;   // 미만: 냉간
    public static final float WARM_MID_C = 70f;    // 미만: 예열 중
    public static final float WARM_DONE_C = 80f;   // 이상: 예열 완료
    public static final int LIMIT_COLD = 3500, LIMIT_MID = 4500, LIMIT_NEAR = 5500;
    // ---- 시동 점검 (시동 후 30초) ----
    public static final long CHECK_MS = 30_000L;
    public static final float BATT_LOW_V = 12.0f;  // 시동 걸린 상태(충전 중)인데 이보다 낮으면 이상
    public static final int CHECK_MIN_FPS = 50;

    // ---- RPM 바 단 위치 표시 ----
    public static final int GEAR_LIMIT_MARGIN = 300;     // 경고 rpm보다 이만큼 낮아야 "넣을 수 있는 단"
    public static final float GEAR_MARK_MIN_RPM = 1000f; // 이 아래 단은 안 보임 (공회전 근처, 넣으면 덜덜거림)
    public static final float GEAR_MARK_FADE_OUT_RPM = 300f;  // 한계(경고-300)보다 이만큼 아래부터 단 표시가 서서히 사라짐
    public static final float RPM_SEG_HYST = 25f;             // RPM 바 칸 켜짐/꺼짐 여유 (끝 칸 깜빡임 방지)
    public static final float GEAR_MARK_FADE_RPM = 1200f;// 여기서부터 흐려지기 시작
    public static final float ECO_MIN_RPM = 1500f;       // 연비 단: 이 rpm 이상인 가장 높은 단 (최대 토크 시작점)

    // ---- 동글 펌웨어 호환 ----
    // 이 앱이 요구하는 동글 펌웨어 = "앱 X 이상용"으로 빌드된 것 (주*1000000+기능*1000+패치, 0 = 요구 없음)
    // 앱↔동글 통신 방식이 바뀌는 업데이트 때만 올림. 예: 1.3.0 → 1_003_000
    public static final int MIN_DONGLE_FOR_APP = 0;

    // ---- 시프트 판정: 완전 연결 / 접점 ----
    public static final float LOCK_TOLERANCE = 0.04f;    // 연결 판정: 비율이 단과 ±4% 안 (기어 표시는 ±15%)
    public static final int LOCK_STABLE_MS = 300;        // 업·같은 단: 이만큼 계속 맞고 비율이 1.5% 안에서 안정해야 연결
    public static final int LOCK_STABLE_DOWN_MS = 100;   // 다운: 0.1초면 연결 (연속 다운 잡기)
    public static final float LOCK_IDLE_MARGIN = 300f;   // 공회전 + 이 값 아래 + 액셀 0이면 중립으로 보고 연결 아님
    public static final float IDLE_WARM_GUESS = 750f;    // 공회전 못 쟀을 때 추정: 수온 70°C 이상 (실측 예열 후 680~710)
    public static final float IDLE_COLD_GUESS = 1100f;   //                         수온 70°C 미만
    public static final float IDLE_BAND_RPM = 120f;      // 공회전 ±이 범위면 "공회전에 붙어 있음" (기어 표시 중립 판단)
    public static final float NEUTRAL_MIN_DSPD = 0.5f;   // 중립 판단: 1.5초 사이 속도가 이만큼(km/h) 넘게 변해야 (저속 크리핑 센서 흔들림 무시)
    public static final int NEUTRAL_NOMATCH_MS = 1000;   // 중립 판단: 어느 단과도 안 맞는 게 이만큼 계속돼야 (말타기 출렁임 무시)
    // 주행 중 N: 판정되면 클러치 밟을 때까지 고정
    public static final int N_DECAY_STEPS = 4;           // rpm 혼자 떨어짐: 0.1초 기록 4칸(0.4초) 동안 계속 내려가고
    public static final float N_DECAY_RPM = 200f;        //   이만큼 넘게 떨어졌는데
    public static final float N_DECAY_SPD_FRAC = 0.33f;  //   속도 변화는 rpm 변화의 이 비율 미만 (기어 물린 감속은 둘이 같이 변함)
    public static final int N_DRIFT_STEPS = 10;          // 비율 흐름: 10칸(1초) 동안 액셀 0, rpm 아래 값 미만,
    public static final float N_DRIFT_MAX_RPM = 1300f;   //   (N 감속 때 rpm이 800~1200에 머무는 구간)
    public static final float N_DRIFT = 0.04f;           //   비율이 한 방향으로만 변하며 합이 4% 넘음 (기어 물리면 비율 고정)
    public static final float N_ESC_THROTTLE = 5f;       // N 고정 풀림: 액셀 이 % 넘고
    public static final float N_ESC_MARGIN = 300f;       //   rpm > 공회전 + 이 값이고
    public static final float N_ESC_DRIFT = 0.01f;       //   비율이 한 단과 ±4% 안, 0.5초 동안 1% 안에서 안정한 게
    public static final int N_ESC_MS = 500;              //   이만큼 계속될 때 (N에서 액셀 밟으면 rpm만 올라 비율이 못 버팀)
    public static final float FRESH_GEAR_MIN_RPM = 1100f; // 클러치 뗀 직후 액셀 0이면 3단 이상은 이 rpm 넘어야 표시
                                                           // (N으로 굴러갈 때 rpm 820~860이 속도와 같이 떨어져 5단처럼 보인 적 있음)

    // ---- 주행 2: G 원 ----
    public static final float G_EMA = 0.2f;              // G 평활 (센서 튐·노면 요철 줄임)
    public static final int G_TRAIL_MS = 50;             // 궤적 점 간격 (40점 = 2초)
    public static final int G_ENV_BINS = 36;             // 방향별 최고 G 외곽선: 10° 칸
    public static final float G_MAX = 1.2f;              // 원 바깥 = 이 G
    public static final float G_PEAK_MIN_KMH = 5f;       // 이 속도 아래에선 최고값에 안 넣음 (정차 흔들림)
    public static final float UP_FAST_THROTTLE = 5f;     // 업시프트 빠른 판정: 액셀이 이 % 넘을 때만
    public static final int UP_FAST_EXTRA_MS = 150;      // 0.1초 연결 확인 후 이만큼 더 기다렸다 판정 (접점 데이터 확보)

    // ---- 접점 찾기 (자유 감소 직선에서 벗어나는 지점) ----
    public static final int BITE_FIT_MS = 200;        // 직전 이만큼을 직선으로 맞춤
    public static final float BITE_DEV_RPM = 45f;     // 직선에서 이만큼 넘게 벗어나면
    public static final int BITE_DEV_COUNT = 3;       // 연속 이 개수면 붙은 것
    public static final int BITE_PRE_MS = 250;        // 클러치 뗌 이만큼 전부터
    public static final int BITE_POST_MS = 500;       // 뗌 이만큼 뒤까지 찾음
    public static final int BITE_FALLBACK_MS = 30;    // 못 찾으면 뗌 이만큼 전을 접점으로
}
