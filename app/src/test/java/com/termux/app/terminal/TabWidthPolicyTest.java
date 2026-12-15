package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;
import com.termux.app.terminal.tabs.TabWidthPolicy;

/** Pure width arithmetic for the stable tab strip. */
public class TabWidthPolicyTest {

    private static final int PAD_START_SINGLE = 8;
    private static final int PAD_START_DOUBLE = 12;
    private static final int PAD_END = 4;
    private static final int GAP = 4;
    private static final int CLOSE = 20;
    private static final int STATUS_SIZE = 12;
    private static final int STATUS_FINISHED_SIZE = 8;
    private static final int BASE_MAX = 100;

    private static int stableWidth(int padStart, int naturalWidth, boolean truncated) {
        int content = TabWidthPolicy.contentWidth(truncated, naturalWidth, BASE_MAX);
        return TabWidthPolicy.stableWidth(padStart, PAD_END, GAP, CLOSE, content);
    }

    @Test
    public void emptyTitleHasMinimumStableWidth() {
        Assert.assertEquals(36, stableWidth(PAD_START_SINGLE, 0, false));
        Assert.assertEquals(40, stableWidth(PAD_START_DOUBLE, 0, false));
    }

    @Test
    public void shortTitleUsesNaturalWidthPlusCloseFootprint() {
        Assert.assertEquals(76, stableWidth(PAD_START_SINGLE, 40, false));
        Assert.assertEquals(80, stableWidth(PAD_START_DOUBLE, 40, false));
        Assert.assertEquals(135, stableWidth(PAD_START_SINGLE, 99, false));
        Assert.assertEquals(139, stableWidth(PAD_START_DOUBLE, 99, false));
    }

    @Test
    public void titleAtBaseCapMatchesTruncatedMaximum() {
        Assert.assertEquals(136, stableWidth(PAD_START_SINGLE, 100, false));
        Assert.assertEquals(140, stableWidth(PAD_START_DOUBLE, 100, false));
        Assert.assertEquals(136, stableWidth(PAD_START_SINGLE, 101, true));
        Assert.assertEquals(140, stableWidth(PAD_START_DOUBLE, 101, true));
    }

    @Test
    public void truncatedContentIsClampedToBaseCap() {
        Assert.assertEquals(BASE_MAX,
                TabWidthPolicy.contentWidth(true, 40, BASE_MAX));
        Assert.assertEquals(99,
                TabWidthPolicy.contentWidth(false, 99, BASE_MAX));
        Assert.assertEquals(BASE_MAX,
                TabWidthPolicy.contentWidth(false, 101, BASE_MAX));
    }

    @Test
    public void selectedShortTabUsesNaturalTitleAndCloseGap() {
        int content = 40;
        int width = stableWidth(PAD_START_DOUBLE, content, false);
        int title = TabWidthPolicy.selectedTitleWidth(false, content, BASE_MAX, GAP);
        int closeMargin = TabWidthPolicy.selectedCloseMargin(false, GAP);

        Assert.assertEquals(content, title);
        Assert.assertEquals(GAP, closeMargin);
        Assert.assertEquals(width,
                PAD_START_DOUBLE + title + closeMargin + CLOSE + PAD_END);
    }

    @Test
    public void inactiveShortTabKeepsNaturalTitleInsideFixedRoot() {
        for (int padStart : new int[]{PAD_START_SINGLE, PAD_START_DOUBLE}) {
            for (int content : new int[]{0, 1, 40, 99, 100}) {
                int width = stableWidth(padStart, content, false);
                int selectedTitle = TabWidthPolicy.selectedTitleWidth(false, content,
                        BASE_MAX, GAP);
                int selectedRoot = padStart + selectedTitle
                        + TabWidthPolicy.selectedCloseMargin(false, GAP) + CLOSE + PAD_END;
                int inactiveTitle = TabWidthPolicy.inactiveTitleWidth(false, width,
                        padStart, content);

                // The root keeps the selected width; the inactive title does not have to fill
                // it because the root's horizontal gravity distributes the slack.
                Assert.assertEquals(width, selectedRoot);
                Assert.assertEquals(width,
                        TabWidthPolicy.stableWidth(padStart, PAD_END, GAP, CLOSE, content));
                Assert.assertEquals(content, inactiveTitle);
                Assert.assertTrue(width >= 2 * padStart + inactiveTitle);
            }
        }
    }

