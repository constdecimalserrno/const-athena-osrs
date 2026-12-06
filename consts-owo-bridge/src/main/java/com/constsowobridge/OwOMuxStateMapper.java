package com.constsowobridge;

import java.util.Objects;
import net.runelite.api.GameState;

/**
 * Pure 3-state mapper from RuneLite game state and consts-EXP alert state to OwO Mux session status, plus transition
 * deduplication so owo-mux ctl is only invoked when (status, subtitle) changes.
 */
public final class OwOMuxStateMapper
{
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_NEEDS_ATTENTION = "needs_attention";
    public static final String STATUS_ERROR = "error";
    public static final String SUBTITLE_LOGGED_OUT = "Logged out";

    private static final StatusUpdate RUNNING = new StatusUpdate(STATUS_RUNNING, "");
    private static final StatusUpdate LOGGED_OUT = new StatusUpdate(STATUS_ERROR, SUBTITLE_LOGGED_OUT);

    private OwOMuxStateMapper()
    {
    }

    public static StatusUpdate map(GameState gameState, String activeAlertLabel, StatusUpdate previous)
    {
        if (gameState == GameState.LOGGED_IN)
        {
            String trimmed = activeAlertLabel != null ? activeAlertLabel.trim() : "";
            return trimmed.isEmpty() ? RUNNING : new StatusUpdate(STATUS_NEEDS_ATTENTION, trimmed);
        }

        if (gameState == GameState.LOADING)
        {
            return previous != null ? previous : RUNNING;
        }

        if (gameState == GameState.HOPPING || gameState == GameState.LOGGING_IN)
        {
            if (previous != null && !STATUS_ERROR.equals(previous.getStatus()))
            {
                return previous;
            }
            return LOGGED_OUT;
        }

        return LOGGED_OUT;
    }

    public static final class StatusUpdate
    {
        private final String status;
        private final String subtitle;

        public StatusUpdate(String status, String subtitle)
        {
            this.status = Objects.requireNonNull(status, "status");
            this.subtitle = subtitle != null ? subtitle.trim() : "";
        }

        public String getStatus()
        {
            return status;
        }

        public String getSubtitle()
        {
            return subtitle;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o)
            {
                return true;
            }
            if (!(o instanceof StatusUpdate))
            {
                return false;
            }
            StatusUpdate that = (StatusUpdate) o;
            return status.equals(that.status) && subtitle.equals(that.subtitle);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(status, subtitle);
        }

        @Override
        public String toString()
        {
            return "StatusUpdate{status='" + status + "', subtitle='" + subtitle + "'}";
        }
    }

    public static final class Deduplicator
    {
        private StatusUpdate lastEmitted;

        public synchronized boolean shouldEmit(StatusUpdate next)
        {
            if (next == null || next.equals(lastEmitted))
            {
                return false;
            }
            lastEmitted = next;
            return true;
        }

        public synchronized StatusUpdate getLastEmitted()
        {
            return lastEmitted;
        }

        public synchronized void reset()
        {
            lastEmitted = null;
        }
    }
}
