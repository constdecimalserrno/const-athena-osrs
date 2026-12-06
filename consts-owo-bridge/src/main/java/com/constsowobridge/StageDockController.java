package com.constsowobridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.awt.Rectangle;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure state machine translating OwO Mux watch-stage NDJSON snapshots into exact window positioning actions.
 */
public final class StageDockController
{
    private StageDockController()
    {
    }

    public static Optional<StageSnapshot> parseJson(String line)
    {
        if (line == null || line.trim().isEmpty())
        {
            return Optional.empty();
        }
        try
        {
            // Gson 2.8.5 (bundled in RuneLite) uses instance JsonParser.parse rather than parseString.
            JsonElement parsed = new JsonParser().parse(line);
            if (parsed == null || !parsed.isJsonObject())
            {
                return Optional.empty();
            }
            JsonObject obj = parsed.getAsJsonObject();
            if (!obj.has("session_id") || obj.get("session_id").isJsonNull())
            {
                return Optional.empty();
            }
            long sessionId = obj.get("session_id").getAsLong();
            boolean selected = getBoolean(obj, "selected");
            boolean muxVisible = getBoolean(obj, "mux_visible");
            boolean muxFrontmost = getBoolean(obj, "mux_frontmost");
            boolean nativeFullscreen = getBoolean(obj, "native_fullscreen");
            int x = getInt(obj, "x");
            int y = getInt(obj, "y");
            int width = getInt(obj, "width");
            int height = getInt(obj, "height");
            return Optional.of(new StageSnapshot(
                sessionId, selected, muxVisible, muxFrontmost, nativeFullscreen, x, y, width, height));
        }
        catch (JsonParseException | IllegalStateException | UnsupportedOperationException | NumberFormatException ex)
        {
            return Optional.empty();
        }
    }

    public static DockAction decide(StageSnapshot snapshot, boolean dockEnabled)
    {
        if (snapshot == null)
        {
            return DockAction.none();
        }
        if (!dockEnabled || snapshot.isNativeFullscreen() || !snapshot.isMuxFrontmost() || !snapshot.isMuxVisible())
        {
            return DockAction.releaseTop();
        }
        if (snapshot.isSelected())
        {
            if (snapshot.getWidth() > 0 && snapshot.getHeight() > 0)
            {
                return DockAction.dockFront(
                    new Rectangle(snapshot.getX(), snapshot.getY(), snapshot.getWidth(), snapshot.getHeight()));
            }
            return DockAction.none();
        }
        return DockAction.parkBack();
    }

    private static boolean getBoolean(JsonObject obj, String key)
    {
        JsonElement element = obj.get(key);
        return element != null && !element.isJsonNull() && element.getAsBoolean();
    }

    private static int getInt(JsonObject obj, String key)
    {
        JsonElement element = obj.get(key);
        return element != null && !element.isJsonNull() ? element.getAsInt() : 0;
    }

    public static final class StageSnapshot
    {
        private final long sessionId;
        private final boolean selected;
        private final boolean muxVisible;
        private final boolean muxFrontmost;
        private final boolean nativeFullscreen;
        private final int x;
        private final int y;
        private final int width;
        private final int height;

        public StageSnapshot(long sessionId, boolean selected, boolean muxVisible, boolean muxFrontmost,
            boolean nativeFullscreen, int x, int y, int width, int height)
        {
            this.sessionId = sessionId;
            this.selected = selected;
            this.muxVisible = muxVisible;
            this.muxFrontmost = muxFrontmost;
            this.nativeFullscreen = nativeFullscreen;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        public long getSessionId()
        {
            return sessionId;
        }

        public boolean isSelected()
        {
            return selected;
        }

        public boolean isMuxVisible()
        {
            return muxVisible;
        }

        public boolean isMuxFrontmost()
        {
            return muxFrontmost;
        }

        public boolean isNativeFullscreen()
        {
            return nativeFullscreen;
        }

        public int getX()
        {
            return x;
        }

        public int getY()
        {
            return y;
        }

        public int getWidth()
        {
            return width;
        }

        public int getHeight()
        {
            return height;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o)
            {
                return true;
            }
            if (!(o instanceof StageSnapshot))
            {
                return false;
            }
            StageSnapshot that = (StageSnapshot) o;
            return sessionId == that.sessionId
                && selected == that.selected
                && muxVisible == that.muxVisible
                && muxFrontmost == that.muxFrontmost
                && nativeFullscreen == that.nativeFullscreen
                && x == that.x
                && y == that.y
                && width == that.width
                && height == that.height;
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(sessionId, selected, muxVisible, muxFrontmost, nativeFullscreen, x, y, width, height);
        }
    }

    public static final class DockAction
    {
        public enum Kind
        {
            NONE,
            DOCK_FRONT,
            PARK_BACK,
            RELEASE_TOP
        }

        private static final DockAction NONE = new DockAction(Kind.NONE, null, false, false, false);
        private static final DockAction PARK_BACK = new DockAction(Kind.PARK_BACK, null, false, false, true);
        private static final DockAction RELEASE_TOP = new DockAction(Kind.RELEASE_TOP, null, false, false, false);

        private final Kind kind;
        private final Rectangle bounds;
        private final boolean alwaysOnTop;
        private final boolean toFront;
        private final boolean toBack;

        private DockAction(Kind kind, Rectangle bounds, boolean alwaysOnTop, boolean toFront, boolean toBack)
        {
            this.kind = kind;
            this.bounds = bounds;
            this.alwaysOnTop = alwaysOnTop;
            this.toFront = toFront;
            this.toBack = toBack;
        }

        public static DockAction none()
        {
            return NONE;
        }

        public static DockAction dockFront(Rectangle bounds)
        {
            return new DockAction(Kind.DOCK_FRONT, new Rectangle(bounds), true, true, false);
        }

        public static DockAction parkBack()
        {
            return PARK_BACK;
        }

        public static DockAction releaseTop()
        {
            return RELEASE_TOP;
        }

        public Kind getKind()
        {
            return kind;
        }

        public Rectangle getBounds()
        {
            return bounds != null ? new Rectangle(bounds) : null;
        }

        public boolean isAlwaysOnTop()
        {
            return alwaysOnTop;
        }

        public boolean isToFront()
        {
            return toFront;
        }

        public boolean isToBack()
        {
            return toBack;
        }
    }
}
