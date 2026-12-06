package com.termux.app.terminal;

import android.content.Context;
import android.content.SharedPreferences;

import com.termux.app.TermuxAppConstants;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.ConscryptMode;
import com.termux.app.terminal.shared.TabPanelOverTerminalMode;

/** Pins the three-state over-terminal setting, including its migration from a boolean. */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TabPanelOverTerminalModeTest {

    private static final String KEY = TermuxAppConstants.Preferences.TAB_PANEL_OVER_TERMINAL;

    private SharedPreferences prefs;

    @Before
    public void setUp() {
        prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("tab_panel_over_terminal_mode_test", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
    }

    @Test
    public void legacyTrueMigratesToOn() {
        prefs.edit().putBoolean(KEY, true).commit();

        Assert.assertEquals(TabPanelOverTerminalMode.ON, TabPanelOverTerminalMode.read(prefs));
        Assert.assertEquals(TabPanelOverTerminalMode.ON, prefs.getString(KEY, null));
    }

    @Test
    public void legacyFalseMigratesToOff() {
        prefs.edit().putBoolean(KEY, false).commit();

        Assert.assertEquals(TabPanelOverTerminalMode.OFF, TabPanelOverTerminalMode.read(prefs));
        Assert.assertEquals(TabPanelOverTerminalMode.OFF, prefs.getString(KEY, null));
    }

    @Test
    public void validModesAreReadBack() {
        prefs.edit().putString(KEY, TabPanelOverTerminalMode.LANDSCAPE).commit();

        Assert.assertEquals(TabPanelOverTerminalMode.LANDSCAPE,
            TabPanelOverTerminalMode.read(prefs));
    }

    @Test
    public void unknownValueFallsBackToOff() {
        prefs.edit().putString(KEY, "bogus").commit();

        Assert.assertEquals(TabPanelOverTerminalMode.OFF, TabPanelOverTerminalMode.read(prefs));
    }

    @Test
    public void writeNormalizesUnknownValues() {
        TabPanelOverTerminalMode.write(prefs, "bogus");

        Assert.assertEquals(TabPanelOverTerminalMode.OFF, prefs.getString(KEY, null));
    }

    @Test
    public void nullPreferencesUseTheDefault() {
        Assert.assertEquals(TabPanelOverTerminalMode.OFF, TabPanelOverTerminalMode.read(null));
    }

    @Test
    public void enabledDependsOnModeAndOrientation() {
        Assert.assertTrue(TabPanelOverTerminalMode.isEnabled(TabPanelOverTerminalMode.ON, false));
        Assert.assertTrue(TabPanelOverTerminalMode.isEnabled(TabPanelOverTerminalMode.ON, true));
        Assert.assertFalse(TabPanelOverTerminalMode.isEnabled(TabPanelOverTerminalMode.LANDSCAPE, false));
        Assert.assertTrue(TabPanelOverTerminalMode.isEnabled(TabPanelOverTerminalMode.LANDSCAPE, true));
        Assert.assertFalse(TabPanelOverTerminalMode.isEnabled(TabPanelOverTerminalMode.OFF, true));
    }
}
