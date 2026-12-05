package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The visual grid must cover the view exactly while the renderer keeps its natural metrics.
 * These are pure arithmetic checks so they run on the host without a Canvas.
 */
public class TerminalGridGeometryFillTest {

    @Test
    public void fillsBothAxesWithTheIntegerGrid() {
        final TerminalGridGeometry.FillGeometry fill =
                TerminalGridGeometry.fill(1080, 1920, 60, 40, 16.5f, 30f);

        assertNotNull(fill);
        assertEquals(18f, fill.cellWidth, 0.0001f);
        assertEquals(48f, fill.rowHeight, 0.0001f);
        assertEquals(18f / 16.5f, fill.scaleX, 0.0001f);
        assertEquals(48f / 30f, fill.scaleY, 0.0001f);
        assertEquals(1080f, 60 * fill.cellWidth, 0.0001f);
        assertEquals(1920f, 40 * fill.rowHeight, 0.0001f);
    }

    @Test
    public void equalNaturalMetricsProduceUnitScale() {
        final TerminalGridGeometry.FillGeometry fill =
                TerminalGridGeometry.fill(1000, 2000, 80, 50, 12.5f, 40f);

        assertNotNull(fill);
        assertEquals(1f, fill.scaleX, 0.0001f);
        assertEquals(1f, fill.scaleY, 0.0001f);
    }

    @Test
    public void fractionalVisualMetricsStillSumToTheView() {
        final TerminalGridGeometry.FillGeometry fill =
                TerminalGridGeometry.fill(1080, 2400, 81, 47, 13.2f, 50.5f);

        assertNotNull(fill);
        assertEquals(1080f, 81 * fill.cellWidth, 0.0001f);
        assertEquals(2400f, 47 * fill.rowHeight, 0.0001f);
    }

    @Test
    public void visualBoundariesShareEdgesAndCoverTheWholeViewport() {
        final TerminalGridGeometry.FillGeometry fill =
                TerminalGridGeometry.fill(1080, 2400, 81, 47, 13.2f, 50.5f);
        assertNotNull(fill);

        int previous = TerminalGridGeometry.visualBoundary(0f, fill.cellWidth, 0);
        assertEquals(0, previous);
        for (int column = 1; column <= 81; column++) {
            final int boundary = TerminalGridGeometry.visualBoundary(0f, fill.cellWidth, column);
            assertTrue("cell boundaries must not cross", boundary > previous);
            previous = boundary;
        }
        assertEquals(1080, previous);

        previous = TerminalGridGeometry.visualBoundary(0f, fill.rowHeight, 0);
        assertEquals(0, previous);
        for (int row = 1; row <= 47; row++) {
            final int boundary = TerminalGridGeometry.visualBoundary(0f, fill.rowHeight, row);
            assertTrue("row boundaries must not cross", boundary > previous);
            previous = boundary;
        }
        assertEquals(2400, previous);
    }

    @Test
    public void visualBoundaryRoundsTheCumulativeEdgeNotEachCellWidth() {
        // A 9.5px pitch must produce 0, 10, 19, 29, 38. Rounding one cell width and adding it
        // repeatedly would produce 0, 10, 20, 30, 40 and slowly drift away from the view edge.
        assertEquals(0, TerminalGridGeometry.visualBoundary(0f, 9.5f, 0));
        assertEquals(10, TerminalGridGeometry.visualBoundary(0f, 9.5f, 1));
        assertEquals(19, TerminalGridGeometry.visualBoundary(0f, 9.5f, 2));
        assertEquals(29, TerminalGridGeometry.visualBoundary(0f, 9.5f, 3));
        assertEquals(38, TerminalGridGeometry.visualBoundary(0f, 9.5f, 4));
    }

    @Test
    public void viewportGridUsesTheLiveColumnAndRowFormula() {
        assertEquals(65, TerminalGridGeometry.columnsForWidth(1080, 16.5f));
        assertEquals(TerminalGridGeometry.MIN_COLUMNS,
                TerminalGridGeometry.columnsForWidth(30, 16.5f));
        assertEquals(31, TerminalGridGeometry.rowsForHeight(1000, 30, 60));
        assertEquals(TerminalGridGeometry.MIN_ROWS,
                TerminalGridGeometry.rowsForHeight(100, 30, 60));
    }

    @Test
    public void degenerateInputsFallBackInsteadOfProducingNonFiniteScale() {
        assertNull(TerminalGridGeometry.fill(0, 1920, 60, 40, 16.5f, 30f));
        assertNull(TerminalGridGeometry.fill(1080, 0, 60, 40, 16.5f, 30f));
        assertNull(TerminalGridGeometry.fill(1080, 1920, 0, 40, 16.5f, 30f));
        assertNull(TerminalGridGeometry.fill(1080, 1920, 60, 40, 0f, 30f));
        assertNull(TerminalGridGeometry.fill(1080, 1920, 60, 40, 16.5f, 0f));
        assertNull(TerminalGridGeometry.fill(1080, 1920, 60, 40,
                Float.POSITIVE_INFINITY, 30f));
    }
}
