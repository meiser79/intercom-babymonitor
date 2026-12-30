// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * RFC 6455 with the HTTP head that comes before it: the server side for listeners, and the client
 * side for this kiosk listening to another.
 */
final class WebSocket {
    static final int TEXT = 1;
    static final int BINARY = 2;
    static final int CLOSE = 8;
    static final int PING = 9;
    static final int PONG = 10;
    /** Larger messages from a listener are refused: talking back sends 80 ms frames. */
    static final int MAX_MESSAGE = 64 * 1024;

    private WebSocket() {}

    /** An HTTP request head: method, target and headers with lowercase names. */
    static final class Request {
        final String method;
        final String path;
        final Map<String, String> query;
        final Map<String, String> headers;

        Request(String method, String path, Map<String, String> query, Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
        }

        String header(String name) {
            String v = headers.get(name);
            return v == null ? "" : v;
        }

        /** Whether the client offers this subprotocol. */
        boolean offers(String protocol) {
            for (String p : header("sec-websocket-protocol").split(",")) if (p.trim().equals(protocol)) return true;
            return false;
        }

        boolean wantsUpgrade() {
            return header("upgrade").toLowerCase(Locale.ROOT).equals("websocket")
                && header("connection").toLowerCase(Locale.ROOT).contains("upgrade")
                && !header("sec-websocket-key").isEmpty();
        }
    }

    /** Reads a request head of at most 8 KB. */
    static Request readRequest(InputStream in) throws IOException {
        String[] lines = readHead(in);
        String[] first = lines[0].split(" ");
        if (first.length != 3) throw new IOException("bad request");
        String target = first[1];
        int q = target.indexOf('?');
        String path = q < 0 ? target : target.substring(0, q);
        Map<String, String> query = new LinkedHashMap<>();
        if (q >= 0) {
            for (String part : target.substring(q + 1).split("&")) {
                int eq = part.indexOf('=');
                if (eq > 0) query.put(decode(part.substring(0, eq)), decode(part.substring(eq + 1)));
            }
        }
        return new Request(first[0], path, query, headers(lines));
    }

    /** Header lines by lowercase name. */
    private static Map<String, String> headers(String[] lines) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
        }
        return headers;
    }

    /** The lines of an HTTP head of at most 8 KB. */
    private static String[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            b.write(c);
            if (b.size() > 8192) throw new IOException("request too large");
            state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3)) ? state + 1 : (c == '\r' ? 1 : 0);
        }
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
    }

    /**
     * Opens the WebSocket at [target] as a client, on a connected socket's streams; throws unless the
     * server switches protocols.
     */
    static void connect(InputStream in, OutputStream out, String host, String target) throws IOException {
        connect(in, out, host, target, null);
    }

    /** Offers the subprotocol when given; true when the server took it. */
    static boolean connect(InputStream in, OutputStream out, String host, String target, String protocol) throws IOException {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        out.write(("GET " + target + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
            + (protocol != null ? "Sec-WebSocket-Protocol: " + protocol + "\r\n" : "") + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        String[] lines = readHead(in);
        String[] first = lines[0].split(" ");
        if (first.length < 2 || !"101".equals(first[1])) throw new IOException("refused: " + lines[0]);
        java.util.Map<String, String> h = headers(lines);
        if (!acceptKey(key).equals(h.get("sec-websocket-accept"))) throw new IOException("bad handshake");
        return protocol != null && protocol.equals(h.get("sec-websocket-protocol"));
    }

    private static String decode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    static void respond(OutputStream out, int status, String reason, String json) throws IOException {
        byte[] body = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
            + (json == null ? "" : "Content-Type: application/json\r\n")
            + "Content-Length: " + body.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    /** Upgrades the connection, taking the subprotocol given, or none for null. */
    static void accept(OutputStream out, Request request, String protocol) throws IOException {
        String head = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: " + acceptKey(request.header("sec-websocket-key")) + "\r\n"
            + (protocol == null ? "" : "Sec-WebSocket-Protocol: " + protocol + "\r\n") + "\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    static String acceptKey(String key) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            byte[] d = sha.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** One whole message, or a control frame. */
    static final class Message {
        final int opcode;
        final byte[] data;

        Message(int opcode, byte[] data) {
            this.opcode = opcode;
            this.data = data;
        }

        String text() { return new String(data, StandardCharsets.UTF_8); }
    }

    /** Reads the next message from a client; client frames must be masked. */
    static Message read(InputStream in) throws IOException {
        return read(in, true);
    }

    /** Reads the next message from a server, whose frames are not masked. */
    static Message readFromServer(InputStream in) throws IOException {
        return read(in, false);
    }

    private static Message read(InputStream in, boolean masked) throws IOException {
        ByteArrayOutputStream whole = null;
        int opcode = 0;
        while (true) {
            int b0 = readByte(in);
            int b1 = readByte(in);
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            if (((b1 & 0x80) != 0) != masked) throw new IOException(masked ? "unmasked frame" : "masked frame");
            long len = b1 & 0x7f;
            if (len == 126) len = (readByte(in) << 8) | readByte(in);
            else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
            }
            if (len > MAX_MESSAGE) throw new IOException("message too large");
            byte[] mask = new byte[4];
            if (masked) readFully(in, mask);
            byte[] data = new byte[(int) len];
            readFully(in, data);
            if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
            if (op >= 8) {
                if (!fin || len > 125) throw new IOException("bad control frame");
                return new Message(op, data);
            }
            if (op != 0) {
                if (whole != null) throw new IOException("interleaved message");
                opcode = op;
                whole = new ByteArrayOutputStream();
            } else if (whole == null) throw new IOException("unexpected continuation");
            whole.write(data);
            if (whole.size() > MAX_MESSAGE) throw new IOException("message too large");
            if (fin) return new Message(opcode, whole.toByteArray());
        }
    }

    /** Writes one unmasked frame, as a server does. */
    static void write(OutputStream out, int opcode, byte[] data) throws IOException {
        int len = data.length;
        byte[] head;
        if (len < 126) head = new byte[] {(byte) (0x80 | opcode), (byte) len};
        else if (len < 65536) head = new byte[] {(byte) (0x80 | opcode), 126, (byte) (len >> 8), (byte) len};
        else {
            head = new byte[10];
            head[0] = (byte) (0x80 | opcode);
            head[1] = 127;
            for (int i = 0; i < 8; i++) head[9 - i] = (byte) ((long) len >> (8 * i));
        }
        out.write(head);
        out.write(data);
        out.flush();
    }

    /** Writes one masked frame, as a client does. */
    static void writeMasked(OutputStream out, int opcode, byte[] data) throws IOException {
        int len = data.length;
        ByteArrayOutputStream f = new ByteArrayOutputStream(len + 14);
        f.write(0x80 | opcode);
        if (len < 126) f.write(0x80 | len);
        else if (len < 65536) {
            f.write(0x80 | 126);
            f.write(len >> 8);
            f.write(len);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) ((long) len >> (8 * i)));
        }
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        f.write(mask);
        for (int i = 0; i < len; i++) f.write(data[i] ^ mask[i & 3]);
        out.write(f.toByteArray());
        out.flush();
    }

    private static int readByte(InputStream in) throws IOException {
        int c = in.read();
        if (c < 0) throw new EOFException();
        return c;
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }
}
