package com.termux.app.terminal;

import com.termux.app.terminal.overview.flight.OverviewAddTabFlightController.AddTabMath;
import com.termux.app.terminal.overview.SessionOverviewTransitionMath;

import org.junit.Assert;
import org.junit.Test;

/** Phase math for the add-session flight. */
public class SessionOverviewAddTabMathTest {

    private static final float EPS = 0.0001f;

    @Test
    public void flightDurationMatchesOverviewTransitions() {
        Assert.assertEquals(SessionOverviewTransitionMath.DURATION_MS,
                AddTabMath.FLIGHT_DURATION_MS);
    }

    @Test
    public void plusAlphaFadesOutEarlyAndIsMonotonic() {
        Assert.assertEquals(1f, AddTabMath.plusAlpha(0f), EPS);
        Assert.assertEquals(1f, AddTabMath.plusAlpha(-1f), EPS);
        Assert.assertEquals(0.5f, AddTabMath.plusAlpha(
                AddTabMath.PLUS_FADE_END / 2f), EPS);
        Assert.assertEquals(0f, AddTabMath.plusAlpha(
                AddTabMath.PLUS_FADE_END), EPS);
        Assert.assertEquals(0f, AddTabMath.plusAlpha(1f), EPS);
        for (float p = 0f; p <= 1f; p += 0.05f) {
            Assert.assertTrue(AddTabMath.plusAlpha(p)
                    >= AddTabMath.plusAlpha(Math.min(1f, p + 0.05f)));
        }
    }

    @Test
    public void contentAlphaFadesInLateAndIsMonotonic() {
        Assert.assertEquals(0f, AddTabMath.contentAlpha(0f), EPS);
        Assert.assertEquals(0f, AddTabMath.contentAlpha(
                AddTabMath.CONTENT_FADE_START), EPS);
        Assert.assertEquals(1f, AddTabMath.contentAlpha(
                AddTabMath.CONTENT_FADE_END), EPS);
        Assert.assertEquals(1f, AddTabMath.contentAlpha(1f), EPS);
        final float mid = (AddTabMath.CONTENT_FADE_START
                + AddTabMath.CONTENT_FADE_END) / 2f;
        Assert.assertEquals(0.5f, AddTabMath.contentAlpha(mid), EPS);
        for (float p = 0f; p <= 1f; p += 0.05f) {
            Assert.assertTrue(AddTabMath.contentAlpha(p)
                    <= AddTabMath.contentAlpha(Math.min(1f, p + 0.05f)));
        }
    }

    @Test
    public void plusIsOutBeforeContentStarts() {
        Assert.assertEquals(0f, AddTabMath.plusAlpha(
                AddTabMath.CONTENT_FADE_START), EPS);
        Assert.assertTrue(AddTabMath.PLUS_FADE_END
                < AddTabMath.CONTENT_FADE_START);
    }

    @Test
    public void cornerRadiusEndpointsAndClamping() {
        Assert.assertEquals(12f, AddTabMath.cornerRadius(0f, 12f, 4f), EPS);
        Assert.assertEquals(4f, AddTabMath.cornerRadius(1f, 12f, 4f), EPS);
        Assert.assertEquals(8f, AddTabMath.cornerRadius(0.5f, 12f, 4f), EPS);
        Assert.assertEquals(12f, AddTabMath.cornerRadius(-1f, 12f, 4f), EPS);
        Assert.assertEquals(4f, AddTabMath.cornerRadius(2f, 12f, 4f), EPS);
        Assert.assertEquals(0f, AddTabMath.cornerRadius(0f, -5f, -2f), EPS);
    }

    @Test
    public void sourceRadiusIsHalfMinSide() {
        Assert.assertEquals(23f, SessionOverviewTransitionMath.sourceRadius(46f, 46f), EPS);
        Assert.assertEquals(10f, SessionOverviewTransitionMath.sourceRadius(20f, 46f), EPS);
        Assert.assertEquals(0f, SessionOverviewTransitionMath.sourceRadius(0f, 46f), EPS);
        Assert.assertEquals(0f, SessionOverviewTransitionMath.sourceRadius(20f, -1f), EPS);
    }

    @Test
    public void shapeProgressIsClamped() {
        Assert.assertEquals(0f, AddTabMath.shapeProgress(-1f), EPS);
        Assert.assertEquals(0.5f, AddTabMath.shapeProgress(0.5f), EPS);
        Assert.assertEquals(1f, AddTabMath.shapeProgress(2f), EPS);
    }

    @Test
    public void shadowStartsFullAndIsGoneByHalfway() {
        Assert.assertEquals(1f, AddTabMath.shadowAlpha(0f), EPS);
        Assert.assertEquals(0.5f, AddTabMath.shadowAlpha(0.25f), EPS);
        Assert.assertEquals(0f, AddTabMath.shadowAlpha(
                AddTabMath.SHADOW_FADE_END), EPS);
        Assert.assertEquals(0f, AddTabMath.shadowAlpha(0.75f), EPS);
        Assert.assertEquals(0f, AddTabMath.shadowAlpha(1f), EPS);
        Assert.assertEquals(1f, AddTabMath.shadowAlpha(-1f), EPS);
        Assert.assertEquals(0f, AddTabMath.shadowAlpha(2f), EPS);
    }

    @Test
    public void strokeMorphsFromButtonToCardWidth() {
        Assert.assertEquals(1f, AddTabMath.strokeWidth(0f, 1f, 3f), EPS);
        Assert.assertEquals(2f, AddTabMath.strokeWidth(0.5f, 1f, 3f), EPS);
        Assert.assertEquals(3f, AddTabMath.strokeWidth(1f, 1f, 3f), EPS);
        Assert.assertEquals(0f, AddTabMath.strokeWidth(0f, -1f, -2f), EPS);
    }

    @Test
    public void addButtonReturnsAtHalfway() {
        Assert.assertFalse(AddTabMath.shouldRevealAddButton(0f));
        Assert.assertFalse(AddTabMath.shouldRevealAddButton(0.49f));
        Assert.assertTrue(AddTabMath.shouldRevealAddButton(0.5f));
        Assert.assertTrue(AddTabMath.shouldRevealAddButton(1f));
        Assert.assertTrue(AddTabMath.shouldRevealAddButton(2f));
        Assert.assertFalse(AddTabMath.shouldRevealAddButton(-1f));
    }

    @Test
    public void nanProgressIsSafe() {
        Assert.assertEquals(1f, AddTabMath.plusAlpha(Float.NaN), EPS);
        Assert.assertEquals(0f, AddTabMath.contentAlpha(Float.NaN), EPS);
        Assert.assertEquals(0f, AddTabMath.shapeProgress(Float.NaN), EPS);
        Assert.assertEquals(12f, AddTabMath.cornerRadius(
                Float.NaN, 12f, 4f), EPS);
    }
}
