package kr.hmnya.gauge;

import java.util.Random;

/**
 * 동글 없이 앱을 시험하는 가짜 주행. 실제 CAN 프레임 바이트를 만들어 디코더에 넣음
 * (디코더까지 같이 시험됨). 가속 → 시프트업(가끔 레드존) → 감속하며 힐앤토 다운시프트 반복.
 */
public final class DemoSource implements Runnable {
    private final CanDecoder dec;
    private volatile boolean running;
    private Thread thread;
    private final Random rnd = new Random();

    // 가상 차량
    private float speed = 0;     // km/h
    private int gear = 1;
    private float rpm = 800;
    private boolean clutch = false;
    private float throttle = 0, brakeBar = 0, latG = 0;
    private float coolant = 88, oil = 95;
    private long phaseStart;
    private int phase = 0;       // 0 가속, 1 업시프트 중, 2 감속, 3 다운시프트 중
    private float blipTarget;

    public DemoSource(CanDecoder dec) { this.dec = dec; }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this, "demo");
        thread.start();
    }

    public void stop() { running = false; }

    @Override
    public void run() {
        long t0 = System.currentTimeMillis();
        phaseStart = t0;
        int tick = 0;
        byte[] f = new byte[8];
        while (running) {
            long now = System.currentTimeMillis();
            step(now, 0.01f);
            enc316(f); dec.onFrame(0x316, f, 0, now);
            enc329(f); dec.onFrame(0x329, f, 0, now);
            if (tick % 2 == 0) { enc220(f); dec.onFrame(0x220, f, 0, now); }
            if (tick % 10 == 0) { enc492(f); dec.onFrame(0x492, f, 0, now); }
            tick++;
            try { Thread.sleep(10); } catch (InterruptedException e) { return; }
        }
    }

    private float engaged(int g) { return speed / Config.KMH_PER_1000[g - 1] * 1000f; }

    private void step(long now, float dt) {
        long inPhase = now - phaseStart;
        latG = (float) Math.sin(now / 1700.0) * 0.35f;
        switch (phase) {
            case 0: // 가속
                throttle = 85; brakeBar = 0; clutch = false;
                speed += (gear <= 2 ? 14f : 7f - gear) * dt * 3.6f / 3.6f;
                rpm = Math.max(900, engaged(gear));
                int shiftAt = rnd.nextInt(10) == 0 ? 6700 : 6150;
                if (rpm >= shiftAt) {
                    if (gear < 3) { phase = 1; phaseStart = now; }
                    else { phase = 2; phaseStart = now; }
                }
                break;
            case 1: // 업시프트
                clutch = true; throttle = 0;
                rpm = Math.max(1500, rpm - 3500 * dt);
                if (inPhase > 350) { gear++; clutch = false; phase = 0; phaseStart = now; }
                break;
            case 2: // 감속
                throttle = 0; clutch = false;
                brakeBar = 45 + 15 * (float) Math.sin(inPhase / 300.0);
                speed -= 28f * dt;
                rpm = Math.max(900, engaged(gear));
                if (gear > 2 && rpm < 3000 && inPhase > 400) {
                    phase = 3; phaseStart = now;
                    float need = speed / Config.KMH_PER_1000[gear - 2] * 1000f;
                    blipTarget = need + (rnd.nextFloat() * 2 - 1) * 450f;
                }
                if (speed < 25) { phase = 0; gear = 1; phaseStart = now; }
                break;
            case 3: // 힐앤토 다운시프트
                clutch = inPhase < 450;
                brakeBar = 40;
                speed -= 20f * dt;
                if (clutch) {
                    throttle = inPhase < 250 ? 45 : 5;
                    rpm += (blipTarget - rpm) * Math.min(1f, dt * 12f);
                } else {
                    if (gear > 2 && inPhase < 470) gear--;
                    float eng = engaged(gear);
                    rpm += (eng - rpm) * Math.min(1f, dt * 15f);
                    throttle = 0;
                    if (inPhase > 900) { phase = 2; phaseStart = now; }
                }
                break;
        }
        if (speed < 0) speed = 0;
        coolant += (92 - coolant) * 0.001f;
        oil += (104 - oil) * 0.0005f;
    }

    private static void put(byte[] d, int start, int len, long v) {
        long raw = 0;
        for (int i = 7; i >= 0; i--) raw = (raw << 8) | (d[i] & 0xFF);
        long mask = ((1L << len) - 1) << start;
        raw = (raw & ~mask) | ((v << start) & mask);
        for (int i = 0; i < 8; i++) { d[i] = (byte) (raw & 0xFF); raw >>>= 8; }
    }

    private static void clear(byte[] d) { for (int i = 0; i < 8; i++) d[i] = 0; }

    private void enc316(byte[] d) {
        clear(d);
        put(d, 16, 16, Math.round(rpm / 0.25f));
        put(d, 48, 8, Math.round(speed));
    }

    private void enc329(byte[] d) {
        clear(d);
        put(d, 8, 8, Math.round((coolant + 48f) / 0.75f));
        put(d, 31, 1, (clutch == Config.CLUTCH_BIT_MEANS_PRESSED) ? 1 : 0);
        put(d, 32, 2, brakeBar > 2 ? 1 : 0);
        put(d, 48, 8, Math.round(throttle / 0.3906f));
    }

    private void enc220(byte[] d) {
        clear(d);
        put(d, 0, 11, Math.round((latG * 9.81f + 10.23f) / 0.01f));
        float lon = brakeBar > 2 ? -brakeBar / 60f : (throttle > 0 ? 0.25f : 0f);
        put(d, 13, 11, Math.round((lon * 9.81f + 10.23f) / 0.01f));
        put(d, 26, 12, Math.round(brakeBar / 0.1f));
    }

    private void enc492(byte[] d) {
        clear(d);
        float boost = throttle > 50 ? Math.min(1.1f, (rpm - 1800) / 3000f) : -0.4f;
        put(d, 20, 12, Math.round((boost * 1000f + Config.AMBIENT_HPA) / 1.322f));
        put(d, 32, 8, Math.round((oil + 40f) / 0.75f));
    }
}
