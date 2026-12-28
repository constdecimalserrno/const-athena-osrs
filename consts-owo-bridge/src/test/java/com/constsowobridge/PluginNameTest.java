package com.constsowobridge;

import static org.junit.Assert.assertEquals;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Properties;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.plugins.PluginDescriptor;
import org.junit.Test;

/** The plugin is consts-OwO-Bridge: to RuneLite, to the Plugin Hub, and in the config group its settings are saved under. */
public class PluginNameTest
{
    @Test
    public void thePluginHubAndRuneLiteLoadItAsConstsOwoBridge() throws Exception
    {
        Properties hub = new Properties();
        try (Reader in = Files.newBufferedReader(Paths.get("runelite-plugin.properties")))
        {
            hub.load(in);
        }
        assertEquals("consts-OwO-Bridge", hub.getProperty("displayName"));
        assertEquals(ConstsOwoBridgePlugin.class.getName(), hub.getProperty("plugins"));
        assertEquals("consts-OwO-Bridge", ConstsOwoBridgePlugin.class.getAnnotation(PluginDescriptor.class).name());
    }

    @Test
    public void itsSettingsAreSavedUnderItsOwnName()
    {
        assertEquals("constsowobridge", ConstsOwoBridgeConfig.class.getAnnotation(ConfigGroup.class).value());
    }
}
