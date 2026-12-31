package com.cinefile.core;

import java.util.ArrayList;
import java.util.List;

/** Seeks to each tick and takes a screenshot there, one driver interaction per step. */
final class FrameCapture {
    private final int[] ticks;
    private final List<byte[]> frames = new ArrayList<>();
    private int i, phase, settle;
    private volatile byte[] png;
    private volatile boolean pngDone;

    FrameCapture(int... ticks) {
        this.ticks = ticks;
    }

    /** Start, middle and end of a clip. */
    static FrameCapture of(CameraClip k) {
        return new FrameCapture(k.startTick(), (k.startTick() + k.endTick()) / 2, k.endTick());
    }

    /** True once every frame is taken or one has failed. */
    boolean step(ReplayDriver d) {
        switch (phase) {
            case 0 -> {
                d.seek(ticks[i]);
                phase = 1;
            }
            case 1 -> {
                if (d.atTick(ticks[i])) {
                    phase = 2;
                    settle = 0;
                }
            }
            case 2 -> {
                if (++settle >= 2) {
                    pngDone = false;
                    png = null;
                    d.capture(b -> {
                        png = b;
                        pngDone = true;
                    });
                    phase = 3;
                }
            }
            default -> {
                if (!pngDone) return false;
                if (png == null) return true;
                frames.add(png);
                phase = 0;
                return ++i == ticks.length;
            }
        }
        return false;
    }

    /** Every frame in order, or null if a screenshot failed. */
    List<byte[]> frames() {
        return frames.size() == ticks.length ? frames : null;
    }
}