    @Test
    public void truncatedTabFillsInnerWidthInBothStates() {
        int width = stableWidth(PAD_START_DOUBLE, 200, true);
        int selectedTitle = TabWidthPolicy.selectedTitleWidth(true, BASE_MAX,
                BASE_MAX, GAP);
        int inactiveTitle = TabWidthPolicy.inactiveTitleWidth(true, width,
                PAD_START_DOUBLE, BASE_MAX);

        Assert.assertEquals(104, selectedTitle);
        Assert.assertEquals(0, TabWidthPolicy.selectedCloseMargin(true, GAP));
        Assert.assertEquals(width,
                PAD_START_DOUBLE + selectedTitle + CLOSE + PAD_END);
        Assert.assertEquals(width,
                2 * PAD_START_DOUBLE + inactiveTitle);
        Assert.assertEquals(116, inactiveTitle);
    }

    @Test
    public void singleLineTruncatedTabFillsInnerWidthInBothStates() {
        int width = stableWidth(PAD_START_SINGLE, 200, true);
        int selectedTitle = TabWidthPolicy.selectedTitleWidth(true, BASE_MAX,
                BASE_MAX, GAP);
        int inactiveTitle = TabWidthPolicy.inactiveTitleWidth(true, width,
                PAD_START_SINGLE, BASE_MAX);

        Assert.assertEquals(width,
                PAD_START_SINGLE + selectedTitle + CLOSE + PAD_END);
        Assert.assertEquals(width,
                2 * PAD_START_SINGLE + inactiveTitle);
        Assert.assertEquals(120, inactiveTitle);
    }

    @Test
    public void titleStartMatchesTheCenteredGroupInBothDirections() {
        int width = stableWidth(PAD_START_DOUBLE, 40, false);
        int title = TabWidthPolicy.selectedTitleWidth(false, 40, BASE_MAX, GAP);
        int margin = TabWidthPolicy.selectedCloseMargin(false, GAP);

        // Selected: the title starts at the leading inset in LTR, and the close footprint sits
        // on the leading side in RTL, so the title moves to the opposite edge.
        Assert.assertEquals(PAD_START_DOUBLE, TabWidthPolicy.titleStart(false, width,
                PAD_START_DOUBLE, PAD_END, title, margin, CLOSE, true));
        Assert.assertEquals(width - PAD_START_DOUBLE - title, TabWidthPolicy.titleStart(true,
                width, PAD_START_DOUBLE, PAD_END, title, margin, CLOSE, true));

        // Inactive: the root mirrors the start inset on the end, so the title centres on the
        // root in both directions.
        int inactive = TabWidthPolicy.inactiveTitleWidth(false, width, PAD_START_DOUBLE, 40);
        int centred = (width - inactive) / 2;
        Assert.assertEquals(centred, TabWidthPolicy.titleStart(false, width,
                PAD_START_DOUBLE, PAD_START_DOUBLE, inactive, 0, CLOSE, false));
        Assert.assertEquals(centred, TabWidthPolicy.titleStart(true, width,
                PAD_START_DOUBLE, PAD_START_DOUBLE, inactive, 0, CLOSE, false));
    }

    @Test
    public void titleStartForTruncatedTitlesFillsTheInnerWidth() {
        int width = stableWidth(PAD_START_DOUBLE, 200, true);
        int selected = TabWidthPolicy.selectedTitleWidth(true, BASE_MAX, BASE_MAX, GAP);
        int inactive = TabWidthPolicy.inactiveTitleWidth(true, width, PAD_START_DOUBLE,
                BASE_MAX);

        Assert.assertEquals(PAD_START_DOUBLE, TabWidthPolicy.titleStart(false, width,
                PAD_START_DOUBLE, PAD_END, selected, 0, CLOSE, true));
        Assert.assertEquals(width - PAD_START_DOUBLE - selected, TabWidthPolicy.titleStart(true,
                width, PAD_START_DOUBLE, PAD_END, selected, 0, CLOSE, true));
        Assert.assertEquals(PAD_START_DOUBLE, TabWidthPolicy.titleStart(false, width,
                PAD_START_DOUBLE, PAD_START_DOUBLE, inactive, 0, CLOSE, false));
        Assert.assertEquals(width - PAD_START_DOUBLE - inactive, TabWidthPolicy.titleStart(true,
                width, PAD_START_DOUBLE, PAD_START_DOUBLE, inactive, 0, CLOSE, false));
    }

