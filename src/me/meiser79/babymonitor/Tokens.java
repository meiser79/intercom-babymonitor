// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Tokens in the format of the Kiosk Satellite intercom, signed with the intercom key: a payload of
 * {@code intercom}, {@code from}, a nonce and {@code exp}, HMAC-SHA256 with {@code "intercom:" + key}.
 * A listener's token names {@code babymonitor}, lasts a minute and is taken once. A kiosk that
 * listens to another issues its own.
 */
final class Tokens {
    static final String CALL = "babymonitor";

    interface Clock { long now(); }

    private final String key;
    private final Clock clock;
    private final Map<String, Long> used = new HashMap<>();

    Tokens(String key, Clock clock) {
        this.key = key == null ? "" : key;
        this.clock = clock;
    }

    /** The first eight hex digits of the key's SHA-256, as the intercom's identity shows it. */
    static String keyId(String key) {
        if (key == null || key.isEmpty()) return "";
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 4; i++) b.append(String.format("%02x", d[i] & 0xff));
            return b.toString();
        } catch (Exception e) {
            return "";
        }
    }

    String sign(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(("intercom:" + key).getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    /** A token for listening to another kiosk, as the app issues it. */
    String issue(String from) throws Exception {
        String payload = Base64.getUrlEncoder().encodeToString(Json.obj("intercom", CALL, "from", from,
            "n", java.util.UUID.randomUUID().toString(), "exp", clock.now() + 60000).getBytes(StandardCharsets.UTF_8));
        return payload + "." + sign(payload);
    }

    /** Who sent a valid, unused token, or null. */
    synchronized String verify(String token) {
        try {
            if (key.isEmpty() || token == null || token.length() > 8192) return null;
            int dot = token.indexOf('.');
            if (dot < 0 || token.indexOf('.', dot + 1) >= 0) return null;
            String payload = token.substring(0, dot);
            if (!MessageDigest.isEqual(sign(payload).getBytes(StandardCharsets.US_ASCII),
                    token.substring(dot + 1).getBytes(StandardCharsets.US_ASCII))) return null;
            Map<String, Object> j = Json.parse(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8));
            long now = clock.now();
            Object e = j.get("exp");
            Object from = j.get("from");
            if (!(e instanceof Number) || !(from instanceof String) || ((String) from).isEmpty()) return null;
            long exp = ((Number) e).longValue();
            if (exp <= now || exp > now + 90000 || !CALL.equals(j.get("intercom"))) return null;
            for (Iterator<Long> it = used.values().iterator(); it.hasNext(); ) if (it.next() < now) it.remove();
            if (used.containsKey(token) || used.size() > 4096) return null;
            used.put(token, exp);
            return (String) from;
        } catch (Exception ex) {
            return null;
        }
    }
}
