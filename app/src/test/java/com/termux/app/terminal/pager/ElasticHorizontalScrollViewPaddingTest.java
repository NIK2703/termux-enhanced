package com.termux.app.terminal.pager;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;

import com.termux.R;

@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ElasticHorizontalScrollViewPaddingTest {

    private static final int VIEWPORT = 300;

    @Test
    public void analyticPaddingMatchesMeasuredPadding() {
        final Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        for (int tabCount : new int[]{0, 1, 2, 5}) {
            final LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < tabCount; i++) {
                addFixedChild(activity, row, 80 + i * 17, i * 3, 2 + i, View.VISIBLE, 0);
            }
            addFixedChild(activity, row, 36, 0, 4, View.GONE, 0);
            addFixedChild(activity, row, 36, 0, 4, View.VISIBLE,
                    R.id.new_session_tab_button);

            final int[] analytic = ElasticHorizontalScrollView
                    .computeCoupledHorizontalPadding(row, VIEWPORT, true);
            Assert.assertNotNull("fixed-width children must use the analytic path", analytic);

            measureFixedChildren(row);
            final int[] measured = ElasticHorizontalScrollView
                    .computeCoupledHorizontalPadding(row, VIEWPORT, false);
            Assert.assertNotNull(measured);
            Assert.assertArrayEquals("padding for " + tabCount + " tabs",
                    measured, analytic);
        }
    }

    @Test
    public void analyticPaddingRejectsWrapContentChild() {
        final Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        addFixedChild(activity, row, 100, 0, 0, View.VISIBLE, 0);
        final View flexible = new View(activity);
        row.addView(flexible, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 20));

        Assert.assertNull(ElasticHorizontalScrollView
                .computeCoupledHorizontalPadding(row, VIEWPORT, true));
    }

    @Test
    public void exactMeasureComputesCoupledPaddingInOnePass() {
        final Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        final CountingRow row = new CountingRow(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(4, 0, 4, 0);
        addFixedChild(activity, row, 100, 0, 0, View.VISIBLE, 0);
        addFixedChild(activity, row, 100, 0, 0, View.VISIBLE, 0);

        final ElasticHorizontalScrollView scroll = new ElasticHorizontalScrollView(activity);
        scroll.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setTabStripCoupled(true);

        scroll.measure(
                View.MeasureSpec.makeMeasureSpec(VIEWPORT, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(50, View.MeasureSpec.EXACTLY));

        Assert.assertEquals("first pass must not measure the row twice", 1, row.measureCount);
        Assert.assertEquals(100, row.getPaddingLeft());
        Assert.assertEquals(100, row.getPaddingRight());

        row.measureCount = 0;
        scroll.forceLayout();
        scroll.measure(
                View.MeasureSpec.makeMeasureSpec(VIEWPORT, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(50, View.MeasureSpec.EXACTLY));
        Assert.assertEquals("stable padding must not add a second pass", 1, row.measureCount);
        Assert.assertEquals(100, row.getPaddingLeft());
        Assert.assertEquals(100, row.getPaddingRight());
    }

    @Test
    public void unspecifiedMeasureLeavesRowPaddingAlone() {
        final Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(7, 0, 9, 0);
        addFixedChild(activity, row, 100, 0, 0, View.VISIBLE, 0);
        addFixedChild(activity, row, 100, 0, 0, View.VISIBLE, 0);

        final ElasticHorizontalScrollView scroll = new ElasticHorizontalScrollView(activity);
        scroll.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setTabStripCoupled(true);
        scroll.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));

        Assert.assertEquals(7, row.getPaddingLeft());
        Assert.assertEquals(9, row.getPaddingRight());
    }

    private static void addFixedChild(Activity activity, LinearLayout parent, int width,
                                      int leftMargin, int rightMargin, int visibility,
                                      int id) {
        final View child = new View(activity);
        if (id != 0) {
            child.setId(id);
        }
        child.setVisibility(visibility);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, 20);
        lp.leftMargin = leftMargin;
        lp.rightMargin = rightMargin;
        parent.addView(child, lp);
    }

    private static void measureFixedChildren(LinearLayout row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            final View child = row.getChildAt(i);
            final ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (child.getVisibility() != View.GONE && lp.width >= 0) {
                child.measure(
                        View.MeasureSpec.makeMeasureSpec(lp.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(20, View.MeasureSpec.EXACTLY));
            }
        }
    }

    private static final class CountingRow extends LinearLayout {
        int measureCount;

        CountingRow(Activity activity) {
            super(activity);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            measureCount++;
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
