// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/** The plugin codes G.722 byte for byte as the Intercom Gateway does: the hashes come from its Go code. */
public final class G722Test {
    static String sha(byte[] b) throws Exception {
        StringBuilder s = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) s.append(String.format("%02x", x));
        return s.toString();
    }

    static byte[] signal() {
        byte[] pcm = new byte[3200 * 2];
        for (int i = 0; i < 3200; i++) {
            int v = (int) (8000 * Math.sin(i * 2 * Math.PI * 440 / 16000) + 3000 * Math.sin(i * 2 * Math.PI * 3100 / 16000));
            pcm[2 * i] = (byte) v;
            pcm[2 * i + 1] = (byte) (v >> 8);
        }
        return pcm;
    }

    public static void main(String[] args) throws Exception {
        byte[] pcm = signal();
        G722.Encoder enc = new G722.Encoder();
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        // 80 ms frames, the last one short, as the gateway's vectors were made.
        for (int at = 0; at < pcm.length; at = Math.min(at + 2560, pcm.length)) {
            code.write(enc.encode(Arrays.copyOfRange(pcm, at, Math.min(at + 2560, pcm.length))));
        }
        byte[] g = code.toByteArray();
        assert g.length == 1600 : g.length;
        assert sha(g).equals("12fc81c40eb814d4cc8fe0ca3396e07d09f56574d688264e9983ccb297b1e83f") : sha(g);

        byte[] out = new G722.Decoder().decode(g);
        assert out.length == 6400 : out.length;
        assert sha(out).equals("7fe0163146c31e5ebf2be32f01c911f3a59afd3a0ce61d062f3b2af8a66ff817") : sha(out);

        // An odd sample waits for the next frame.
        byte[] whole = new G722.Encoder().encode(pcm);
        G722.Encoder split = new G722.Encoder();
        ByteArrayOutputStream parts = new ByteArrayOutputStream();
        parts.write(split.encode(Arrays.copyOfRange(pcm, 0, 6)));
        parts.write(split.encode(Arrays.copyOfRange(pcm, 6, pcm.length)));
        assert sha(whole).equals(sha(parts.toByteArray()));
        System.out.println("G722Test passed");
    }
}
