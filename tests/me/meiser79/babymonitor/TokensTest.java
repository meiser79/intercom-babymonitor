// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

public final class TokensTest {
    static long now = 1_000_000;

    /** A token as a listener makes it. */
    static String token(Tokens t, String call, String from, long exp) throws Exception {
        String payload = Base64.getUrlEncoder().encodeToString(
            Json.obj("intercom", call, "from", from, "n", Long.toString(System.nanoTime()), "exp", exp).getBytes(StandardCharsets.UTF_8));
        return payload + "." + t.sign(payload);
    }

    public static void main(String[] args) throws Exception {
        Tokens t = new Tokens("secret", () -> now);
        String good = token(t, "babymonitor", "Listener", now + 60000);
        assert "Listener".equals(t.verify(good));
        assert t.verify(good) == null : "a token is taken once";
        assert t.verify(token(t, "call-1", "Listener", now + 60000)) == null : "an intercom call's token";
        assert t.verify(token(t, "babymonitor", "Listener", now - 1)) == null : "expired";
        assert t.verify(token(t, "babymonitor", "Listener", now + 120000)) == null : "too far ahead";
        assert t.verify(token(t, "babymonitor", "", now + 60000)) == null : "nobody";
        assert t.verify(token(new Tokens("other", () -> now), "babymonitor", "Listener", now + 60000)) == null : "another key";
        assert t.verify("x.y.z") == null;
        assert t.verify(null) == null;
        assert new Tokens("", () -> now).verify(good) == null : "no key, no listener";
        // The key id is the intercom identity's: the first eight hex digits of its SHA-256.
        assert "2bb80d53".equals(Tokens.keyId("secret")) : Tokens.keyId("secret");
        assert "".equals(Tokens.keyId(""));

        Map<String, Object> m = Json.parse(" {\"type\": \"gate\", \"aboveFloorDb\": 12.5, \"always\": false, \"n\": 3, \"s\": \"a\\\"b\\u00e4\", \"x\": null} ");
        assert "gate".equals(m.get("type"));
        assert ((Number) m.get("aboveFloorDb")).doubleValue() == 12.5;
        assert Boolean.FALSE.equals(m.get("always"));
        assert ((Number) m.get("n")).longValue() == 3;
        assert "a\"b\u00e4".equals(m.get("s"));
        assert m.containsKey("x") && m.get("x") == null;
        assert Json.parse("{}").isEmpty();
        assert "{\"a\":1,\"b\":\"x\\\"\",\"c\":-12.3,\"d\":true}".equals(Json.obj("a", 1, "b", "x\"", "c", -12.34, "d", true));
        try {
            Json.parse("{\"a\": {\"b\": 1}}");
            assert false : "nested values are refused";
        } catch (IllegalArgumentException expected) {
            // Refused.
        }
        System.out.println("TokensTest passed");
    }
}
