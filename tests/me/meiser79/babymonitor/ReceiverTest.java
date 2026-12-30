// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A kiosk listening to another one's plugin, against a real server on loopback. */
public final class ReceiverTest {
    static final class Sink implements Receiver.Sink {
        final List<byte[]> played = Collections.synchronizedList(new ArrayList<>());
        public void play(byte[] pcm) { played.add(pcm); }
        public void changed() {}
        public void log(String message) {}
    }

    /** Passes one connection through to the server, until it is cut without a goodbye. */
    static final class Proxy {
        final java.net.ServerSocket listen;
        final List<java.net.Socket> sockets = Collections.synchronizedList(new ArrayList<>());

        Proxy(int target) throws java.io.IOException {
            listen = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                try {
                    java.net.Socket a = listen.accept();
                    java.net.Socket b = new java.net.Socket("127.0.0.1", target);
                    sockets.add(a);
                    sockets.add(b);
                    pump(a, b);
                    pump(b, a);
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();
        }

        int port() { return listen.getLocalPort(); }

        static void pump(java.net.Socket from, java.net.Socket to) {
            Thread t = new Thread(() -> {
                byte[] b = new byte[8192];
                try {
                    for (int n; (n = from.getInputStream().read(b)) > 0; ) to.getOutputStream().write(b, 0, n);
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();
        }

        void cut() throws Exception {
            listen.close();
            for (java.net.Socket s : sockets) s.close();
        }
    }

    /** A self-signed certificate from the keystore tools/test.py makes, as a kiosk's would be. */
    private static javax.net.ssl.SSLServerSocketFactory tls() throws Exception {
        java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
        char[] pass = "changeit".toCharArray();
        try (java.io.InputStream in = new java.io.FileInputStream(System.getProperty("babymonitor.keystore"))) {
            store.load(in, pass);
        }
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, pass);
        javax.net.ssl.SSLContext ssl = javax.net.ssl.SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        return ssl.getServerSocketFactory();
    }

    public static void main(String[] args) throws Exception {
        ServerTest.Room room = new ServerTest.Room();
        Server server = new Server(room, System::currentTimeMillis);
        server.start(0, true);
        int port = server.port();
        InetSocketAddress[] address = {new InetSocketAddress("127.0.0.1", port)};
        Sink sink = new Sink();
        Receiver receiver = new Receiver(sink, r -> "Kids".equals(r) ? address[0] : null, System::currentTimeMillis, 300, 50);

        // A wrong key is refused and never links.
        receiver.listen("Kids", "other", "kiosk:Living room");
        Thread.sleep(300);
        assert !receiver.linked() && room.listeners == 0;

        // With the room's key it links and is one listener; a quiet room sends nothing.
        receiver.listen("Kids", "secret", "kiosk:Living room");
        ServerTest.waitFor(() -> receiver.linked() && room.listeners == 1);
        for (int i = 0; i < 125; i++) server.feed(VoxGateTest.frame(-70));
        Thread.sleep(100);
        assert sink.played.isEmpty() && !receiver.gateOpen();

        // A sound opens the gate and plays, the second before it too.
        for (int i = 0; i < 3; i++) server.feed(VoxGateTest.frame(-25));
        ServerTest.waitFor(() -> receiver.gateOpen() && sink.played.size() >= 13);
        assert sink.played.get(0).length == 2560;

        // Talking back reaches the room, which plays it and sends nothing meanwhile.
        receiver.talk(true);
        ServerTest.waitFor(() -> room.talking);
        receiver.voice(VoxGateTest.frame(-20));
        ServerTest.waitFor(() -> room.talked.size() == 1);
        assert room.talked.get(0).length == 2560;
        int before = sink.played.size();
        server.feed(VoxGateTest.frame(-25));
        Thread.sleep(100);
        assert sink.played.size() == before;
        receiver.talk(false);
        ServerTest.waitFor(() -> !room.talking);

        // The room's microphone pausing sounds the alarm, until someone stops it.
        server.paused("muted");
        ServerTest.waitFor(() -> Receiver.MUTED.equals(receiver.alarm()));
        receiver.silence();
        assert receiver.alarm().isEmpty();
        server.paused(null);

        // The room's plugin stopping sounds the alarm at once.
        server.stop();
        ServerTest.waitFor(() -> !receiver.linked() && Receiver.STOPPED.equals(receiver.alarm()));
        receiver.silence();

        // It comes back by itself once the plugin runs again, on the port it now announces.
        server.start(0, true);
        address[0] = new InetSocketAddress("127.0.0.1", server.port());
        ServerTest.waitFor(() -> receiver.linked());
        assert receiver.alarm().isEmpty();

        // A link that breaks without the plugin closing it sounds after a while.
        Proxy proxy = new Proxy(server.port());
        address[0] = new InetSocketAddress("127.0.0.1", proxy.port());
        receiver.listen("", "", "");
        receiver.listen("Kids", "secret", "kiosk:Living room");
        ServerTest.waitFor(() -> receiver.linked());
        address[0] = null;
        proxy.cut();
        ServerTest.waitFor(() -> !receiver.linked());
        assert receiver.alarm().isEmpty();
        Thread.sleep(600);
        assert Receiver.LOST.equals(receiver.alarm()) : receiver.alarm();

        // The room moving, as a phone that left the home network for the relay, takes the link
        // there at once, before the old one would break.
        address[0] = new InetSocketAddress("127.0.0.1", server.port());
        receiver.silence();
        ServerTest.waitFor(() -> receiver.linked() && server.listenerCount() == 1);
        Server moved = new Server(room, System::currentTimeMillis);
        moved.start(0, true);
        address[0] = new InetSocketAddress("127.0.0.1", moved.port());
        receiver.roomsChanged();
        ServerTest.waitFor(() -> moved.listenerCount() == 1 && receiver.linked());
        ServerTest.waitFor(() -> server.listenerCount() == 0);
        assert receiver.alarm().isEmpty() : receiver.alarm();
        moved.stop();

        // Stopping leaves the room.
        receiver.listen("", "", "");
        assert receiver.room().isEmpty() && receiver.alarm().isEmpty() && !receiver.linked();

        // A room set to Encrypt takes only TLS: a plain listener never links, one with TLS hears it.
        server.start(0, true, tls());
        address[0] = new InetSocketAddress("127.0.0.1", server.port());
        receiver.listen("Kids", "secret", "kiosk:Living room");
        Thread.sleep(300);
        assert !receiver.linked();
        receiver.listen("", "", "");
        Sink secureSink = new Sink();
        Receiver secure = new Receiver(secureSink, new Receiver.Addresses() {
            @Override public InetSocketAddress of(String r) { return "Kids".equals(r) ? address[0] : null; }
            @Override public boolean tls(String r) { return true; }
        }, System::currentTimeMillis, 300, 50);
        secure.listen("Kids", "secret", "kiosk:Living room");
        ServerTest.waitFor(() -> secure.linked());
        for (int i = 0; i < 3; i++) server.feed(VoxGateTest.frame(-25));
        ServerTest.waitFor(() -> secure.gateOpen() && !secureSink.played.isEmpty());
        secure.listen("", "", "");

        // A room through the gateway's relay is asked for as G.722: it plays as PCM, and the voice
        // reaches the room as PCM too.
        server.start(0, true);
        address[0] = new InetSocketAddress("127.0.0.1", server.port());
        Sink farSink = new Sink();
        Receiver far = new Receiver(farSink, new Receiver.Addresses() {
            @Override public InetSocketAddress of(String r) { return "Kids".equals(r) ? address[0] : null; }
            @Override public boolean relayed(String r) { return true; }
        }, System::currentTimeMillis, 300, 50);
        far.listen("Kids", "secret", "kiosk:Living room");
        ServerTest.waitFor(() -> far.linked());
        for (int i = 0; i < 3; i++) server.feed(VoxGateTest.frame(-25));
        ServerTest.waitFor(() -> far.gateOpen() && !farSink.played.isEmpty());
        assert farSink.played.get(0).length == 2560 : farSink.played.get(0).length;
        room.talked.clear();
        far.talk(true);
        ServerTest.waitFor(() -> room.talking);
        far.voice(VoxGateTest.frame(-20));
        ServerTest.waitFor(() -> room.talked.size() == 1);
        assert room.talked.get(0).length == 2560 : room.talked.get(0).length;
        far.talk(false);
        far.listen("", "", "");
        server.stop();
        System.out.println("ReceiverTest passed");
    }
}
