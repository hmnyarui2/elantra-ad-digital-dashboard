package kr.hmnya.gauge;

/**
 * 현대 C-CAN 프레임 해석 (opendbc hyundai_2015_ccan.dbc 기준, 전부 little-endian).
 * 0x316 EMS11, 0x329 EMS12, 0x220 ESP12, 0x492 EMS19.
 */
public final class CanDecoder {
    public interface Listener { void onEngineUpdate(long nowMs); }

    private final VehicleState s;
    private boolean passPrev;
    private long passEdgeMs, passDownMs;
    private final Listener listener;
    private int frameCount;
    private long fpsWindowStart;

    public CanDecoder(VehicleState s, Listener listener) {
        this.s = s;
        this.listener = listener;
    }

    /** 비트 추출 (little-endian, DBC @1) */
    static long bits(byte[] d, int off, int start, int len) {
        long raw = 0;
        for (int i = 7; i >= 0; i--) raw = (raw << 8) | (d[off + i] & 0xFF);
        return (raw >>> start) & ((1L << len) - 1);
    }

    /** 프레임 하나 해석. data는 off부터 8바이트 */
    public void onFrame(int id, byte[] d, int off, long now) {
        if (id == 0x7FE) {   // 동글 정보 (차 CAN 프레임 아님, 1초마다)
            s.dongleFw = bits(d, off, 0, 48);
            return;
        }
        if (id == 0x7FD) {   // 동글 OTA 상태
            s.dongleOta = d[off] & 0xFF;
            s.dongleOtaProg = d[off + 1] & 0xFF;
            s.dongleMinApp = (d[off + 2] & 0xFF) * 1_000_000 + (d[off + 3] & 0xFF) * 1000 + (d[off + 4] & 0xFF);
            return;
        }
        s.lastFrameMs = now;
        frameCount++;
        if (now - fpsWindowStart >= 1000) {
            s.framesPerSec = frameCount;
            frameCount = 0;
            fpsWindowStart = now;
        }
        switch (id) {
            case 0x316: // EMS11
                s.rpm = bits(d, off, 16, 16) * 0.25f;
                s.rpmMs = now;
                s.speedKmh = bits(d, off, 48, 8);
                listener.onEngineUpdate(now);
                break;
            case 0x329: // EMS12
                s.coolantC = bits(d, off, 8, 8) * 0.75f - 48f;
                boolean bit = bits(d, off, 31, 1) == 1;
                s.clutch = Config.CLUTCH_BIT_MEANS_PRESSED == bit;
                s.brakeOn = bits(d, off, 32, 2) != 0;
                s.throttlePct = bits(d, off, 48, 8) * 0.3906f;
                listener.onEngineUpdate(now);
                break;
            case 0x220: // ESP12
                s.latG = (bits(d, off, 0, 11) * 0.01f - 10.23f) / 9.81f;
                s.longG = (bits(d, off, 13, 11) * 0.01f - 10.23f) / 9.81f;
                s.brakeBar = bits(d, off, 26, 12) * 0.1f;
                s.brakeValid = true;
                break;
            case 0x386: // WHL_SPD11 바퀴 속도 (앞 두 바퀴 평균 = 구동륜)
                float fl = bits(d, off, 0, 14) * 0.03125f;
                float fr = bits(d, off, 16, 14) * 0.03125f;
                s.wheelKmh = (fl + fr) / 2f;
                s.wheelMs = now;
                break;
            case 0x492: // EMS19
                float hpa = bits(d, off, 20, 12) * 1.322f;
                s.boostBar = (hpa - Config.AMBIENT_HPA) / 1000f;
                s.oilC = bits(d, off, 32, 8) * 0.75f - 40f;
                break;
            case 0x547: // EMS15 IntAirTemp
            case 0x2A0: // EMS5 IntAirTemp (i30 계열 DBC)
                s.iatC = bits(d, off, 16, 8) * 0.75f - 48f;
                break;
            case 0x545: // EMS14
                s.mil = bits(d, off, 1, 1) == 1;
                s.battV = bits(d, off, 24, 8) * 0.1015625f;
                break;
            case 0x593: // TPMS11
                s.tpmsWarn = bits(d, off, 0, 2) != 0;
                s.tpmsUnit = (int) bits(d, off, 11, 2);
                for (int k = 0; k < 4; k++) s.tpms[k] = (int) bits(d, off, 16 + 8 * k, 8);
                s.tpmsMs = now;
                break;
            case 0x541: // CGW1: 바이트6 = 0x40 이면 후진 (실차 확인: 평소 00, R 40)
                s.reverse = (d[off + 6] & 0x40) != 0;
                // 방향지시등 (opendbc CGW1: TurnSigLh 19|2, HazardSw 33|2, TurnSigRh 62|2, 리틀엔디언) — 실차 확인 전
                if (((d[off + 2] >> 3) & 3) != 0) s.turnLMs = now;
                if (((d[off + 7] >> 6) & 3) != 0) s.turnRMs = now;
                if (((d[off + 4] >> 1) & 3) != 0) s.hazardMs = now;
                s.turnLamp(((d[off + 2] >> 3) & 3) != 0 || ((d[off + 7] >> 6) & 3) != 0 || ((d[off + 4] >> 1) & 3) != 0, now);
                // 패싱 스위치 (opendbc CGW1 CF_Gway_PassingSW 51|1) — 실차 확인 전. 1.5초 안에 두 번 → '이 방향 아님'
                // 한 번 누름 = 0.06~1초 눌렀다 뗌 (계속 바뀌는 다른 비트면 안 걸리게)
                boolean pass = ((d[off + 6] >> 3) & 1) != 0;
                if (pass && !passPrev) passDownMs = now;
                if (!pass && passPrev) {
                    long held = now - passDownMs;
                    if (held >= 60 && held <= 1000) {
                        if (now - passEdgeMs < 1500) { s.passDoubleMs = now; passEdgeMs = 0; }
                        else passEdgeMs = now;
                    }
                }
                passPrev = pass;
                listener.onEngineUpdate(now);
                break;
            default:
                break;
        }
    }

    /** BLE 패킷: [id lo][id hi][dlc][d0..d7] × N (11바이트 단위) */
    public void onPacket(byte[] p, long now) {
        for (int i = 0; i + 11 <= p.length; i += 11) {
            int id = (p[i] & 0xFF) | ((p[i + 1] & 0xFF) << 8);
            onFrame(id, p, i + 3, now);
        }
    }
}
