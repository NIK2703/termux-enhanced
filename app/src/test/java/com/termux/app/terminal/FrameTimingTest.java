package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;
import com.termux.app.terminal.shared.FrameTiming;

/** Frame-time scaling shared by the overview and the history popups. */
public class FrameTimingTest {

    private static final float EPS = 0.0001f;

    @Test
    public void firstTickIsOneReferenceFrame() {
        Assert.assertEquals(1f, FrameTiming.ratio(1234L, 0L), EPS);
    }

    @Test
    public void aReferenceFrameIsOne() {
        Assert.assertEquals(1f, FrameTiming.ratio(1016L, 1000L), EPS);
    }

    @Test
    public void fasterDisplaysScaleDownAndSlowerOnesScaleUp() {
        Assert.assertEquals(0.5f, FrameTiming.ratio(1008L, 1000L), EPS);
        Assert.assertEquals(2f, FrameTiming.ratio(1032L, 1000L), EPS);
    }

    @Test
    public void aLongStallIsCappedAtThreeFrames() {
        Assert.assertEquals(3f, FrameTiming.ratio(1100L, 1000L), EPS);
    }

    @Test
    public void aBackwardsClockNeverProducesANegativeStep() {
        Assert.assertEquals(0f, FrameTiming.ratio(900L, 1000L), EPS);
    }
}
