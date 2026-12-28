package com.constsowobridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.runelite.api.GameState;
import org.junit.Test;

public class OwOMuxStateMapperTest
{
    @Test
    public void loggedInWithNoAlertMapsToRunning()
    {
        OwOMuxStateMapper.StatusUpdate update = OwOMuxStateMapper.map(GameState.LOGGED_IN, null, null);
        assertEquals("running", update.getStatus());
        assertEquals("", update.getSubtitle());
    }

    @Test
    public void loggedInWithFiringAlertMapsToNeedsAttentionWithSubtitle()
    {
        OwOMuxStateMapper.StatusUpdate idle = OwOMuxStateMapper.map(GameState.LOGGED_IN, "Idle", null);
        assertEquals("needs_attention", idle.getStatus());
        assertEquals("Idle", idle.getSubtitle());

        OwOMuxStateMapper.StatusUpdate lowHp = OwOMuxStateMapper.map(GameState.LOGGED_IN, "Low HP", idle);
        assertEquals("needs_attention", lowHp.getStatus());
        assertEquals("Low HP", lowHp.getSubtitle());

        OwOMuxStateMapper.StatusUpdate aggro = OwOMuxStateMapper.map(GameState.LOGGED_IN, "Aggro expired", lowHp);
        assertEquals("needs_attention", aggro.getStatus());
        assertEquals("Aggro expired", aggro.getSubtitle());
    }

    @Test
    public void dismissedAlertImmediatelyClearsBackToRunning()
    {
        OwOMuxStateMapper.StatusUpdate firing = OwOMuxStateMapper.map(GameState.LOGGED_IN, "Idle", null);
        OwOMuxStateMapper.StatusUpdate cleared = OwOMuxStateMapper.map(GameState.LOGGED_IN, null, firing);
        assertEquals("running", cleared.getStatus());
        assertEquals("", cleared.getSubtitle());

        OwOMuxStateMapper.StatusUpdate blankCleared = OwOMuxStateMapper.map(GameState.LOGGED_IN, "   ", firing);
        assertEquals("running", blankCleared.getStatus());
        assertEquals("", blankCleared.getSubtitle());
    }

    @Test
    public void loadingPreservesPreviousStatusAndDefaultsToRunning()
    {
        OwOMuxStateMapper.StatusUpdate running = new OwOMuxStateMapper.StatusUpdate("running", "");
        assertEquals(running, OwOMuxStateMapper.map(GameState.LOADING, null, running));

        OwOMuxStateMapper.StatusUpdate attention = new OwOMuxStateMapper.StatusUpdate("needs_attention", "Low HP");
        assertEquals(attention, OwOMuxStateMapper.map(GameState.LOADING, null, attention));

        OwOMuxStateMapper.StatusUpdate initial = OwOMuxStateMapper.map(GameState.LOADING, null, null);
        assertEquals("running", initial.getStatus());
        assertEquals("", initial.getSubtitle());
    }

    @Test
    public void hoppingPreservesLoggedInStatusButNotLoggedOut()
    {
        OwOMuxStateMapper.StatusUpdate running = new OwOMuxStateMapper.StatusUpdate("running", "");
        assertEquals(running, OwOMuxStateMapper.map(GameState.HOPPING, null, running));

        OwOMuxStateMapper.StatusUpdate loggedOut = OwOMuxStateMapper.map(GameState.HOPPING, null, null);
        assertEquals("error", loggedOut.getStatus());
        assertEquals("Logged out", loggedOut.getSubtitle());
    }

    @Test
    public void loggedOutStatesMapToErrorWithLoggedOutSubtitle()
    {
        GameState[] loggedOutStates = {
            GameState.LOGIN_SCREEN,
            GameState.LOGIN_SCREEN_AUTHENTICATOR,
            GameState.CONNECTION_LOST,
            GameState.STARTING,
            GameState.UNKNOWN,
            null
        };

        OwOMuxStateMapper.StatusUpdate previous = new OwOMuxStateMapper.StatusUpdate("running", "");
        for (GameState state : loggedOutStates)
        {
            OwOMuxStateMapper.StatusUpdate update = OwOMuxStateMapper.map(state, "Idle", previous);
            assertEquals("state=" + state, "error", update.getStatus());
            assertEquals("state=" + state, "Logged out", update.getSubtitle());
        }
    }

    @Test
    public void deduplicatorEmitsOnlyOnChangesAndResetsCleanly()
    {
        OwOMuxStateMapper.Deduplicator dedup = new OwOMuxStateMapper.Deduplicator();
        OwOMuxStateMapper.StatusUpdate running = new OwOMuxStateMapper.StatusUpdate("running", "");
        OwOMuxStateMapper.StatusUpdate idle = new OwOMuxStateMapper.StatusUpdate("needs_attention", "Idle");
        OwOMuxStateMapper.StatusUpdate lowHp = new OwOMuxStateMapper.StatusUpdate("needs_attention", "Low HP");
        OwOMuxStateMapper.StatusUpdate error = new OwOMuxStateMapper.StatusUpdate("error", "Logged out");

        assertTrue(dedup.shouldEmit(running));
        assertFalse(dedup.shouldEmit(running));
        assertTrue(dedup.shouldEmit(idle));
        assertFalse(dedup.shouldEmit(idle));
        assertTrue(dedup.shouldEmit(lowHp));
        assertTrue(dedup.shouldEmit(running));
        assertTrue(dedup.shouldEmit(error));
        assertFalse(dedup.shouldEmit(error));

        dedup.reset();
        assertTrue(dedup.shouldEmit(error));
    }
}
