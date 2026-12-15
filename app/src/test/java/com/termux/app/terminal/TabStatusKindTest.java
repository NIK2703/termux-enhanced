package com.termux.app.terminal;

import static org.junit.Assert.assertEquals;

import com.termux.terminal.TabStatusKind;
import com.termux.terminal.TerminalSession;

import org.junit.Test;

/** Both status protocols resolve into the same visual states. */
public final class TabStatusKindTest {

    @Test
    public void osc7501StatesMapToSharedKinds() {
        assertEquals(TabStatusKind.WORKING, TabStatusKind.fromProgramState("working"));
        assertEquals(TabStatusKind.BLOCKED, TabStatusKind.fromProgramState("blocked"));
        assertEquals(TabStatusKind.ERROR, TabStatusKind.fromProgramState("error"));
        assertEquals(TabStatusKind.DONE, TabStatusKind.fromProgramState("done"));
        assertEquals(TabStatusKind.IDLE, TabStatusKind.fromProgramState("idle"));
        assertEquals(TabStatusKind.NONE, TabStatusKind.fromProgramState("clear"));
        assertEquals(TabStatusKind.NONE, TabStatusKind.fromProgramState(null));
    }

    @Test
    public void osc133StatesMapToSharedKinds() {
        assertEquals(TabStatusKind.WORKING,
            TabStatusKind.fromCommandStatus(TerminalSession.GHOSTTY_COMMAND_STATUS_RUNNING));
        assertEquals(TabStatusKind.DONE,
            TabStatusKind.fromCommandStatus(TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS));
        assertEquals(TabStatusKind.ERROR,
            TabStatusKind.fromCommandStatus(TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR));
        assertEquals(TabStatusKind.IDLE,
            TabStatusKind.fromCommandStatus(TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED));
        assertEquals(TabStatusKind.NONE,
            TabStatusKind.fromCommandStatus(TerminalSession.GHOSTTY_COMMAND_STATUS_UNKNOWN));
    }
}
