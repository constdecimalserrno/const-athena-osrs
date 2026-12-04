package com.osrs;

import com.constsdestination.ConstsDestinationPlugin;
import com.constsexp.ConstsExpPlugin;
import com.constsleaderboard.ConstsLeaderboardPlugin;
import com.constsmodels.ConstsModelsPlugin;
import com.constsworld.ConstsWorldPlugin;
import com.osrs.owomux.OwOMuxBridgePlugin;
import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;

public class PluginLauncher
{
    public static void main(String[] args) throws Exception
    {
        ExternalPluginManager.loadBuiltin(
            ConstsExpPlugin.class,
            ConstsDestinationPlugin.class,
            ConstsLeaderboardPlugin.class,
            ConstsWorldPlugin.class,
            ConstsModelsPlugin.class,
            OwOMuxBridgePlugin.class
        );
        RuneLite.main(args);
    }
}
