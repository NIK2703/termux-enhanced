package com.termux.app.terminal.shared;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class Osc133TabFilterTest {

    @Test
    public void notificationsStatusesAndScrollbarMarksAreIndependent() {
        Osc133TabFilter notificationsOnly = new Osc133TabFilter("Build", true, false, false);
        Osc133TabFilter statusesOnly = new Osc133TabFilter("Build", false, true, false);
        Osc133TabFilter scrollbarMarksOnly = new Osc133TabFilter("Build", false, false, true);

        assertTrue(notificationsOnly.matches("Build failed", Osc133TabFilter.Effect.NOTIFICATIONS));
        assertFalse(notificationsOnly.matches("Build failed", Osc133TabFilter.Effect.STATUSES));
        assertFalse(notificationsOnly.matches("Build failed",
            Osc133TabFilter.Effect.SCROLLBAR_MARKS));
        assertTrue(statusesOnly.matches("Build failed", Osc133TabFilter.Effect.STATUSES));
        assertFalse(statusesOnly.matches("Build failed", Osc133TabFilter.Effect.NOTIFICATIONS));
        assertFalse(statusesOnly.matches("Build failed", Osc133TabFilter.Effect.SCROLLBAR_MARKS));
        assertTrue(scrollbarMarksOnly.matches("Build failed",
            Osc133TabFilter.Effect.SCROLLBAR_MARKS));
        assertFalse(scrollbarMarksOnly.matches("Build failed",
            Osc133TabFilter.Effect.NOTIFICATIONS));
        assertFalse(scrollbarMarksOnly.matches("Build failed", Osc133TabFilter.Effect.STATUSES));
    }

    @Test
    public void prefixHasToBeAtTheStart() {
        Osc133TabFilter filter = new Osc133TabFilter("Build", true, true, false);

        assertTrue(filter.matches("Build failed", Osc133TabFilter.Effect.STATUSES));
        assertFalse(filter.matches("The Build failed", Osc133TabFilter.Effect.STATUSES));
        assertFalse(filter.matches(null, Osc133TabFilter.Effect.STATUSES));
    }

    @Test
    public void prefixIsTrimmed() {
        Osc133TabFilter filter = new Osc133TabFilter("  Build  ", true, false, false);

        assertEquals("Build", filter.getPrefix());
        assertTrue(filter.matches("Build failed", Osc133TabFilter.Effect.NOTIFICATIONS));
    }

    @Test
    public void inactiveRuleMatchesNothing() {
        Osc133TabFilter emptyPrefix = new Osc133TabFilter("   ", true, true, true);
        Osc133TabFilter noEffects = new Osc133TabFilter("Build", false, false, false);

        assertFalse(emptyPrefix.matches("Build failed", Osc133TabFilter.Effect.STATUSES));
        assertFalse(noEffects.matches("Build failed", Osc133TabFilter.Effect.NOTIFICATIONS));
    }

    @Test
    public void serializationRoundTrips() {
        List<Osc133TabFilter> filters = Arrays.asList(
            new Osc133TabFilter("Build", true, false, false),
            new Osc133TabFilter("ssh ", false, true, false),
            new Osc133TabFilter("Marks", false, false, true),
            new Osc133TabFilter("a\"b\\c", true, true, true));

        assertEquals(filters, Osc133TabFilter.parse(Osc133TabFilter.serialize(filters)));
    }

    @Test
    public void parseSkipsInactiveAndCorruptRules() {
        String serialized = "[{\"prefix\":\"Build\",\"notifications\":true},"
            + "{\"prefix\":\" \",\"statuses\":true},"
            + "{\"prefix\":\"Marks\",\"scrollbarMarks\":true},"
            + "{\"prefix\":\"NoEffects\"},"
            + "42]";

        List<Osc133TabFilter> filters = Osc133TabFilter.parse(serialized);
        assertEquals(2, filters.size());
        assertEquals("Build", filters.get(0).getPrefix());
        assertTrue(filters.get(0).excludesNotifications());
        assertFalse(filters.get(0).excludesStatuses());
        assertFalse(filters.get(0).excludesScrollbarMarks());
        assertEquals("Marks", filters.get(1).getPrefix());
        assertTrue(filters.get(1).excludesScrollbarMarks());
        assertFalse(filters.get(1).excludesNotifications());
        assertFalse(filters.get(1).excludesStatuses());

        assertTrue(Osc133TabFilter.parse("not a json array").isEmpty());
        assertTrue(Osc133TabFilter.parse("").isEmpty());
        assertTrue(Osc133TabFilter.parse(null).isEmpty());
    }
}
