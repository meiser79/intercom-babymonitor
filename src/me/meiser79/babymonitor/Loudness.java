package me.meiser79.babymonitor;

/**
 * Brings the room to a level listeners hear well: the kiosk's microphone after its echo
 * cancellation is quiet, and a baby is far from it. A peak envelope that rises at once and falls
 * slowly sets the gain, up to the kiosk's setting and at most {@link #MAX_GAIN}, so the loudest
 * recent sound reaches
 * {@link #TARGET}; a loud sound turns it down within its own frame, so nothing clips. The gate
 * and the levels see the room as it is; only what listeners hear is louder.
 */
final class Loudness {
    /** Where the recent peaks land: about -9 dBFS. */
    static final double TARGET = 11600;

    /** At most 24 dB: more would bring the kiosk's own hiss up with a quiet room. */
    static final double MAX_GAIN = 16;
    static final int MAX_DB = 24;

    /** The envelope halves in three seconds of 80 ms frames: a pause in crying keeps its level. */
    private static final double FALL = Math.pow(0.5, 0.08 / 3);

    private double envelope = TARGET / MAX_GAIN;
    private double gain = MAX_GAIN;
    /** The most this kiosk's microphone is raised: kiosks hear their rooms differently loud. */
    private volatile double maxGain = MAX_GAIN;

    /** Sets the most the room is raised, 0 to {@link #MAX_DB} dB; a lower one applies at once. */
    void setMaxDb(int db) {
        maxGain = Math.pow(10, Math.max(0, Math.min(MAX_DB, db)) / 20.0);
    }

    /** The frame louder, as a new array; the one given stays as it was. */
    byte[] apply(byte[] pcm) {
        int n = pcm.length / 2;
        int peak = 0;
        for (int i = 0; i < n; i++) {
            int s = Math.abs((short) ((pcm[2 * i] & 0xff) | (pcm[2 * i + 1] << 8)));
            if (s > peak) peak = s;
        }
        envelope = Math.max(peak, envelope * FALL);
        double next = Math.min(maxGain, Math.max(1, TARGET / envelope));
        // Down at once, so this frame's peak does not clip; up across the frame, without a step.
        double from = next < gain ? next : gain;
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double g = from + (next - from) * (i + 1) / n;
            int s = (short) ((pcm[2 * i] & 0xff) | (pcm[2 * i + 1] << 8));
            long v = Math.round(s * g);
            if (v > Short.MAX_VALUE) v = Short.MAX_VALUE;
            if (v < Short.MIN_VALUE) v = Short.MIN_VALUE;
            out[2 * i] = (byte) v;
            out[2 * i + 1] = (byte) (v >> 8);
        }
        gain = next;
        return out;
    }

    /** The gain for the next frame, as a factor. */
    double gain() {
        return gain;
    }
}
