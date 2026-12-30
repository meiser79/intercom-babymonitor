// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.util.Arrays;

/**
 * The voice-operated switch of one listener: it hears every frame of the room and says whether the
 * listener gets it. A quiet room stays silent; a sound above the threshold opens the gate, which then
 * holds a while, so a cry is not cut into pieces.
 *
 * <p>The threshold is set above the room's floor, a low percentile of the level over the last
 * minute, so steady sound such as what the echo canceller leaves of the kiosk's own music does not
 * open the gate. The floor is capped, so a long, loud cry cannot raise it out of reach.
 *
 * <p>Time is counted by the audio itself, frame by frame, not by the clock.
 */
final class VoxGate {
    static final double DEFAULT_ABOVE_FLOOR_DB = 12;
    static final double MIN_ABOVE_FLOOR_DB = 3;
    static final double MAX_ABOVE_FLOOR_DB = 40;
    /** How long the gate stays open once the room is quiet again. */
    static final long HOLD_MS = 5000;
    static final double MIN_FLOOR_DB = -80;
    static final double MAX_FLOOR_DB = -45;
    static final double SILENCE_DB = -90;

    /** Frames above the threshold before the gate opens: 240 ms, so a click does not. */
    private static final int OPEN_FRAMES = 3;
    private static final double HYSTERESIS_DB = 3;
    private static final double RELEASE_MS = 1000;
    /** The floor: the 10th percentile of the last minute of 80 ms frames. */
    private static final int FLOOR_FRAMES = 750;
    private static final double FLOOR_PERCENTILE = 0.1;
    private static final int RATE = 16000;

    private final long holdMs;
    private double aboveFloorDb;
    private double levelDb = SILENCE_DB;
    private double floorDb = MIN_FLOOR_DB;
    private boolean open;
    private final double[] history = new double[FLOOR_FRAMES];
    private final double[] sorted = new double[FLOOR_FRAMES];
    private int filled;
    private int next;
    private int above;
    private long belowMs;

    VoxGate() { this(DEFAULT_ABOVE_FLOOR_DB, HOLD_MS); }

    VoxGate(double aboveFloorDb, long holdMs) {
        this.aboveFloorDb = clampThreshold(aboveFloorDb);
        this.holdMs = holdMs;
    }

    synchronized void setAboveFloorDb(double db) { aboveFloorDb = clampThreshold(db); }
    synchronized double aboveFloorDb() { return aboveFloorDb; }
    /** The smoothed level of the room, in dBFS. */
    synchronized double levelDb() { return levelDb; }
    /** The room's floor, in dBFS. */
    synchronized double floorDb() { return floorDb; }
    /** The level at which the gate opens, in dBFS. */
    synchronized double thresholdDb() { return floorDb + aboveFloorDb; }
    synchronized boolean isOpen() { return open; }

    /** Takes one frame of 16 kHz PCM16, little-endian, and says whether the gate is open after it. */
    synchronized boolean feed(byte[] frame) {
        int samples = frame.length / 2;
        if (samples == 0) return open;
        long ms = samples * 1000L / RATE;
        double now = dbfs(frame);
        // Fast up, slowly down: a cry shows at once, the level falls back over about a second.
        levelDb = now >= levelDb ? now : levelDb + (now - levelDb) * Math.min(1.0, ms / RELEASE_MS);
        remember(now);
        double threshold = floorDb + aboveFloorDb;
        if (!open) {
            // Opening counts the frames themselves: the smoothed level would carry a click on.
            above = now > threshold ? above + 1 : 0;
            if (above >= OPEN_FRAMES) {
                open = true;
                belowMs = 0;
            }
        } else if (levelDb < threshold - HYSTERESIS_DB) {
            belowMs += ms;
            if (belowMs >= holdMs) {
                open = false;
                above = 0;
            }
        } else {
            belowMs = 0;
        }
        return open;
    }

    private void remember(double db) {
        history[next] = db;
        next = (next + 1) % history.length;
        if (filled < history.length) filled++;
        System.arraycopy(history, 0, sorted, 0, filled);
        Arrays.sort(sorted, 0, filled);
        double low = sorted[Math.min((int) (filled * FLOOR_PERCENTILE), filled - 1)];
        floorDb = Math.max(MIN_FLOOR_DB, Math.min(MAX_FLOOR_DB, low));
    }

    static double clampThreshold(double db) {
        if (Double.isNaN(db)) return DEFAULT_ABOVE_FLOOR_DB;
        return Math.max(MIN_ABOVE_FLOOR_DB, Math.min(MAX_ABOVE_FLOOR_DB, db));
    }

    /** The RMS level of a frame of PCM16 in dBFS. */
    static double dbfs(byte[] frame) {
        double sum = 0;
        for (int i = 0; i + 1 < frame.length; i += 2) {
            double v = (short) ((frame[i] & 0xff) | (frame[i + 1] << 8));
            sum += v * v;
        }
        double rms = Math.sqrt(sum / Math.max(1, frame.length / 2));
        return rms < 1 ? SILENCE_DB : Math.max(SILENCE_DB, 20 * Math.log10(rms / 32768.0));
    }
}
