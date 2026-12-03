package com.termux.app.terminal;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.termux.R;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Checks the strip's width contract against a real Android layout pass.
 *
 * <p>The pure policy test covers the arithmetic. This test inflates the actual tab row so it
 * also catches a wrong gravity, a padding direction or a child margin that would make the
 * selected and inactive states disagree in pixels.</p>
 */
@RunWith(AndroidJUnit4.class)
public class TabLayoutGeometryTest {

    private static final int NATURAL_SHORT = 40;
    private static final int NATURAL_LONG = 200;

    @Test
    public void shortTabKeepsWidthAndCentersInactiveLabelInSingleLineMode() {
        assertShortTabGeometry(paddingStart(R.dimen.terminal_tab_padding_start_single));
    }

    @Test
    public void shortTabKeepsWidthAndCentersInactiveLabelInDoubleLineMode() {
        assertShortTabGeometry(paddingStart(R.dimen.terminal_tab_padding_start_double));
    }

    @Test
    public void longTabFillsInnerWidthInBothStates() {
        assertLongTabGeometry(paddingStart(R.dimen.terminal_tab_padding_start_single));
        assertLongTabGeometry(paddingStart(R.dimen.terminal_tab_padding_start_double));
    }

    @Test
    public void rtlMirrorsTheSelectedLabelShift() {
        final Context context = themedContext();
        // View.resolveLayoutDirection() falls back to LTR when the application manifest has
        // android:supportsRtl="false", which Termux does. Keep the case ready for the day that
        // flag changes instead of failing on a configuration the app does not ship.
        Assume.assumeTrue("android:supportsRtl is false in the app manifest",
                (context.getApplicationInfo().flags & ApplicationInfo.FLAG_SUPPORTS_RTL) != 0);
        final int padStart = dimen(context, R.dimen.terminal_tab_padding_start_single);
        final int padEnd = dimen(context, R.dimen.terminal_tab_padding_end);
        final int gap = dimen(context, R.dimen.terminal_tab_close_gap);
        final int close = dimen(context, R.dimen.terminal_tab_close_size);
        final int max = dimen(context, R.dimen.terminal_tab_title_max_width);
        final int natural = dp(context, NATURAL_SHORT);
        final int width = TabWidthPolicy.stableWidth(padStart, padEnd, gap, close, natural);

        final TabView selected = inflateTab(context);
        setRtl(selected);
        layoutShort(selected, padStart, padEnd, gap, close, max, natural, width, true);

        final TabView inactive = inflateTab(context);
        setRtl(inactive);
        layoutShort(inactive, padStart, padEnd, gap, close, max, natural, width, false);

        final int selectedCenter = selected.title.getLeft() + selected.title.getWidth() / 2;
        final int inactiveCenter = inactive.title.getLeft() + inactive.title.getWidth() / 2;
        final int expectedShift = (gap + close + padEnd - padStart) / 2;
        assertTrue("RTL selected label must move right of the inactive centre: selected="
                        + selectedCenter + " inactive=" + inactiveCenter
                        + " selectedLeft=" + selected.title.getLeft()
                        + " inactiveLeft=" + inactive.title.getLeft()
                        + " rootDir=" + selected.root.getLayoutDirection()
                        + " closeLeft=" + selected.close.getLeft(),
                selectedCenter > inactiveCenter);
        assertTrue("RTL selected label shift " + (selectedCenter - inactiveCenter)
                        + " is not within 1px of " + expectedShift,
                Math.abs((selectedCenter - inactiveCenter) - expectedShift) <= 1);
        assertEquals(padEnd, selected.close.getLeft());
        assertEquals(TabWidthPolicy.titleStart(true, width, padStart, padEnd, natural, gap,
                close, true), selected.title.getLeft());
        assertEquals(TabWidthPolicy.titleStart(true, width, padStart, padStart, natural, 0,
                close, false), inactive.title.getLeft());
    }

    private static void assertShortTabGeometry(int padStart) {
        final Context context = themedContext();
        final int padEnd = dimen(context, R.dimen.terminal_tab_padding_end);
        final int gap = dimen(context, R.dimen.terminal_tab_close_gap);
        final int close = dimen(context, R.dimen.terminal_tab_close_size);
        final int max = dimen(context, R.dimen.terminal_tab_title_max_width);
        final int natural = dp(context, NATURAL_SHORT);
        final int width = TabWidthPolicy.stableWidth(padStart, padEnd, gap, close, natural);

        final TabView selected = inflateTab(context);
        layoutShort(selected, padStart, padEnd, gap, close, max, natural, width, true);
        assertEquals(width, selected.root.getWidth());
        assertEquals(natural, selected.title.getWidth());
        assertEquals(padStart, selected.title.getLeft());
        assertEquals(width - padEnd, selected.close.getRight());
        assertEquals("selected title start must match the animation target",
                TabWidthPolicy.titleStart(false, width, padStart, padEnd, natural, gap, close,
                        true),
                selected.title.getLeft());

        final TabView inactive = inflateTab(context);
        layoutShort(inactive, padStart, padEnd, gap, close, max, natural, width, false);
        assertEquals(width, inactive.root.getWidth());
        assertEquals(natural, inactive.title.getWidth());
        assertCentered(inactive, width);
        assertEquals("inactive title start must match the animation target",
                TabWidthPolicy.titleStart(false, width, padStart, padStart, natural, 0, close,
                        false),
                inactive.title.getLeft());

        final int selectedCenter = selected.title.getLeft() + selected.title.getWidth() / 2;
        final int inactiveCenter = inactive.title.getLeft() + inactive.title.getWidth() / 2;
        final int expectedShift = (gap + close + padEnd - padStart) / 2;
        assertTrue("selected label must move left of the inactive centre",
                inactiveCenter > selectedCenter);
        assertTrue("selected label shift " + (inactiveCenter - selectedCenter)
                        + " is not within 1px of " + expectedShift,
                Math.abs((inactiveCenter - selectedCenter) - expectedShift) <= 1);
    }

