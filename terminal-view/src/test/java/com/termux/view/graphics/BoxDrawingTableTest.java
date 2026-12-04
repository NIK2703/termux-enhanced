package com.termux.view.graphics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class BoxDrawingTableTest {

    @Test
    public void containsEveryTableDrivenBoxGlyph() {
        int count = 0;
        for (int[] rows : BoxDrawingTable.TABLE) {
            if (rows != null) count++;
        }
        assertEquals(109, count);
    }

    @Test
    public void dashArcAndDiagonalGlyphsAreProceduralExceptions() {
        assertNull(BoxDrawingTable.rows(0x2504));
        assertNull(BoxDrawingTable.rows(0x254C));
        assertNull(BoxDrawingTable.rows(0x256D));
        assertNull(BoxDrawingTable.rows(0x2571));
    }

    @Test
    public void everyStoredGlyphHasFiveRowsAndNonZeroBits() {
        for (int index = 0; index < BoxDrawingTable.TABLE.length; index++) {
            final int[] rows = BoxDrawingTable.TABLE[index];
            if (rows == null) continue;
            assertNotNull(rows);
            assertEquals(5, rows.length);
            boolean any = false;
            for (int row : rows) {
                assertTrue("U+" + Integer.toHexString(0x2500 + index),
                    row >= 0 && row <= 31);
                any |= row != 0;
            }
            assertTrue("empty bitmap for U+" + Integer.toHexString(0x2500 + index), any);
        }
    }

    @Test
    public void spotChecksMatchVteBitmaps() {
        assertEquals(31, BoxDrawingTable.rows(0x2500)[2]);
        assertEquals(31, BoxDrawingTable.rows(0x2501)[1]);
        assertEquals(4, BoxDrawingTable.rows(0x2502)[0]);
        assertEquals(14, BoxDrawingTable.rows(0x2503)[0]);
        assertEquals(0, BoxDrawingTable.rows(0x250C)[0]);
        assertEquals(7, BoxDrawingTable.rows(0x250C)[2]);
    }
}
