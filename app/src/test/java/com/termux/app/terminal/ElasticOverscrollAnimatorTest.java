package com.termux.app.terminal;

import com.termux.app.terminal.pager.ElasticOverscrollAnimator;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;

/** Lifecycle guarantees of the shared elastic fly-out / spring animator. */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ElasticOverscrollAnimatorTest {

    private static final class FakeHost implements ElasticOverscrollAnimator.Host {
        float rawFirst;
        float rawSecond;
        float translation;
        int impactFinished;

        @Override
        public float maxPullPx() {
            return 100f;
        }

        @Override
        public float clampRaw(float rawPx) {
            return Math.max(0f, Math.min(100f, rawPx));
        }

        @Override
        public float inverseDamp(float dampedPx) {
            return dampedPx * 2f;
        }

        @Override
        public float translationPx() {
            return translation;
        }

        @Override
        public void setTranslation(float px) {
            translation = px;
        }

        @Override
        public void applyDisplacement() {
        }

        @Override
        public void setRaw(boolean firstEdge, float rawPx) {
            if (firstEdge) rawFirst = rawPx;
            else rawSecond = rawPx;
        }

        @Override
        public boolean hasRaw() {
            return rawFirst != 0f || rawSecond != 0f;
        }

        @Override
        public void clearRaw() {
            rawFirst = 0f;
            rawSecond = 0f;
        }

        @Override
        public void onImpactFinished() {
            impactFinished++;
        }
    }

    @Test
    public void aNullImpactReleasesImmediately() {
        FakeHost host = new FakeHost();
        new ElasticOverscrollAnimator(host).startImpact(true, 0f, null);
        Assert.assertEquals(1, host.impactFinished);
    }

    @Test
    public void aZeroSpringDropsTheDisplacementWithoutAnimating() {
        FakeHost host = new FakeHost();
        host.rawFirst = 10f;
        host.translation = 10f;
        ElasticOverscrollAnimator animator = new ElasticOverscrollAnimator(host);

        animator.startSpring(0f);

        Assert.assertFalse(animator.isAnimating());
        Assert.assertFalse(host.hasRaw());
        Assert.assertEquals(0f, host.translation, 0f);
    }

    @Test
    public void aSpringRunsAndCancelReSeedsTheInterruptedPull() {
        FakeHost host = new FakeHost();
        ElasticOverscrollAnimator animator = new ElasticOverscrollAnimator(host);

        animator.startSpring(50f);
        Assert.assertTrue(animator.isAnimating());

        // Pretend the spring wrote half-way, then got cancelled by a new pull.
        host.translation = 25f;
        animator.cancelAnimators();

        Assert.assertFalse(animator.isAnimating());
        Assert.assertEquals(50f, host.rawFirst, 0f);
        Assert.assertEquals(0f, host.rawSecond, 0f);
    }

    @Test
    public void cancelBeforeAnyAnimationIsANoOp() {
        FakeHost host = new FakeHost();
        ElasticOverscrollAnimator animator = new ElasticOverscrollAnimator(host);

        animator.cancelAnimators();

        Assert.assertFalse(animator.isAnimating());
        Assert.assertEquals(0f, host.translation, 0f);
    }
}