    private static void assertLongTabGeometry(int padStart) {
        final Context context = themedContext();
        final int padEnd = dimen(context, R.dimen.terminal_tab_padding_end);
        final int gap = dimen(context, R.dimen.terminal_tab_close_gap);
        final int close = dimen(context, R.dimen.terminal_tab_close_size);
        final int max = dimen(context, R.dimen.terminal_tab_title_max_width);
        final int width = TabWidthPolicy.stableWidth(padStart, padEnd, gap, close, max);

        final TabView selected = inflateTab(context);
        layoutLong(selected, padStart, padEnd, gap, close, max, width, true);
        assertEquals(width, selected.root.getWidth());
        final int selectedTitleWidth = TabWidthPolicy.selectedTitleWidth(true, max, max, gap);
        assertEquals(selectedTitleWidth, selected.title.getWidth());
        assertEquals(padStart, selected.title.getLeft());
        assertEquals(width - padEnd, selected.close.getRight());
        assertEquals("selected long-title start must match the animation target",
                TabWidthPolicy.titleStart(false, width, padStart, padEnd, selectedTitleWidth,
                        0, close, true),
                selected.title.getLeft());

        final TabView inactive = inflateTab(context);
        layoutLong(inactive, padStart, padEnd, gap, close, max, width, false);
        assertEquals(width, inactive.root.getWidth());
        final int inactiveTitleWidth =
                TabWidthPolicy.inactiveTitleWidth(true, width, padStart, max);
        assertEquals(inactiveTitleWidth, inactive.title.getWidth());
        assertEquals(padStart, inactive.title.getLeft());
        assertEquals(width - padStart, inactive.title.getRight());
        assertEquals("inactive long-title start must match the animation target",
                TabWidthPolicy.titleStart(false, width, padStart, padStart, inactiveTitleWidth,
                        0, close, false),
                inactive.title.getLeft());
    }

    private static void layoutShort(TabView tab, int padStart, int padEnd, int gap, int close,
                                    int max, int natural, int width, boolean selected) {
        tab.title.setMaxWidth(max);
        tab.title.setText("Short");
        tab.root.setPaddingRelative(padStart, tab.root.getPaddingTop(),
                selected ? padEnd : padStart, tab.root.getPaddingBottom());
        setTitleWidth(tab.title, natural);
        setClose(tab.close, selected, selected ? gap : 0);
        measure(tab.root, width);
    }

    private static void layoutLong(TabView tab, int padStart, int padEnd, int gap, int close,
                                   int max, int width, boolean selected) {
        final int titleWidth = selected
                ? TabWidthPolicy.selectedTitleWidth(true, max, max, gap)
                : TabWidthPolicy.inactiveTitleWidth(true, width, padStart, max);
        tab.title.setMaxWidth(titleWidth);
        tab.title.setText("A title long enough to truncate");
        tab.root.setPaddingRelative(padStart, tab.root.getPaddingTop(),
                selected ? padEnd : padStart, tab.root.getPaddingBottom());
        setTitleWidth(tab.title, titleWidth);
        setClose(tab.close, selected, 0);
        measure(tab.root, width);
    }

    private static void setTitleWidth(TextView title, int width) {
        final ViewGroup.LayoutParams lp = title.getLayoutParams();
        lp.width = width;
        title.setLayoutParams(lp);
    }

    private static void setClose(ImageButton close, boolean visible, int marginStart) {
        close.setVisibility(visible ? View.VISIBLE : View.GONE);
        final ViewGroup.MarginLayoutParams lp =
                (ViewGroup.MarginLayoutParams) close.getLayoutParams();
        lp.setMarginStart(marginStart);
        close.setLayoutParams(lp);
    }

    private static void measure(View root, int width) {
        final ViewGroup.LayoutParams lp = root.getLayoutParams();
        lp.width = width;
        root.setLayoutParams(lp);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(lp.height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, lp.height);
    }

    private static void setRtl(TabView tab) {
        tab.parent.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        tab.root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        tab.root.forceLayout();
    }

    private static void assertCentered(TabView tab, int width) {
        final int center = tab.title.getLeft() + tab.title.getWidth() / 2;
        assertTrue("inactive label centre " + center + " is not within 1px of " + width / 2,
                Math.abs(center - width / 2) <= 1);
    }

    private static TabView inflateTab(Context context) {
        final FrameLayout parent = new FrameLayout(context);
        final View root = LayoutInflater.from(context)
                .inflate(R.layout.item_session_tab, parent, false);
        parent.addView(root);
        return new TabView(parent, root,
                root.findViewById(R.id.session_tab_title),
                root.findViewById(R.id.session_tab_close));
    }

    private static Context themedContext() {
        return new android.view.ContextThemeWrapper(
                InstrumentationRegistry.getInstrumentation().getTargetContext(),
                R.style.Theme_TermuxActivity_DayNight_NoActionBar);
    }

    private static int paddingStart(int dimenRes) {
        return dimen(themedContext(), dimenRes);
    }

    private static int dimen(Context context, int dimenRes) {
        return context.getResources().getDimensionPixelSize(dimenRes);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static final class TabView {
        final FrameLayout parent;
        final View root;
        final TextView title;
        final ImageButton close;

        TabView(FrameLayout parent, View root, TextView title, ImageButton close) {
            this.parent = parent;
            this.root = root;
            this.title = title;
            this.close = close;
        }
    }
}
