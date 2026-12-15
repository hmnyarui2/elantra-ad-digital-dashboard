package kr.hmnya.gauge;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * PC 시뮬레이터 입력. 폰이 127.0.0.1:9000에서 기다리고,
 * PC는 `adb forward tcp:9000 tcp:9000`으로 붙어서 BLE와 같은 11바이트 프레임을 보냄.
 */
public final class TcpSource implements Runnable {
    public static final int PORT = 9000;

    private final CanDecoder dec;
    private volatile boolean running;
    private volatile ServerSocket server;
    private volatile Socket client;
    public volatile String status = "꺼짐";

    public TcpSource(CanDecoder dec) { this.dec = dec; }

    public void start() {
        if (running) return;
        running = true;
        new Thread(this, "pc-sim").start();
    }

    public void stop() {
        running = false;
        try { if (client != null) client.close(); } catch (Exception ignored) {}
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        status = "꺼짐";
    }

    @Override
    public void run() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 1);
            server = ss;
        } catch (Exception e) {
            status = "포트 열기 실패";
            running = false;
            return;
        }
        byte[] frame = new byte[11];
        while (running) {
            status = "PC 기다리는 중";
            try {
                client = server.accept();
                client.setTcpNoDelay(true);
                status = "연결됨";
                InputStream in = client.getInputStream();
                int got = 0;
                while (running) {
                    int n = in.read(frame, got, 11 - got);
                    if (n < 0) break;
                    got += n;
                    if (got == 11) {
                        int id = (frame[0] & 0xFF) | ((frame[1] & 0xFF) << 8);
                        dec.onFrame(id, frame, 3, System.currentTimeMillis());
                        got = 0;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { if (client != null) client.close(); } catch (Exception ignored) {}
            }
        }
        try { server.close(); } catch (Exception ignored) {}
    }
}
