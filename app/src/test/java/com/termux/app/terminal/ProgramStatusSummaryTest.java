package com.termux.app.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.termux.app.terminal.shared.ProgramStatusSummary;
import com.termux.terminal.ProgramStatusRecord;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.Collections;

/**
 * Pure priority rules for the OSC 7501 tab indicator. The record type is constructed through
 * reflection because the production constructor intentionally belongs to the native snapshot
 * parser.
 */
public final class ProgramStatusSummaryTest {

    @Test
    public void emptyRecordsHaveNoTabStatus() {
        assertNull(ProgramStatusSummary.mostUrgent(Collections.emptyList(), 0L));
        assertNull(ProgramStatusSummary.mostUrgent(null, 0L));
    }

    @Test
    public void blockedChildWinsOverWorkingRoot() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "working", null, 30L),
            record("deploy", "blocked", "permission", 20L)
        ), 0L);

        assertStatus(status, "blocked", "permission");
    }

    @Test
    public void blockedWinsOverErrorAndDone() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "error", null, 40L),
            record("build", "done", null, 50L),
            record("deploy", "blocked", "question", 10L)
        ), 0L);

        assertStatus(status, "blocked", "question");
    }

    @Test
    public void unseenDoneWinsOverWorking() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "working", null, 40L),
            record("test", "done", null, 30L)
        ), 0L);

        assertStatus(status, "done", null);
    }

    @Test
    public void seenDoneIsIgnored() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "done", null, 30L),
            record("build", "working", null, 20L)
        ), 30L);

        assertStatus(status, "working", null);
    }

    @Test
    public void onlySeenDoneFallsBackToCommandStatus() {
        assertNull(ProgramStatusSummary.mostUrgent(Collections.singletonList(
            record("", "done", null, 30L)
        ), 30L));
    }

    @Test
    public void seenErrorIsIgnored() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "error", null, 30L),
            record("build", "working", null, 20L)
        ), 30L);

        assertStatus(status, "working", null);
    }

    @Test
    public void onlySeenErrorFallsBackToCommandStatus() {
        assertNull(ProgramStatusSummary.mostUrgent(Collections.singletonList(
            record("", "error", null, 30L)
        ), 30L));
    }

    @Test
    public void completionDetectionCoversBothResultsOnlyWhileUnseen() {
        final java.util.List<ProgramStatusRecord> records = Arrays.asList(
            record("ok", "done", null, 30L),
            record("failed", "error", null, 40L),
            record("busy", "working", null, 50L),
            record("idle", "idle", null, 60L)
        );

        assertTrue(ProgramStatusSummary.hasUnseenCompletion(records, 0L));
        assertTrue(ProgramStatusSummary.hasUnseenCompletion(records, 35L));
        assertFalse(ProgramStatusSummary.hasUnseenCompletion(records, 40L));
        assertFalse(ProgramStatusSummary.hasUnseenCompletion(
            Collections.emptyList(), 0L));
        assertTrue(ProgramStatusSummary.isCompletionState("done"));
        assertTrue(ProgramStatusSummary.isCompletionState("error"));
        assertFalse(ProgramStatusSummary.isCompletionState("working"));
        assertFalse(ProgramStatusSummary.isCompletionState("blocked"));
        assertFalse(ProgramStatusSummary.isCompletionState("idle"));
    }

    @Test
    public void unseenIdleIsTheFallbackAfterSeenDone() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "done", null, 30L),
            record("idle", "idle", null, 40L)
        ), 30L);

        assertStatus(status, "idle", null);
    }

    @Test
    public void seenIdleIsIgnored() {
        assertNull(ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "done", null, 30L),
            record("idle", "idle", null, 10L)
        ), 30L));
        assertNull(ProgramStatusSummary.mostUrgent(Collections.singletonList(
            record("idle", "idle", null, 40L)
        ), 40L));
    }


    @Test
    public void seenBlockedIsIgnored() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "blocked", "question", 30L),
            record("build", "working", null, 20L)
        ), 30L);

        assertStatus(status, "working", null);
    }

    @Test
    public void onlySeenBlockedFallsBackToCommandStatus() {
        assertNull(ProgramStatusSummary.mostUrgent(Collections.singletonList(
            record("", "blocked", "permission", 30L)
        ), 30L));
    }

    @Test
    public void updatedBlockedAppearsAgain() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("", "blocked", "permission", 30L),
            record("build", "working", null, 20L)
        ), 29L);

        assertStatus(status, "blocked", "permission");
    }

    @Test
    public void dismissibleDetectionIncludesBlockedOnlyWhileUnseen() {
        final java.util.List<ProgramStatusRecord> records = Arrays.asList(
            record("blocked", "blocked", "question", 30L),
            record("busy", "working", null, 40L)
        );

        assertTrue(ProgramStatusSummary.hasUnseenDismissibleStatus(records, 0L));
        assertTrue(ProgramStatusSummary.hasUnseenDismissibleStatus(records, 29L));
        assertFalse(ProgramStatusSummary.hasUnseenDismissibleStatus(records, 30L));
        assertTrue(ProgramStatusSummary.isDismissibleState("blocked"));
        assertTrue(ProgramStatusSummary.isDismissibleState("done"));
        assertTrue(ProgramStatusSummary.isDismissibleState("error"));
        assertTrue(ProgramStatusSummary.isDismissibleState("idle"));
        assertFalse(ProgramStatusSummary.isDismissibleState("working"));
    }

    @Test
    public void newestRecordWinsWithinTheSameUrgency() {
        final ProgramStatusSummary.Status status = ProgramStatusSummary.mostUrgent(Arrays.asList(
            record("old", "blocked", "permission", 20L),
            record("new", "blocked", "question", 40L)
        ), 0L);

        assertStatus(status, "blocked", "question");
    }

    private static void assertStatus(ProgramStatusSummary.Status status,
                                     String state, String kind) {
        assertEquals(state, status.state);
        assertEquals(kind, status.kind);
    }

    private static ProgramStatusRecord record(String id, String state, String kind, long updated) {
        try {
            final Constructor<ProgramStatusRecord> constructor =
                ProgramStatusRecord.class.getDeclaredConstructor(
                    String.class, String.class, String.class, int.class, long.class,
                    String.class, String.class, String.class);
            constructor.setAccessible(true);
            return constructor.newInstance(id, state, kind, -1, updated, null, null, null);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("Could not build a ProgramStatusRecord for the test", error);
        }
    }
}
