package com.constsowobridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.awt.Rectangle;
import java.util.Optional;
import org.junit.Test;

public class StageDockControllerTest
{
    @Test
    public void selectedVisibleFrontmostWithValidBoundsDocksToFront()
    {
        StageDockController.StageSnapshot snapshot = new StageDockController.StageSnapshot(
            7L, true, true, true, false, 240, 48, 1200, 820);

        StageDockController.DockAction action = StageDockController.decide(snapshot, true);

        assertEquals(StageDockController.DockAction.Kind.DOCK_FRONT, action.getKind());
        assertEquals(new Rectangle(240, 48, 1200, 820), action.getBounds());
        assertTrue(action.isAlwaysOnTop());
        assertTrue(action.isToFront());
        assertFalse(action.isToBack());
    }

    @Test
    public void switchingToAnotherSessionParksBehindWithoutHiding()
    {
        StageDockController.StageSnapshot snapshot = new StageDockController.StageSnapshot(
            7L, false, true, true, false, 240, 48, 1200, 820);

        StageDockController.DockAction action = StageDockController.decide(snapshot, true);

        assertEquals(StageDockController.DockAction.Kind.PARK_BACK, action.getKind());
        assertNull(action.getBounds());
        assertFalse(action.isAlwaysOnTop());
        assertFalse(action.isToFront());
        assertTrue(action.isToBack());
    }

    @Test
    public void switchingToAnotherMacAppReleasesAlwaysOnTopWithoutToBack()
    {
        StageDockController.StageSnapshot selectedNotFront = new StageDockController.StageSnapshot(
            7L, true, true, false, false, 240, 48, 1200, 820);
        StageDockController.DockAction action1 = StageDockController.decide(selectedNotFront, true);

        assertEquals(StageDockController.DockAction.Kind.RELEASE_TOP, action1.getKind());
        assertNull(action1.getBounds());
        assertFalse(action1.isAlwaysOnTop());
        assertFalse(action1.isToBack());

        StageDockController.StageSnapshot unselectedNotFront = new StageDockController.StageSnapshot(
            7L, false, true, false, false, 240, 48, 1200, 820);
        StageDockController.DockAction action2 = StageDockController.decide(unselectedNotFront, true);

        assertEquals(StageDockController.DockAction.Kind.RELEASE_TOP, action2.getKind());
        assertFalse(action2.isToBack());
    }

    @Test
    public void nativeFullscreenReleasesAlwaysOnTopAndLeavesBoundsUntouched()
    {
        StageDockController.StageSnapshot snapshot = new StageDockController.StageSnapshot(
            7L, true, true, true, true, 0, 0, 1920, 1080);

        StageDockController.DockAction action = StageDockController.decide(snapshot, true);

        assertEquals(StageDockController.DockAction.Kind.RELEASE_TOP, action.getKind());
        assertNull(action.getBounds());
        assertFalse(action.isAlwaysOnTop());
        assertFalse(action.isToBack());
    }

    @Test
    public void dockingDisabledReleasesAlwaysOnTopAndLeavesBoundsUntouched()
    {
        StageDockController.StageSnapshot snapshot = new StageDockController.StageSnapshot(
            7L, true, true, true, false, 100, 100, 1000, 700);

        StageDockController.DockAction action = StageDockController.decide(snapshot, false);

        assertEquals(StageDockController.DockAction.Kind.RELEASE_TOP, action.getKind());
        assertNull(action.getBounds());
        assertFalse(action.isAlwaysOnTop());
    }

    @Test
    public void zeroOrNegativeDimensionsAreIgnored()
    {
        StageDockController.StageSnapshot zeroWidth = new StageDockController.StageSnapshot(
            7L, true, true, true, false, 100, 100, 0, 700);
        assertEquals(StageDockController.DockAction.Kind.NONE, StageDockController.decide(zeroWidth, true).getKind());

        StageDockController.StageSnapshot negHeight = new StageDockController.StageSnapshot(
            7L, true, true, true, false, 100, 100, 800, -5);
        assertEquals(StageDockController.DockAction.Kind.NONE, StageDockController.decide(negHeight, true).getKind());
    }

    @Test
    public void hiddenMuxReleasesAlwaysOnTop()
    {
        StageDockController.StageSnapshot hidden = new StageDockController.StageSnapshot(
            7L, true, false, true, false, 100, 100, 800, 600);
        assertEquals(StageDockController.DockAction.Kind.RELEASE_TOP, StageDockController.decide(hidden, true).getKind());
    }

    @Test
    public void parseJsonParsesValidSnapshotAndRejectsMalformedInput()
    {
        String line = "{\"session_id\":42,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
            + "\"native_fullscreen\":false,\"x\":-10,\"y\":32,\"width\":1440,\"height\":900}";
        Optional<StageDockController.StageSnapshot> parsed = StageDockController.parseJson(line);
        assertTrue(parsed.isPresent());
        StageDockController.StageSnapshot snapshot = parsed.get();
        assertEquals(42L, snapshot.getSessionId());
        assertTrue(snapshot.isSelected());
        assertTrue(snapshot.isMuxVisible());
        assertTrue(snapshot.isMuxFrontmost());
        assertFalse(snapshot.isNativeFullscreen());
        assertEquals(-10, snapshot.getX());
        assertEquals(32, snapshot.getY());
        assertEquals(1440, snapshot.getWidth());
        assertEquals(900, snapshot.getHeight());

        assertFalse(StageDockController.parseJson(null).isPresent());
        assertFalse(StageDockController.parseJson("").isPresent());
        assertFalse(StageDockController.parseJson("not json").isPresent());
        assertFalse(StageDockController.parseJson("[1,2,3]").isPresent());
        assertFalse(StageDockController.parseJson("{\"error\":{\"code\":\"not_found\"}}").isPresent());
    }
}
