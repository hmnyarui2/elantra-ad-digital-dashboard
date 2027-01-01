package kr.hmnya.gauge;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/** 미리 합성해 둔 효과음. 파일을 읽지 않으니 즉시 재생됨. */
public final class Sound {
    private static final int SR = 44100;

    private final AudioTrack shift, redline, gA, gB, gC, gD, boot, warm, alert, block, cam, leave, over, turnOn, turnOff;

    public Sound() {
        shift = make(seq(new float[][]{{3000, 70}}, 0.55f, false));
        redline = make(seq(new float[][]{{2300, 55}, {3100, 55}}, 0.9f, true));
        gA = make(seq(new float[][]{{1800, 140}}, 0.7f, false));
        gB = make(seq(new float[][]{{1500, 100}, {0, 60}, {1500, 100}}, 0.7f, false));
        gC = make(seq(new float[][]{{1200, 90}, {0, 50}, {1200, 90}, {0, 50}, {1200, 90}}, 0.7f, false));
        gD = make(seq(new float[][]{{320, 600}}, 0.8f, true));
        boot = make(seq(new float[][]{{660, 110}, {0, 30}, {880, 110}, {0, 30}, {1320, 220}}, 0.6f, false));
        warm = make(seq(new float[][]{{1047, 120}, {1319, 120}, {1568, 260}}, 0.6f, false));   // 도-미-솔
        block = make(seq(new float[][]{{392, 110}, {0, 60}, {392, 110}, {0, 60}, {392, 110}}, 0.9f, true));   // 낮은음 3번: 아랫단 불가
        cam = make(bells(new double[][]{{3135.96, 0, 0.45, 8}}));   // 킨 (G7): 단속카메라 잡음
        leave = make(bells(new double[][]{{2093.0, 0, 0.45, 8}, {3135.96, 0.15, 0.45, 8}, {4186.01, 0.30, 0.55, 7}}));   // C7-G7-C8: 알림 끝
        over = make(bells(new double[][]{{2489.02, 0, 0.45, 8}, {2217.46, 0.36, 0.6, 6.5}}));   // 킨콘 (D#7 → C#7): 제한속도 넘는 동안 반복
        turnOn = make(drop(1760.0));     // 깜빡이 켜짐: A6 물방울 '똑'
        turnOff = make(drop(1479.98));   // 깜빡이 꺼짐: F#6
        alert = make(seq(new float[][]{{880, 180}, {0, 80}, {660, 260}}, 0.8f, true));
    }

    public void shift() { play(shift); }
    public void redline() { play(redline); }
    public void boot() { play(boot); }
    /** 예열 완료 */
    public void warm() { play(warm); }
    /** 시동 점검에서 이상 발견 */
    public void alert() { play(alert); }
    /** 단속카메라 알림 시작 */
    public void cam() { play(cam); }
    /** 단속카메라 알림 끝 (지나감 / 경로에서 사라짐) */
    public void camLeave() { play(leave); }
    /** 제한속도 초과 차임 (DriveLogic이 1.15초마다) */
    public void overspeed() { play(over); }
    /** 방향지시등 깜빡임 (켜짐 / 꺼짐) */
    public void turnOn() { play(turnOn); }
    public void turnOff() { play(turnOff); }
    /** 바로 아랫단으로 내리면 과회전 */
    public void block() { play(block); }
    public void grade(char g) {
        switch (g) {
            case 'A': play(gA); break;
            case 'B': play(gB); break;
            case 'C': play(gC); break;
            default: play(gD); break;
        }
    }

    private static void play(AudioTrack t) {
        try {
            t.stop();
            t.reloadStaticData();
            t.play();
        } catch (IllegalStateException ignored) {
        }
    }

    /** 물방울 '똑': 0.7배 음에서 4ms 만에 목표음으로 올라가고, 35ms에서 끊김 (울림 없음) */
    private static short[] drop(double f1) {
        int n = (int) (SR * 0.035), fade = (int) (SR * 0.004);
        short[] out = new short[n];
        double ph = 0;
        for (int i = 0; i < n; i++) {
            double t = i / (double) SR;
            double f = f1 + (f1 * 0.7 - f1) * Math.exp(-t / 0.004);
            ph += 2 * Math.PI * f / SR;
            double env = (1 - Math.exp(-t / 0.0004)) * Math.exp(-t * 25);
            if (i >= n - fade) env *= (n - i) / (double) fade;
            out[i] = (short) (Math.sin(ph) * env * 0.35 * 32767);
        }
        return out;
    }

    /** 기계식 차임: 금속 막대들 {주파수Hz, 시작초, 길이초, 감쇠} (배음비 1, 2.756, 5.404) */
    private static short[] bells(double[][] notes) {
        int total = 0;
        for (double[] b : notes) total = Math.max(total, (int) (SR * (b[1] + b[2])));
        float[] mix = new float[total];
        for (int i = 0; i < notes.length; i++) {
            double[] b = notes[i];
            bar(mix, (int) (SR * b[1]), (int) (SR * b[2]), b[0], b[3], i + 1);
        }
        float peak = 0;
        for (float v : mix) peak = Math.max(peak, Math.abs(v));
        short[] out = new short[mix.length];
        for (int i = 0; i < mix.length; i++) out[i] = (short) (mix[i] / peak * 0.36f * 32767);   // 벨은 배음이 많아 크게 들림 → 40%
        return out;
    }

    private static void bar(float[] mix, int at, int n, double f, double decay, long seed) {
        java.util.Random rnd = new java.util.Random(seed);
        int atk = SR / 500, click = (int) (SR * 0.006), end = SR / 50;
        for (int i = 0; i < n; i++) {
            double t = i / (double) SR;
            double v = Math.sin(2 * Math.PI * f * t) * Math.exp(-decay * t)
                    + 0.45 * Math.sin(2 * Math.PI * f * 2.756 * t) * Math.exp(-decay * 2.2 * t)
                    + 0.18 * Math.sin(2 * Math.PI * f * 5.404 * t) * Math.exp(-decay * 4 * t);
            if (i < atk) v *= i / (double) atk;
            if (i < click) v += rnd.nextGaussian() * 0.25 * (1 - i / (double) click);   // 망치가 때리는 딸깍
            if (i > n - end) v *= (n - i) / (double) end;
            mix[at + i] += (float) (v / 1.6);
        }
    }

    /** {주파수Hz(0=무음), 길이ms} 나열. square=true면 거친 사각파 */
    private static short[] seq(float[][] notes, float vol, boolean square) {
        int total = 0;
        for (float[] n : notes) total += (int) (SR * n[1] / 1000f);
        short[] out = new short[total];
        int p = 0;
        for (float[] n : notes) {
            int len = (int) (SR * n[1] / 1000f);
            int fade = Math.min(len / 6, SR / 400);
            for (int i = 0; i < len; i++) {
                double v = 0;
                if (n[0] > 0) {
                    double ph = 2 * Math.PI * n[0] * i / SR;
                    v = square ? Math.signum(Math.sin(ph)) * 0.6 : Math.sin(ph);
                    double env = 1;
                    if (i < fade) env = i / (double) fade;
                    else if (i > len - fade) env = (len - i) / (double) fade;
                    v *= env;
                }
                out[p++] = (short) (v * vol * 32767);
            }
        }
        return out;
    }

    private static AudioTrack make(short[] pcm) {
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(pcm.length * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build();
        t.write(pcm, 0, pcm.length);
        return t;
    }
}
