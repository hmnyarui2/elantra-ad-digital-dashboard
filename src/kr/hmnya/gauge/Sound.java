package kr.hmnya.gauge;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/** 미리 합성해 둔 효과음. 파일을 읽지 않으니 즉시 재생됨. */
public final class Sound {
    private static final int SR = 44100;

    private final AudioTrack shift, redline, gA, gB, gC, gD, boot, warm, alert, block, cam;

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
        cam = make(seq(new float[][]{{1568, 90}, {0, 50}, {1568, 90}}, 0.6f, false));   // 띵띵: 단속카메라 앞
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
