package com.agy.core;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Loopback TLS-terminating proxy between the WebView/probe and the core.
 *
 * Core 2.42+ generates a fresh self-signed ECDSA certificate on every start
 * (CN=localhost, random fingerprint). Cores up to 2.41 presented a fixed
 * bundled certificate, which the app pins in CoreReadyProbe and trusts via
 * network_security_config; with a per-start random certificate the probe
 * can never pass and WebView RPC fetches fail TLS validation, leaving the
 * splash screen up forever.
 *
 * This proxy listens on the public https port presenting the app's own
 * fixed loopback certificate (res/raw/agy_core_cert.pem, trusted by the
 * network security config and pinned by the probe), and forwards the
 * decrypted byte stream to the core's internal port over TLS with a
 * trust-all manager (the core is a same-UID loopback process whose
 * identity is established by the CSRF token in its responses). After the
 * two handshakes it is a plain bidirectional pipe, so HTTP/1.1,
 * chunked streaming and WebSocket upgrades all pass through unchanged.
 */
public final class CoreTlsProxy {

    private static final String TAG = "CoreTlsProxy";

    private static CoreTlsProxy instance;

    private final int listenPort;
    private final int upstreamPort;
    private final SSLContext serverContext;
    private final SSLContext clientContext;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "CoreTlsProxyConn");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running;
    private SSLServerSocket serverSocket;

    private CoreTlsProxy(Context context, int listenPort, int upstreamPort) throws Exception {
        this.listenPort = listenPort;
        this.upstreamPort = upstreamPort;
        this.serverContext = buildServerContext(context);
        this.clientContext = buildClientContext();
    }

    /** Starts (or keeps) the singleton proxy. Safe to call repeatedly. */
    public static synchronized void ensureStarted(Context context, int listenPort, int upstreamPort) {
        if (instance != null && instance.listenPort == listenPort
                && instance.upstreamPort == upstreamPort && instance.running) {
            return;
        }
        if (instance != null) {
            instance.stop();
            instance = null;
        }
        try {
            CoreTlsProxy proxy = new CoreTlsProxy(context, listenPort, upstreamPort);
            proxy.start();
            instance = proxy;
        } catch (Exception e) {
            // Fail open to the old behaviour: the core still serves its own
            // port and the ready probe reports the real error.
            Log.e(TAG, "TLS proxy failed to start on " + listenPort + " -> " + upstreamPort, e);
        }
    }

    private void start() throws Exception {
        serverSocket = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort), 50);
        running = true;
        Thread accept = new Thread(this::acceptLoop, "CoreTlsProxyAccept");
        accept.setDaemon(true);
        accept.start();
        Log.i(TAG, "listening on 127.0.0.1:" + listenPort + " -> core 127.0.0.1:" + upstreamPort);
    }

    private void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Exception ignored) {
        }
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                pool.submit(() -> handle(client));
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "accept failed", e);
                }
            }
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            // Connect upstream first (retrying briefly while the core is
            // still booting) so a dead core fails the client fast instead
            // of after a TLS handshake.
            upstream = connectUpstream();
            if (upstream == null) {
                client.close();
                return;
            }
            upstream.setTcpNoDelay(true);
            final Socket up = upstream;
            Thread a = new Thread(() -> pipe(client, up), "CoreTlsProxyUp");
            Thread b = new Thread(() -> pipe(up, client), "CoreTlsProxyDown");
            a.setDaemon(true);
            b.setDaemon(true);
            a.start();
            b.start();
            a.join();
            b.join();
        } catch (Exception e) {
            Log.w(TAG, "connection failed", e);
        } finally {
            closeQuietly(client);
            closeQuietly(upstream);
        }
    }

    private Socket connectUpstream() {
        long deadline = System.currentTimeMillis() + 1500;
        while (true) {
            try {
                SSLSocket s = (SSLSocket) clientContext.getSocketFactory()
                        .createSocket();
                s.connect(new InetSocketAddress("127.0.0.1", upstreamPort), 1000);
                s.startHandshake();
                return s;
            } catch (Exception e) {
                if (System.currentTimeMillis() >= deadline) {
                    return null;
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    private static void pipe(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Exception ignored) {
            // Either side closing ends the pipe; the sibling thread ends
            // when its socket is closed below.
        } finally {
            try {
                to.shutdownOutput();
            } catch (Exception ignored) {
            }
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static SSLContext buildServerContext(Context context) throws Exception {
        int certId = context.getResources().getIdentifier(
                "agy_core_cert", "raw", context.getPackageName());
        int keyId = context.getResources().getIdentifier(
                "agy_core_key", "raw", context.getPackageName());
        X509Certificate cert;
        try (InputStream in = context.getResources().openRawResource(certId)) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        }
        String keyPem;
        try (InputStream in = context.getResources().openRawResource(keyId)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            keyPem = bos.toString("UTF-8");
        }
        String b64 = keyPem.replaceAll("-----BEGIN PRIVATE KEY-----", "")
                .replaceAll("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        byte[] keyBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
        java.security.PrivateKey key = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(keyBytes));

        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("core", key, new char[0], new java.security.cert.Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
        return ctx;
    }

    private static SSLContext buildClientContext() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, new SecureRandom());
        return ctx;
    }
}
