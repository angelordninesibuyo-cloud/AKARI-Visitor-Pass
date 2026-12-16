package com.akari.visitorpass;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local bridge: nakikinig sa 127.0.0.1 at ipinapasa ang raw TCP traffic papunta sa server.
 *
 * Bakit: Itinuturing ng WebView na "insecure" ang http://192.168.x.x, kaya bawal ang camera
 * (getUserMedia). Ang http://127.0.0.1 ay itinuturing na secure, kaya gumagana ang camera
 * kapag dito dumaan ang page, at hindi na kailangang mag-HTTPS sa server.
 */
final class LocalBridge {

    static final int PREFERRED_PORT = 8765;

    private final String targetHost;
    private final int targetPort;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private ServerSocket server;
    private volatile boolean running;

    LocalBridge(String targetHost, int targetPort) {
        this.targetHost = targetHost;
        this.targetPort = targetPort;
    }

    String getTargetHost() { return targetHost; }
    int getTargetPort() { return targetPort; }

    /** Sisimulan ang bridge at ibabalik ang local port. */
    int start() throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        try {
            // Fixed port para hindi mawala ang login/cookies sa bawat bukas ng app
            s.bind(new InetSocketAddress(loopback, PREFERRED_PORT));
        } catch (IOException busy) {
            s.close();
            s = new ServerSocket(0, 50, loopback);
        }
        server = s;
        running = true;
        pool.execute(this::acceptLoop);
        return server.getLocalPort();
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = server.accept();
                pool.execute(() -> handle(client));
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    private void handle(Socket client) {
        Socket upstream = new Socket();
        try {
            client.setTcpNoDelay(true);
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress(targetHost, targetPort), 5000);

            Thread up = new Thread(() -> pipe(client, upstream), "bridge-up");
            up.start();
            pipe(upstream, client);
            up.join(30_000);
        } catch (Exception ignored) {
            // Offline ang server: isasara ang koneksyon, at ipapakita ng app ang offline screen
        } finally {
            closeQuietly(client);
            closeQuietly(upstream);
        }
    }

    private static void pipe(Socket from, Socket to) {
        byte[] buf = new byte[16 * 1024];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try {
                if (!to.isClosed()) to.shutdownOutput();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
