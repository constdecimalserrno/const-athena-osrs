package com.osrs;

import com.constsdestination.ConstsDestinationPlugin;
import com.constsexp.ConstsExpPlugin;
import com.constsleaderboard.ConstsLeaderboardPlugin;
import com.constsmodels.ConstsModelsPlugin;
import com.constsowobridge.ConstsOwoBridgePlugin;
import com.constsworld.ConstsWorldPlugin;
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
            ConstsOwoBridgePlugin.class
        );
        RuneLite.main(args);
    }
}
