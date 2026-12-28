package com.constsowobridge;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup(ConstsOwoBridgeConfig.GROUP)
public interface ConstsOwoBridgeConfig extends Config
{
    String GROUP = "constsowobridge";
    String ENABLE_BRIDGE_KEY = "enableBridge";
    String MUTE_CHIMES_KEY = "muteChimesWhenConnected";
    String DOCK_TO_PANE_KEY = "dockToTerminalPane";
    String SESSION_TITLE_KEY = "sessionTitle";
    String SESSION_FOLDER_KEY = "sessionFolder";
    String OWO_MUX_BIN_KEY = "owoMuxBin";

    @ConfigItem(
        keyName = ENABLE_BRIDGE_KEY,
        name = "Enable OwO Mux Bridge",
        description = "Connect RuneLite to a local OwO Mux instance for sidebar status and pane docking. Gracefully no-ops if OwO Mux is not installed or running.",
        position = 0
    )
    default boolean enableBridge()
    {
        return true;
    }

    @ConfigItem(
        keyName = MUTE_CHIMES_KEY,
        name = "Mute Chimes When Connected",
        description = "Silence consts-EXP alert chimes while connected to OwO Mux; chimes resume automatically if OwO Mux disconnects.",
        position = 1
    )
    default boolean muteChimesWhenConnected()
    {
        return true;
    }

    @ConfigItem(
        keyName = DOCK_TO_PANE_KEY,
        name = "Dock to Terminal Pane",
        description = "Pixel-lock RuneLite onto OwO Mux's center-stage Terminal pane when selected, and park behind OwO Mux when another session is selected.",
        position = 2
    )
    default boolean dockToTerminalPane()
    {
        return true;
    }

    @ConfigItem(
        keyName = SESSION_TITLE_KEY,
        name = "Session Title",
        description = "Title shown for this RuneLite session in the OwO Mux sidebar.",
        position = 3
    )
    default String sessionTitle()
    {
        return "OSRS";
    }

    @ConfigItem(
        keyName = SESSION_FOLDER_KEY,
        name = "Session Folder",
        description = "Optional OwO Mux sidebar folder to place this session into.",
        position = 4
    )
    default String sessionFolder()
    {
        return "";
    }

    @ConfigItem(
        keyName = OWO_MUX_BIN_KEY,
        name = "owo-mux Binary Path",
        description = "Optional path override to the OwO Mux control.sock socket. Leave blank to auto-discover ~/Library/Application Support/owo/mux/control.sock.",
        position = 5
    )
    default String owoMuxBin()
    {
        return "";
    }
}
