package com.constsowobridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.awt.Component;
import java.awt.Container;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.JLabel;
import javax.swing.JToggleButton;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.ui.components.colorpicker.ColorPickerManager;
import org.junit.Before;
import org.junit.Test;

public class ConstsOwoBridgePanelTest
{
    private ConfigSidePanel panel;

    @Before
    public void setUp()
    {
        Map<String, String> values = new HashMap<>();
        values.put(ConstsOwoBridgeConfig.GROUP + "." + ConstsOwoBridgeConfig.ENABLE_BRIDGE_KEY, "true");
        values.put(ConstsOwoBridgeConfig.GROUP + "." + ConstsOwoBridgeConfig.MUTE_CHIMES_KEY, "true");
        values.put(ConstsOwoBridgeConfig.GROUP + "." + ConstsOwoBridgeConfig.DOCK_TO_PANE_KEY, "true");
        values.put(ConstsOwoBridgeConfig.GROUP + "." + ConstsOwoBridgeConfig.SESSION_TITLE_KEY, "OSRS");
        values.put(ConstsOwoBridgeConfig.GROUP + "." + ConstsOwoBridgeConfig.SESSION_FOLDER_KEY, "");
        values.put(ConstsOwoBridgeConfig.GROUP + "." + ConstsOwoBridgeConfig.OWO_MUX_BIN_KEY, "");

        ConfigManager configManager = mock(ConfigManager.class);
        when(configManager.getConfigDescriptor(any())).thenCallRealMethod();
        when(configManager.getConfiguration(anyString(), anyString())).thenAnswer(inv ->
            values.get(inv.getArgument(0) + "." + inv.getArgument(1)));

        ConstsOwoBridgeConfig config = (ConstsOwoBridgeConfig) Proxy.newProxyInstance(
            ConstsOwoBridgeConfig.class.getClassLoader(), new Class<?>[]{ConstsOwoBridgeConfig.class},
            (proxy, method, args) -> null);

        panel = ConstsOwoBridgePlugin.sidePanel(configManager, mock(ColorPickerManager.class), config,
            new ConstsOwoBridgePlugin());
    }

    @Test
    public void thePanelShowsTitleMasterSwitchSettingsAndAboutOwOMux()
    {
        List<String> texts = labels(panel);
        assertTrue(texts.contains("consts-OwO-Bridge"));

        JToggleButton masterSwitch = find(panel, JToggleButton.class);
        assertNotNull(masterSwitch);
        assertTrue(masterSwitch.isSelected());

        assertTrue(texts.contains("Mute Chimes When Connected"));
        assertTrue(texts.contains("Dock to Terminal Pane"));
        assertTrue(texts.contains("Session Title"));
        assertTrue(texts.contains("Session Folder"));
        assertTrue(texts.contains("owo-mux Binary Path"));

        assertTrue(texts.contains(ConstsOwoBridgePlugin.ABOUT_TITLE));
        assertTrue(texts.stream().anyMatch(t -> t != null && t.contains("OwO Mux is a native macOS desktop cockpit")));
    }

    @Test
    public void reconnectDelayBacksOffAndCapsAtThirtySeconds()
    {
        assertEquals(5L, ConstsOwoBridgePlugin.nextReconnectDelaySeconds(0));
        assertEquals(10L, ConstsOwoBridgePlugin.nextReconnectDelaySeconds(1));
        assertEquals(20L, ConstsOwoBridgePlugin.nextReconnectDelaySeconds(2));
        assertEquals(30L, ConstsOwoBridgePlugin.nextReconnectDelaySeconds(3));
        assertEquals(30L, ConstsOwoBridgePlugin.nextReconnectDelaySeconds(10));
    }

    private static <T> T find(Container root, Class<T> type)
    {
        for (Component c : root.getComponents())
        {
            if (type.isInstance(c))
            {
                return type.cast(c);
            }
            if (c instanceof Container)
            {
                T found = find((Container) c, type);
                if (found != null)
                {
                    return found;
                }
            }
        }
        return null;
    }

    private static List<String> labels(Container root)
    {
        List<String> out = new ArrayList<>();
        for (Component c : root.getComponents())
        {
            if (c instanceof JLabel)
            {
                out.add(((JLabel) c).getText());
            }
            if (c instanceof Container)
            {
                out.addAll(labels((Container) c));
            }
        }
        return out;
    }
}