    @Test
    public void statusBookendMirrorsTheCloseButtonSlot() {
        int footprint = TabWidthPolicy.statusFootprint(PAD_END, CLOSE, GAP);
        int dotInset = PAD_END + (CLOSE - STATUS_SIZE) / 2;
        int dotRightGap = footprint - dotInset - STATUS_SIZE;
        int closeVisibleGap = GAP + (CLOSE - STATUS_SIZE) / 2;

        Assert.assertEquals(28, footprint);
        Assert.assertEquals(8, dotInset);
        Assert.assertEquals(12, STATUS_SIZE);
        Assert.assertEquals(closeVisibleGap, dotRightGap);
    }

    @Test
    public void finishedStatusDotIsSmallerAndSharesTheRunningCentre() {
        int runningInset = PAD_END + (CLOSE - STATUS_SIZE) / 2;
        int finishedInset = PAD_END + (CLOSE - STATUS_FINISHED_SIZE) / 2;

        // The finished dot is 1.5x smaller than the running spinner.
        Assert.assertEquals(STATUS_SIZE, STATUS_FINISHED_SIZE * 3 / 2);
        Assert.assertEquals(8, runningInset);
        Assert.assertEquals(10, finishedInset);
        // Both inks keep the same centre and the same title start, so a running -> finished
        // transition only changes the ink, never the tab geometry.
        Assert.assertEquals(runningInset + STATUS_SIZE / 2,
                finishedInset + STATUS_FINISHED_SIZE / 2);
        Assert.assertEquals(28, TabWidthPolicy.statusFootprint(PAD_END, CLOSE, GAP));
    }

    @Test
    public void inactiveStatusSlotShiftsShortTitleWithoutChangingItsWidth() {
        for (int padStart : new int[]{PAD_START_SINGLE, PAD_START_DOUBLE}) {
            int width = stableWidth(padStart, 40, false);
            TabWidthPolicy.Geometry geometry = TabWidthPolicy.measure(false, false, 40,
                    BASE_MAX, padStart, PAD_END, GAP, CLOSE, true);

            Assert.assertEquals(width, geometry.stableWidth);
            Assert.assertEquals(40, geometry.inactiveTitleWidth);
            Assert.assertEquals(TabWidthPolicy.statusFootprint(PAD_END, CLOSE, GAP),
                    geometry.inactiveTitleStart);
            Assert.assertEquals(padStart, geometry.selectedTitleStart);
        }
    }

    @Test
    public void inactiveStatusSlotKeepsTheSelectedTruncationCut() {
        for (int padStart : new int[]{PAD_START_SINGLE, PAD_START_DOUBLE}) {
            int width = stableWidth(padStart, 200, true);
            TabWidthPolicy.Geometry geometry = TabWidthPolicy.measure(false, true, 200,
                    BASE_MAX, padStart, PAD_END, GAP, CLOSE, true);

            Assert.assertEquals(width, geometry.stableWidth);
            Assert.assertEquals(geometry.selectedTitleWidth, geometry.inactiveTitleWidth);
            Assert.assertEquals(TabWidthPolicy.statusFootprint(PAD_END, CLOSE, GAP),
                    geometry.inactiveTitleStart);
            Assert.assertTrue(geometry.inactiveTitleStart + geometry.inactiveTitleWidth + PAD_END
                    <= width);
        }
    }

    @Test
    public void statusSlotMirrorsInRtl() {
        int width = stableWidth(PAD_START_SINGLE, 40, false);
        TabWidthPolicy.Geometry geometry = TabWidthPolicy.measure(true, false, 40,
                BASE_MAX, PAD_START_SINGLE, PAD_END, GAP, CLOSE, true);
        int footprint = TabWidthPolicy.statusFootprint(PAD_END, CLOSE, GAP);

        Assert.assertEquals(width - footprint - geometry.inactiveTitleWidth,
                geometry.inactiveTitleStart);
    }

    @Test
    public void stableWidthDoesNotDependOnSelection() {
        for (int natural : new int[]{0, 1, 40, 99, 100, 101, 200}) {
            boolean truncated = natural > BASE_MAX;
            int widthSingle = stableWidth(PAD_START_SINGLE, natural, truncated);
            int widthDouble = stableWidth(PAD_START_DOUBLE, natural, truncated);

            Assert.assertEquals(widthSingle,
                    TabWidthPolicy.stableWidth(PAD_START_SINGLE, PAD_END, GAP, CLOSE,
                            TabWidthPolicy.contentWidth(truncated, natural, BASE_MAX)));
            Assert.assertEquals(widthDouble,
                    TabWidthPolicy.stableWidth(PAD_START_DOUBLE, PAD_END, GAP, CLOSE,
                            TabWidthPolicy.contentWidth(truncated, natural, BASE_MAX)));
        }
    }
}
