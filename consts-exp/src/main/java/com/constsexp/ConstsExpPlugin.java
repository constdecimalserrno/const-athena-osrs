package com.constsexp;

import com.constsexp.gotr.GotrAutopilot;
import com.google.inject.Provides;
import java.awt.Color;
import java.awt.Toolkit;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.inject.Inject;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.Constants;
import net.runelite.api.GameState;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.SoundEffectVolume;
import net.runelite.api.WorldView;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.ClientTick;
import net.runelite.api.events.GameObjectDespawned;
import net.runelite.api.events.GameObjectSpawned;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.PlayerDespawned;
import net.runelite.api.events.PlayerSpawned;
import net.runelite.api.events.StatChanged;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.SkillIconManager;
import net.runelite.client.game.WorldService;
import net.runelite.client.input.MouseAdapter;
import net.runelite.client.input.MouseListener;
import net.runelite.client.input.MouseManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.components.colorpicker.ColorPickerManager;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.ImageUtil;
import net.runelite.client.util.Text;
import net.runelite.http.api.worlds.World;
import net.runelite.http.api.worlds.WorldResult;

@PluginDescriptor(
    name = ConstsExpPlugin.NAME,
    description = ConstsExpPlugin.DESCRIPTION,
    tags = {"xp", "exp", "helper", "afk", "combat", "skilling", "chinning", "crabbing", "mining", "woodcutting", "forestry", "tree", "timer", "fishing", "sailing", "salvaging", "cargo", "salvage", "prayer", "health", "idle", "aggro", "logout", "potion", "random", "cannon", "inventory", "preset", "tick", "metronome", "pendulum", "thieving", "stealing", "artefacts"}
)
public class ConstsExpPlugin extends Plugin
{
    static final String NAME = "consts-EXP";
    static final String DESCRIPTION = "The all-in-one XP helper: AFK alerts you can't sleep through, with presets per activity, Forestry events, a timer on each tree and Stealing Artefacts' guards.";

    // The game's logout after no click or key press: its own 5 minutes, or the 25 Stay Logged In asks for.
    private static final int GAME_LOGOUT_MINUTES = 5;
    private static final int STAY_LOGGED_IN_MINUTES = 25;

    private static final long MIN_REPEAT_INTERVAL_MS = 100L;
    private static final long MIN_FLASH_INTERVAL_MS = 50L;
    private static final long AGGRO_FLASH_WINDOW_MS = 1500L;
    private static final long BURST_FLASH_WINDOW_MS = 1500L;
    private static final long BURST_PANEL_WINDOW_MS = BURST_FLASH_WINDOW_MS * 10L;
    // Matches RuneLite's XpTrackerPlugin: wait two LOGGED_IN ticks after login/hop/reconnect so UPDATE_STAT finishes.
    private static final int XP_WARMUP_TICKS = 2;
    // A Forestry event whose markers all vanished this recently is the same event coming back (a sapling withering,
    // a loading screen), not a new one.
    static final long FORESTRY_REARM_MS = 30_000L;
    // Each alert's own on/off: together, the Custom preset.
    static final List<String> CUSTOM_TOGGLE_KEYS = List.of(
        "enableHealthAlert", "enablePrayerAlert", "enableTimerAlert", "enablePotionExpiryAlert", "enableCannonAlert",
        "enableIdleAlert", "enableLogoutWarning", "enableInventoryFullAlert", "enableRandomEventAlert",
        "enableForestryAlert", "enableSailingAlert", "enableCargoHoldAlert");
    private static final Set<String> SOUND_KEYS = Set.of(
        ConstsExpConfig.ALERT_SOUND_KEY, ConstsExpConfig.CUSTOM_SOUND_KEY, ConstsExpConfig.SOUND_VOLUME_KEY);

    private static final Set<AlertType> LOOP_ALERTS = EnumSet.of(
        AlertType.HEALTH, AlertType.PRAYER, AlertType.IDLE, AlertType.LOGOUT);
    private static final Set<AlertType> BURST_ALERTS = EnumSet.of(
        AlertType.POTION, AlertType.RANDOM, AlertType.CANNON, AlertType.INVENTORY_FULL, AlertType.SALVAGE, AlertType.CARGO,
        AlertType.FORESTRY);

    private static final Set<ChatMessageType> TRIGGER_CHAT_TYPES = EnumSet.of(
        ChatMessageType.GAMEMESSAGE, ChatMessageType.SPAM, ChatMessageType.MESBOX);
    // Lowercase fragments of the game messages that start each chat-driven burst.
    private static final Map<AlertType, List<String>> CHAT_TRIGGERS = Map.of(
        AlertType.POTION, List.of("is about to"),
        AlertType.CANNON, List.of("your cannon is out of ammo"),
        AlertType.INVENTORY_FULL, List.of("your inventory is too full to hold any more"),
        AlertType.SALVAGE, List.of("you salvage all you can from the shipwreck", "you have no more salvage to sort"),
        // "Your crewmate on the salvaging hook cannot salvage as the cargo hold is full." (spam filter channel)
        AlertType.CARGO, List.of("cargo hold is full"));
    private static final Set<String> RANDOM_EVENT_NPC_NAMES = Set.of(
        "bee keeper", "capt' arnav", "certer", "count check", "dunce", "drill demon", "dr jekyll", "drunken dwarf",
        "evil bob", "flippa", "freaky forester", "frog", "genie", "giles", "hyde", "leo", "miles", "mime",
        "mr. mordaut", "mr mordaut", "mysterious old man", "molly", "niles", "pillory guard", "postie pete",
        "prince", "princess", "prison pete", "quiz master", "rick turpentine", "sandwich lady", "security guard",
        "sergeant damien", "strange plant", "tilt");
    // The clicks the tick pendulum learns your ping from: prayer and run toggles, whose results the server's vars show.
    private static final Set<String> LABELLED_OPTIONS = Set.of("Activate", "Deactivate", "Toggle Run");

    @Inject
    private Client client;

    @Inject
    private ClientThread clientThread;

    @Inject
    private ConstsExpConfig config;

    @Inject
    private ConfigManager configManager;

    @Inject
    private OverlayManager overlayManager;

    @Inject
    private MouseManager mouseManager;

    @Inject
    private ConstsExpFlashOverlay flashOverlay;

    @Inject
    private ConstsExpStatusOverlay statusOverlay;

    @Inject
    private ConstsExpAggroAreaOverlay aggroAreaOverlay;

    @Inject
    private ConstsExpTreeTimerOverlay treeTimerOverlay;

    // Every tree's time left, from Tree Despawn Timer. Followed whatever the settings, so it is right whenever the
    // Tree Timer turns on.
    @Inject
    private TreeTimer treeTimer;

    @Inject
    private ClientToolbar clientToolbar;

    @Inject
    private ColorPickerManager colorPickerManager;

    @Inject
    private EventBus eventBus;

    @Inject
    private WorldService worldService;

    @Inject
    private SkillIconManager skillIconManager;

    @Inject
    private GotrAutopilot gotrAutopilot;

    // The sidebar button: the plugin's settings in a panel of their own.
    private ConfigSidePanel configPanel;
    private NavigationButton navButton;

    private final Map<AlertType, LoopAlert> loops = new EnumMap<>(AlertType.class);
    private final Map<AlertType, BurstAlert> bursts = new EnumMap<>(AlertType.class);
    private final Map<Skill, Integer> skillXpCache = new EnumMap<>(Skill.class);
    // Markers of each Forestry event on screen now, and when each event's last marker went away.
    private final Map<ForestryEvent, Integer> forestryMarkers = new EnumMap<>(ForestryEvent.class);
    private final Map<ForestryEvent, Long> forestryGoneSince = new EnumMap<>(ForestryEvent.class);
    private volatile ForestryEvent lastForestryEvent;

    private ScheduledExecutorService scheduler;
    private volatile ScheduledFuture<?> aggroFuture;

    private volatile boolean sessionActive;
    private volatile boolean externalSoundMuted;
    private volatile long startupDelayUntilMillis;
    private volatile long alertsPausedUntilMillis;
    private volatile long lastUserInteractionMillis = System.currentTimeMillis();
    private long lastActivityMillis = System.currentTimeMillis();
    private int lastKeyboardIdleTicks = -1;
    private int lastPlayerAnimation = -1;
    private WorldPoint lastPlayerWorldPoint;
    private volatile boolean playerMovingThisTick;
    private long lastRandomEventTriggerMillis;

    // The game's unaggressive area, followed every tick whatever the preset, so it is right whenever Aggro turns on.
    private final AggroArea aggroArea = new AggroArea();

    private final TickPendulum pendulum = new TickPendulum();
    // Stealing Artefacts' two guards; their rows show while guardLuresShown.
    private final GuardLures guardLures = new GuardLures();
    private volatile boolean guardLuresShown;
    private final XpRates xpRates = new XpRates();
    // Remaining LOGGED_IN ticks before StatChanged counts as XP drops; armed when 0.
    private int xpWarmupTicks = XP_WARMUP_TICKS;
    // The world the pendulum has its player count and region from; -1 until the world list has it.
    private int pendulumWorld = -1;
    private volatile long nextAggroAlertMillis;
    private volatile long aggroFlashUntilMillis;
    private volatile boolean aggroAlertPending;
    private volatile boolean aggroExpiredAwaitingReset;

    private final MouseListener clickListener = new MouseAdapter()
    {
        @Override
        public MouseEvent mousePressed(MouseEvent mouseEvent)
        {
            onUserInteraction();
            return mouseEvent;
        }
    };

    public ConstsExpPlugin()
    {
        LOOP_ALERTS.forEach(type -> loops.put(type, new LoopAlert(type)));
        BURST_ALERTS.forEach(type -> bursts.put(type, new BurstAlert(type)));
    }

    @Provides
    ConstsExpConfig provideConfig(ConfigManager configManager)
    {
        return configManager.getConfig(ConstsExpConfig.class);
    }

    @Override
    protected void startUp()
    {
        overlayManager.add(flashOverlay);
        overlayManager.add(statusOverlay);
        overlayManager.add(aggroAreaOverlay);
        overlayManager.add(treeTimerOverlay);
        treeTimer.start();
        configPanel = sidePanel(configManager, colorPickerManager, config, this, skillIconManager);
        eventBus.register(configPanel);
        navButton = NavigationButton.builder()
            .tooltip("consts-EXP")
            .icon(ImageUtil.loadImageResource(getClass(), "panel_icon.png"))
            .priority(4)
            .panel(configPanel)
            .build();
        clientToolbar.addNavigation(navButton);
        // Index 0 sees clicks before any other listener can consume them.
        mouseManager.registerMouseListener(0, clickListener);
        startupDelayUntilMillis = System.currentTimeMillis() + Math.max(0, config.startupDelayMs());
        xpWarmupTicks = XP_WARMUP_TICKS;
        followStayLoggedIn();
        clientThread.invokeLater(() ->
        {
            if (client.getGameState() == GameState.LOGGED_IN && config.masterSwitch())
            {
                startSession();
            }
            followGotrAutopilot();
        });
    }

    /**
     * The sidebar panel: the title and Master Switch over four tabs of settings, Alerts, which it opens on, Skills,
     * Tick & XP (which opens with the live XP table) and General.
     */
    static ConfigSidePanel sidePanel(ConfigManager configManager, ColorPickerManager colorPickerManager,
        ConstsExpConfig config, ConstsExpPlugin plugin, SkillIconManager skillIconManager)
    {
        ConfigSidePanel panel = new ConfigSidePanel(configManager, colorPickerManager, config, plugin, NAME,
            DESCRIPTION, ConstsExpConfig.MASTER_KEY);
        panel.addSettingsTab("Alerts", ConstsExpConfig.healthSection, ConstsExpConfig.prayerSection,
            ConstsExpConfig.aggroSection, ConstsExpConfig.potionSection, ConstsExpConfig.cannonSection,
            ConstsExpConfig.idleSection, ConstsExpConfig.logoutSection, ConstsExpConfig.inventoryFullSection,
            ConstsExpConfig.randomSection);
        panel.addSettingsTab("Skills", ConstsExpConfig.woodcuttingSection, ConstsExpConfig.salvageSection,
            ConstsExpConfig.cargoSection, ConstsExpConfig.thievingSection,
            ConstsExpConfig.runecraftSection);
        panel.addSettingsTab("Tick & XP", new XpTable(plugin.getXpRates(), skillIconManager),
            ConstsExpConfig.xpSection, ConstsExpConfig.tickSection);
        panel.addSettingsTab("General", ConstsExpConfig.timingSection, ConstsExpConfig.soundsSection,
            ConstsExpConfig.flashSection);
        return panel;
    }

    @Override
    protected void shutDown()
    {
        setGameLogoutMinutes(GAME_LOGOUT_MINUTES);
        endSession();
        gotrAutopilot.setRunning(false);
        mouseManager.unregisterMouseListener(clickListener);
        overlayManager.remove(flashOverlay);
        overlayManager.remove(statusOverlay);
        overlayManager.remove(aggroAreaOverlay);
        overlayManager.remove(treeTimerOverlay);
        clientToolbar.removeNavigation(navButton);
        eventBus.unregister(configPanel);
        navButton = null;
        configPanel = null;
        shutdownScheduler();
        aggroArea.clear();
        treeTimer.clear();
        // Off and on again may be another account.
        xpRates.clear();
        guardLures.clear();
        guardLuresShown = false;
        xpWarmupTicks = XP_WARMUP_TICKS;
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event)
    {
        GameState state = event.getGameState();
        followAggroAreaAcrossLogins(state);
        treeTimer.onGameStateChanged(state);
        if (state == GameState.LOGIN_SCREEN || state == GameState.LOGGING_IN)
        {
            // Logged out or starting a new login: XP/h starts empty until real XP is earned. Hops and loading keep it.
            xpRates.clear();
        }
        if (state == GameState.LOGIN_SCREEN || state == GameState.HOPPING)
        {
            // Another world's guards, or another account's.
            guardLures.clear();
            guardLuresShown = false;
        }
        if (state != GameState.LOGGED_IN && state != GameState.LOADING)
        {
            xpWarmupTicks = XP_WARMUP_TICKS;
        }
        if (state == GameState.LOGGED_IN)
        {
            if (!sessionActive && config.masterSwitch())
            {
                startSession();
            }
        }
        else if (state == GameState.LOADING)
        {
            // Loading screens (teleports, region crossings) keep the session. The scene reloads, so any Forestry event
            // on screen counts as just gone: seen again after the load, it is the same event.
            markForestryEventsGone();
        }
        else
        {
            endSession();
        }
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged event)
    {
        // The aggro area saves itself per RuneScape profile in this group at logout and login. Those aren't settings.
        if (!ConstsExpConfig.GROUP.equals(event.getGroup()) || event.getProfile() != null)
        {
            return;
        }

        if (ConstsExpConfig.MASTER_KEY.equals(event.getKey()))
        {
            clientThread.invokeLater(this::followMasterSwitch);
        }
        else if (ConstsExpConfig.PRESET_KEY.equals(event.getKey()))
        {
            keepCustom(event.getOldValue(), event.getNewValue());
        }
        else if (SOUND_KEYS.contains(event.getKey()))
        {
            // A preview, so you hear what you picked.
            playAlertSound();
        }

        clientThread.invokeLater(() ->
        {
            resetAlertState();
            evaluateAlerts();
            followGotrAutopilot();
            followStayLoggedIn();
        });
    }

    // Stay Logged In is the Master Switch's exception: it isn't an alert, so it holds either way.
    private void followStayLoggedIn()
    {
        setGameLogoutMinutes(targetGameLogoutMinutes());
    }

    private int targetGameLogoutMinutes()
    {
        return config.stayLoggedIn() ? STAY_LOGGED_IN_MINUTES : GAME_LOGOUT_MINUTES;
    }

    private void setGameLogoutMinutes(int minutes)
    {
        client.setIdleTimeout((int) (TimeUnit.MINUTES.toMillis(minutes) / Constants.CLIENT_TICK_LENGTH));
    }

    // GOTR Autopilot runs while its switch and the Master Switch are on.
    private void followGotrAutopilot()
    {
        gotrAutopilot.setRunning(config.masterSwitch() && config.gotrAutopilot());
    }

    @Subscribe
    public void onGameTick(GameTick event)
    {
        treeTimer.onGameTick();
        if (xpWarmupTicks > 0 && client.getGameState() == GameState.LOGGED_IN && hasSyncedSkillXp())
        {
            xpWarmupTicks--;
            if (xpWarmupTicks == 0)
            {
                // The XP the drops count from, once login/hop stat packets have finished syncing.
                seedSkillXp();
            }
        }
        xpRates.dropIdle(config.xpDropAfterMinutes() * 60_000L, System.currentTimeMillis());
        // Before the Master Switch's return, so the rows never outlive it.
        guardLuresShown = config.masterSwitch() && config.guardLures() && readGuardLures();
        if (!config.masterSwitch())
        {
            return;
        }
        updateActivityFromHybridSignals();
        updateAggroArea();
        evaluateAlerts();
        if (config.tickPendulum())
        {
            tickPendulum(System.currentTimeMillis());
        }
    }

    @Subscribe
    public void onMenuOptionClicked(MenuOptionClicked event)
    {
        if (config.masterSwitch() && config.tickPendulum())
        {
            pendulum.click(System.currentTimeMillis(), isLabelled(event.getMenuOption()), pendulumWatched());
        }
    }

    @Subscribe
    public void onHitsplatApplied(HitsplatApplied event)
    {
        if (config.tickPendulum() && event.getActor() == client.getLocalPlayer())
        {
            pendulum.hitsplat();
        }
    }

    static boolean isLabelled(String option)
    {
        return LABELLED_OPTIONS.contains(option);
    }

    TickPendulum getPendulum()
    {
        return pendulum;
    }

    XpRates getXpRates()
    {
        return xpRates;
    }

    private void tickPendulum(long now)
    {
        if (client.getWorld() != pendulumWorld)
        {
            WorldResult worlds = worldService.getWorlds();
            World world = worlds != null ? worlds.findWorld(client.getWorld()) : null;
            if (world != null)
            {
                pendulum.world(world.getPlayers(), world.getRegion(), now);
                pendulumWorld = world.getId();
            }
        }
        pendulum.settings(config.pendulumRhythm(), config.yourPing(), now);
        pendulum.tick(now, pendulumWatched());
    }

    /** What a labelled click changes, as the server has it: the prayers on, quick prayers, run. */
    private int pendulumWatched()
    {
        return Objects.hash(client.getServerVarpValue(VarPlayerID.PRAYER0),
            client.getServerVarpValue(VarPlayerID.PRAYER1), client.getServerVarbitValue(VarbitID.QUICKPRAYER_ACTIVE),
            client.getServerVarpValue(VarPlayerID.OPTION_RUN));
    }

    @Subscribe
    public void onStatChanged(StatChanged event)
    {
        updateActivityFromXp(event.getSkill(), event.getXp());
        treeTimer.onStatChanged(event.getSkill(), event.getXp());
    }

    @Subscribe
    public void onAnimationChanged(AnimationChanged event)
    {
        treeTimer.onAnimationChanged(event.getActor());
    }

    @Subscribe
    public void onPlayerSpawned(PlayerSpawned event)
    {
        treeTimer.onPlayerSpawned(event.getPlayer());
    }

    @Subscribe
    public void onPlayerDespawned(PlayerDespawned event)
    {
        treeTimer.onPlayerDespawned(event.getPlayer());
    }

    @Subscribe
    public void onClientTick(ClientTick event)
    {
        if (client.getGameState() != GameState.LOGGED_IN)
        {
            return;
        }

        // The keyboard idle counter only drops when a key is pressed. Clicks come in through clickListener.
        int keyboardIdleTicks = client.getKeyboardIdleTicks();
        if (lastKeyboardIdleTicks >= 0 && keyboardIdleTicks < lastKeyboardIdleTicks)
        {
            onUserInteraction();
        }
        lastKeyboardIdleTicks = keyboardIdleTicks;
    }

    @Subscribe
    public void onChatMessage(ChatMessage event)
    {
        if (!isTracking() || !TRIGGER_CHAT_TYPES.contains(event.getType()))
        {
            return;
        }

        for (AlertType type : matchChatTriggers(event.getMessage()))
        {
            bursts.get(type).trigger();
        }
    }

    @Subscribe
    public void onNpcSpawned(NpcSpawned event)
    {
        forestryMarkerAppeared(ForestryEvent.forNpc(event.getNpc().getId()));
    }

    @Subscribe
    public void onNpcDespawned(NpcDespawned event)
    {
        forestryMarkerGone(ForestryEvent.forNpc(event.getNpc().getId()));
    }

    @Subscribe
    public void onGameObjectSpawned(GameObjectSpawned event)
    {
        forestryMarkerAppeared(ForestryEvent.forObject(event.getGameObject().getId()));
        treeTimer.onGameObjectSpawned(event.getGameObject());
    }

    @Subscribe
    public void onGameObjectDespawned(GameObjectDespawned event)
    {
        forestryMarkerGone(ForestryEvent.forObject(event.getGameObject().getId()));
        treeTimer.onGameObjectDespawned(event.getGameObject());
    }

    @Subscribe
    public void onInteractingChanged(InteractingChanged event)
    {
        // A random event NPC targets the player it is for. Only yours counts: one targeting someone else is theirs,
        // and one facing you because you are talking to it is someone else's that you clicked on.
        Player localPlayer = client.getLocalPlayer();
        if (!(event.getSource() instanceof NPC) || localPlayer == null || event.getTarget() != localPlayer
            || localPlayer.getInteracting() == event.getSource())
        {
            return;
        }
        maybeTriggerRandomEventAlert((NPC) event.getSource());
    }

    static Set<AlertType> matchChatTriggers(String rawMessage)
    {
        Set<AlertType> matches = EnumSet.noneOf(AlertType.class);
        if (rawMessage == null)
        {
            return matches;
        }

        String message = Text.removeTags(rawMessage).toLowerCase(Locale.ENGLISH);
        CHAT_TRIGGERS.forEach((type, fragments) ->
        {
            if (fragments.stream().anyMatch(message::contains))
            {
                matches.add(type);
            }
        });
        return matches;
    }

    static boolean matchesRandomEventNpcName(String rawName)
    {
        return rawName != null
            && RANDOM_EVENT_NPC_NAMES.contains(Text.removeTags(rawName).trim().toLowerCase(Locale.ENGLISH));
    }

    boolean isAlertEnabled(AlertType type)
    {
        return currentPreset().enables(type, config);
    }

    /** The preset that is on; one saved under a name that no longer exists reads as Custom. */
    Preset currentPreset()
    {
        Preset preset = config.preset();
        return preset != null ? preset : Preset.CUSTOM;
    }

    /**
     * Custom is whatever you last left it at. Leaving Custom for a preset saves every alert's on/off; coming back puts
     * them back, so a toggle flipped while a preset was on doesn't leak into Custom.
     */
    private void keepCustom(String oldPreset, String newPreset)
    {
        boolean leaving = isCustom(oldPreset) && !isCustom(newPreset);
        boolean returning = !isCustom(oldPreset) && isCustom(newPreset);
        if (leaving)
        {
            String saved = CUSTOM_TOGGLE_KEYS.stream()
                .map(key ->
                {
                    String value = configManager.getConfiguration(ConstsExpConfig.GROUP, key);
                    return key + "=" + (value == null ? "" : value);
                })
                .collect(Collectors.joining(";"));
            configManager.setConfiguration(ConstsExpConfig.GROUP, ConstsExpConfig.CUSTOM_SNAPSHOT_KEY, saved);
        }
        else if (returning)
        {
            String saved = configManager.getConfiguration(ConstsExpConfig.GROUP, ConstsExpConfig.CUSTOM_SNAPSHOT_KEY);
            if (saved == null)
            {
                return;
            }
            for (String pair : saved.split(";"))
            {
                int split = pair.indexOf('=');
                String key = split > 0 ? pair.substring(0, split) : "";
                if (!CUSTOM_TOGGLE_KEYS.contains(key))
                {
                    continue;
                }
                String value = pair.substring(split + 1);
                if (value.isEmpty())
                {
                    // Never set before: back to its default.
                    configManager.unsetConfiguration(ConstsExpConfig.GROUP, key);
                }
                else
                {
                    configManager.setConfiguration(ConstsExpConfig.GROUP, key, value);
                }
            }
        }
    }

    /**
     * The Reset button, in either config panel, runs this after putting every setting back. That reset goes one
     * setting at a time in no fixed order, so the preset's return to Custom can put the saved Custom toggles back over
     * ones it already reset. Unset them all again, and the saved Custom with them. A single setting's right-click Reset
     * doesn't run this, so resetting just the preset still brings your Custom back.
     */
    @Override
    public void resetConfiguration()
    {
        CUSTOM_TOGGLE_KEYS.forEach(key -> configManager.unsetConfiguration(ConstsExpConfig.GROUP, key));
        configManager.unsetConfiguration(ConstsExpConfig.GROUP, ConstsExpConfig.CUSTOM_SNAPSHOT_KEY);
    }

    // An unset preset is Custom, its default.
    private static boolean isCustom(String preset)
    {
        return preset == null || preset.isEmpty() || Preset.CUSTOM.name().equals(preset);
    }


    void applyPreset(Preset preset)
    {
        configManager.setConfiguration(ConstsExpConfig.GROUP, ConstsExpConfig.PRESET_KEY, preset);
    }

    /** Whether the alert is raising the alarm right now, as shown by its pulsing status panel bar. */
    boolean isAlertFiring(AlertType type)
    {
        long now = System.currentTimeMillis();
        BurstAlert burst = bursts.get(type);
        return burst != null ? burst.isPanelLit(now) : isFlashing(type, now);
    }

    /** True while any alert is actively firing and not silenced by a click pause. */
    public boolean isAnyAlertFiring()
    {
        return getActiveAlertLabel() != null;
    }

    /** The label of the highest-priority alert firing right now, or null when none is active. */
    public String getActiveAlertLabel()
    {
        if (!isTracking())
        {
            return null;
        }

        long now = System.currentTimeMillis();
        for (AlertType type : AlertType.values())
        {
            if (isAlertActivelyFiring(type, now))
            {
                return activeAlertLabel(type);
            }
        }
        return null;
    }

    /** Allows a local companion plugin to silence alert chimes without mutating persisted settings. */
    public void setExternalSoundMuted(boolean muted)
    {
        this.externalSoundMuted = muted;
    }

    public boolean isExternalSoundMuted()
    {
        return externalSoundMuted;
    }

    private boolean isAlertActivelyFiring(AlertType type, long now)
    {
        if (isSilencedByClick(type))
        {
            return false;
        }
        BurstAlert burst = bursts.get(type);
        return burst != null ? burst.isPanelLit(now) : isFlashing(type, now);
    }

    private String activeAlertLabel(AlertType type)
    {
        switch (type)
        {
            case HEALTH:
                return "Low HP";
            case PRAYER:
                return "Low Prayer";
            case IDLE:
                return "Idle";
            case AGGRO:
                return "Aggro expired";
            case LOGOUT:
                return "Logout soon";
            case POTION:
                return "Potion expiring";
            case RANDOM:
                return "Random event";
            case CANNON:
                return "Cannon empty";
            case INVENTORY_FULL:
                return "Inventory full";
            case SALVAGE:
                return "Salvage";
            case CARGO:
                return "Cargo full";
            case FORESTRY:
                ForestryEvent event = lastForestryEvent;
                return event != null ? "Forestry: " + event.getLabel() : "Forestry";
            default:
                return type.getLabel();
        }
    }

    List<Color> getCurrentFlashColors()
    {
        if (!config.enableScreenFlash() || !isTracking())
        {
            return Collections.emptyList();
        }

        long now = System.currentTimeMillis();
        long interval = getFlashIntervalMillis();
        List<Color> colors = new ArrayList<>();
        for (AlertType type : AlertType.values())
        {
            if (flashes(type, now) && type.isFlashPhaseOn(now, interval))
            {
                colors.add(type.getFlashColor(config));
            }
        }
        return colors;
    }

    /** Whether the alert flashes the screen now, in either half of its flash. */
    boolean isFlashingScreen(AlertType type, long now)
    {
        return config.enableScreenFlash() && isTracking() && flashes(type, now);
    }

    /** The bright half of the alert's flash: its color on the screen, and its status panel row bright. */
    boolean isFlashPhaseOn(AlertType type, long now)
    {
        return type.isFlashPhaseOn(now, getFlashIntervalMillis());
    }

    // An alert flashes while it fires, unless the Click Pause holds it.
    private boolean flashes(AlertType type, long now)
    {
        return !isSilencedByClick(type) && isFlashing(type, now);
    }

    private long getFlashIntervalMillis()
    {
        return Math.max(MIN_FLASH_INTERVAL_MS, config.flashIntervalMs());
    }

    private boolean isFlashing(AlertType type, long now)
    {
        if (type == AlertType.AGGRO)
        {
            return aggroExpiredAwaitingReset || now < aggroFlashUntilMillis;
        }

        LoopAlert loop = loops.get(type);
        return loop != null ? loop.isRunning() : bursts.get(type).isFlashing(now);
    }

    /**
     * The Master Switch: off ends the session, silencing every alert, and keeps a new one from starting; on starts
     * one fresh, as logging in does, so Idle and Logout count from now rather than from before it was off.
     */
    private void followMasterSwitch()
    {
        if (!config.masterSwitch())
        {
            endSession();
        }
        else if (!sessionActive && client.getGameState() == GameState.LOGGED_IN)
        {
            startSession();
        }
    }

    private void startSession()
    {
        sessionActive = true;
        resetAlertState();
        markUserInteractionNow();
        resetActivityTracking();
        lastKeyboardIdleTicks = client.getKeyboardIdleTicks();
        evaluateAlerts();
    }

    private void endSession()
    {
        sessionActive = false;
        resetAlertState();
        skillXpCache.clear();
        forestryMarkers.clear();
        forestryGoneSince.clear();
        lastPlayerWorldPoint = null;
        lastPlayerAnimation = -1;
        lastKeyboardIdleTicks = -1;
    }

    private void resetAlertState()
    {
        loops.values().forEach(LoopAlert::stop);
        bursts.values().forEach(BurstAlert::clear);
        clearAggroAlert();
        alertsPausedUntilMillis = 0L;
        lastRandomEventTriggerMillis = 0L;
        playerMovingThisTick = false;
    }

    private boolean isTracking()
    {
        return sessionActive && config.masterSwitch() && client.getGameState() == GameState.LOGGED_IN && !isStartupDelayActive();
    }

    private void evaluateAlerts()
    {
        if (!isTracking())
        {
            return;
        }

        loops.get(AlertType.HEALTH).setFiring(isAlertEnabled(AlertType.HEALTH)
            && client.getBoostedSkillLevel(Skill.HITPOINTS) < config.healthThreshold());
        loops.get(AlertType.PRAYER).setFiring(isAlertEnabled(AlertType.PRAYER)
            && client.getBoostedSkillLevel(Skill.PRAYER) < config.prayerThreshold());
        loops.get(AlertType.IDLE).setFiring(isAlertEnabled(AlertType.IDLE) && !isIdleHeldByAnimation()
            && getIdleDurationMillis() >= getIdleThresholdMillis());
        loops.get(AlertType.LOGOUT).setFiring(isAlertEnabled(AlertType.LOGOUT)
            && getMillisSinceUserInteraction() >= getLogoutWarningMillis());
        evaluateAggroTimer();
    }

    private void onUserInteraction()
    {
        if (client.getGameState() != GameState.LOGGED_IN)
        {
            return;
        }

        markUserInteractionNow();
        loops.get(AlertType.LOGOUT).stop();
        bursts.values().forEach(BurstAlert::acknowledge);

        long pauseMs = Math.max(0, config.interactionPauseMs());
        if (pauseMs > 0)
        {
            alertsPausedUntilMillis = System.currentTimeMillis() + pauseMs;
        }
    }

    /** Inside the Click Pause, alerts that dismiss on click hold their sound and flash; the rest keep going. */
    private boolean isSilencedByClick(AlertType type)
    {
        return type.dismissesOnClick(config) && areAlertsPaused();
    }

    private void beep()
    {
        if (!externalSoundMuted && config.enableAllSoundAlerts() && !isStartupDelayActive())
        {
            playAlertSound();
        }
    }

    /** The system beep, or the chosen game sound at the chosen volume, on the client thread it needs. */
    private void playAlertSound()
    {
        AlertSound sound = config.alertSound();
        int soundEffectId = sound != null ? sound.soundEffectId(config) : -1;
        if (soundEffectId < 0)
        {
            Toolkit.getDefaultToolkit().beep();
            return;
        }

        int volume = Math.max(1, Math.min(SoundEffectVolume.HIGH, config.soundVolume()));
        clientThread.invoke(() -> client.playSoundEffect(soundEffectId, volume));
    }

    // Activity tracking

    @SuppressWarnings("deprecation") // OVERALL is deprecated but still part of Skill.values()
    private static boolean isTrainableSkill(Skill skill)
    {
        return skill != null && skill != Skill.OVERALL;
    }

    private void updateActivityFromXp(Skill skill, int currentXp)
    {
        if (!isTrainableSkill(skill) || currentXp < 0)
        {
            return;
        }

        Integer previousXp = skillXpCache.put(skill, currentXp);
        if (previousXp != null && currentXp > previousXp)
        {
            markActivityNow();
            if (xpWarmupTicks == 0)
            {
                xpRates.gain(skill, currentXp - previousXp, System.currentTimeMillis());
            }
        }
    }

    private void updateActivityFromHybridSignals()
    {
        Player localPlayer = client.getLocalPlayer();
        if (localPlayer == null)
        {
            playerMovingThisTick = false;
            return;
        }

        boolean active = false;
        boolean moved = false;

        WorldPoint currentPoint = localPlayer.getWorldLocation();
        if (currentPoint != null)
        {
            if (lastPlayerWorldPoint != null && !lastPlayerWorldPoint.equals(currentPoint))
            {
                active = true;
                moved = true;
            }
            lastPlayerWorldPoint = currentPoint;
        }

        playerMovingThisTick = moved;

        // Pause the idle timer while animating whenever the active preset/config holds Idle on animation;
        // otherwise a repeating animation only counts once on start and XP drops cover the rest.
        int currentAnimation = localPlayer.getAnimation();
        if (currentAnimation != -1
            && (currentPreset().holdsIdleWhileAnimating(config) || currentAnimation != lastPlayerAnimation))
        {
            active = true;
        }
        lastPlayerAnimation = currentAnimation;

        if (localPlayer.getInteracting() != null && !localPlayer.getInteracting().isDead())
        {
            active = true;
        }

        if (active)
        {
            markActivityNow();
        }
    }

    private void resetActivityTracking()
    {
        markActivityNow();
        skillXpCache.clear();
        playerMovingThisTick = false;
        lastPlayerWorldPoint = null;
        lastPlayerAnimation = -1;

        Player localPlayer = client.getLocalPlayer();
        if (localPlayer != null)
        {
            lastPlayerWorldPoint = localPlayer.getWorldLocation();
            lastPlayerAnimation = localPlayer.getAnimation();
        }
        if (xpWarmupTicks == 0)
        {
            seedSkillXp();
        }
    }

    private boolean hasSyncedSkillXp()
    {
        for (Skill skill : Skill.values())
        {
            if (isTrainableSkill(skill) && client.getSkillExperience(skill) > 0)
            {
                return true;
            }
        }
        return false;
    }

    private void seedSkillXp()
    {
        for (Skill skill : Skill.values())
        {
            int xp = isTrainableSkill(skill) ? client.getSkillExperience(skill) : -1;
            if (xp >= 0)
            {
                skillXpCache.put(skill, xp);
            }
        }
    }

    private void markActivityNow()
    {
        lastActivityMillis = System.currentTimeMillis();
    }

    private void markUserInteractionNow()
    {
        lastUserInteractionMillis = System.currentTimeMillis();
    }

    // Random events

    private void maybeTriggerRandomEventAlert(NPC npc)
    {
        // Forestry NPCs are not random events, though Pheasant Control's is also called Freaky Forester.
        if (npc == null || !isTracking() || !isAlertEnabled(AlertType.RANDOM)
            || ForestryEvent.forNpc(npc.getId()) != null || !isLikelyRandomEventNpc(npc))
        {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastRandomEventTriggerMillis < Math.max(0L, config.randomEventCooldownMs()))
        {
            return;
        }

        lastRandomEventTriggerMillis = now;
        bursts.get(AlertType.RANDOM).trigger();
    }

    private boolean isLikelyRandomEventNpc(NPC npc)
    {
        if (matchesRandomEventNpcName(npc.getName()))
        {
            return true;
        }

        NPCComposition composition = npc.getTransformedComposition();
        if (composition == null)
        {
            composition = npc.getComposition();
        }
        if (composition == null)
        {
            return false;
        }

        return hasAction(composition.getActions(), "dismiss");
    }

    private static boolean hasAction(String[] actions, String actionName)
    {
        if (actions == null)
        {
            return false;
        }

        for (String action : actions)
        {
            if (actionName.equalsIgnoreCase(action))
            {
                return true;
            }
        }
        return false;
    }

    // Forestry events

    private void forestryMarkerAppeared(ForestryEvent forestryEvent)
    {
        if (forestryEvent == null || forestryMarkers.merge(forestryEvent, 1, Integer::sum) > 1)
        {
            return;
        }

        // First marker on screen: a new event, unless this one only just went away.
        Long goneSince = forestryGoneSince.remove(forestryEvent);
        if (goneSince != null && System.currentTimeMillis() - goneSince < FORESTRY_REARM_MS)
        {
            return;
        }

        if (isTracking() && isAlertEnabled(AlertType.FORESTRY) && forestryEvent.isWanted(config))
        {
            lastForestryEvent = forestryEvent;
            bursts.get(AlertType.FORESTRY).trigger();
        }
    }

    private void forestryMarkerGone(ForestryEvent forestryEvent)
    {
        Integer markers = forestryEvent != null ? forestryMarkers.get(forestryEvent) : null;
        if (markers == null)
        {
            return;
        }

        if (markers > 1)
        {
            forestryMarkers.put(forestryEvent, markers - 1);
        }
        else
        {
            forestryMarkers.remove(forestryEvent);
            forestryGoneSince.put(forestryEvent, System.currentTimeMillis());
        }
    }

    private void markForestryEventsGone()
    {
        long now = System.currentTimeMillis();
        forestryMarkers.keySet().forEach(forestryEvent -> forestryGoneSince.put(forestryEvent, now));
        forestryMarkers.clear();
    }

    /** The Forestry event that last raised the alert, named on the panel while it fires. */
    ForestryEvent getLastForestryEvent()
    {
        return lastForestryEvent;
    }

    // Aggro timer

    /** OSRS mode follows the game's own timer and unaggressive area; Custom Minutes is a plain repeating timer. */
    boolean usesAggroArea()
    {
        return config.timerMode() == TimerMode.OSRS_AGGRO_10_MIN;
    }

    AggroArea getAggroArea()
    {
        return aggroArea;
    }

    /** Show Area Lines, in OSRS mode, while the preset (or Custom) has Aggro on. */
    boolean shouldShowAggroAreaLines()
    {
        return config.masterSwitch() && config.showAggroAreaLines() && usesAggroArea() && isAlertEnabled(AlertType.AGGRO)
            && client.getGameState() == GameState.LOGGED_IN;
    }

    private void evaluateAggroTimer()
    {
        if (!isAlertEnabled(AlertType.AGGRO))
        {
            clearAggroAlert();
            return;
        }

        if (aggroAlertPending)
        {
            fireAggroAlert();
            return;
        }

        if (!usesAggroArea())
        {
            startAggroTimer();
        }
        else if (!aggroExpiredAwaitingReset && aggroArea.hasExpired(System.currentTimeMillis()))
        {
            // Checked every tick rather than scheduled: walking, teleporting and logging in all move the game's timer.
            onAggroTimerDue();
        }
    }

    // Custom Minutes only. In OSRS mode the countdown is the area's.
    private void startAggroTimer()
    {
        if (isActive(aggroFuture))
        {
            return;
        }

        scheduleAggroAlert(getAggroIntervalMillis());
    }

    private void scheduleAggroAlert(long delayMs)
    {
        long boundedDelay = Math.max(1000L, delayMs);
        nextAggroAlertMillis = System.currentTimeMillis() + boundedDelay;
        aggroFuture = scheduler().schedule(this::onAggroTimerDue, boundedDelay, TimeUnit.MILLISECONDS);
    }

    private void onAggroTimerDue()
    {
        if (!sessionActive || !isAlertEnabled(AlertType.AGGRO))
        {
            nextAggroAlertMillis = 0L;
            return;
        }

        if (config.timerMode() == TimerMode.OSRS_AGGRO_10_MIN)
        {
            // Aggro has worn off: keep alerting until the player leaves the area or resets the timer.
            aggroExpiredAwaitingReset = true;
            aggroAlertPending = false;
            nextAggroAlertMillis = 0L;
            aggroFuture = scheduleRepeating(this::onAggroExpiredTick);
            return;
        }

        fireAggroAlert();
        scheduleAggroAlert(getAggroIntervalMillis());
    }

    private void onAggroExpiredTick()
    {
        if (!isSilencedByClick(AlertType.AGGRO) && !playerMovingThisTick)
        {
            beep();
        }
    }

    /** Beeps once, or holds the alert until the player is no longer clicking or moving. */
    private void fireAggroAlert()
    {
        if (isSilencedByClick(AlertType.AGGRO) || playerMovingThisTick)
        {
            aggroAlertPending = true;
            return;
        }

        aggroAlertPending = false;
        beep();
        aggroFlashUntilMillis = System.currentTimeMillis() + AGGRO_FLASH_WINDOW_MS;
    }

    /** Follows the area one tick. When it moves, the game has restarted its timer, so a running alert is over. */
    private void updateAggroArea()
    {
        Player localPlayer = client.getLocalPlayer();
        WorldPoint location = localPlayer != null ? localPlayer.getWorldLocation() : null;
        if (location != null && aggroArea.update(location, System.currentTimeMillis()) && usesAggroArea())
        {
            clearAggroAlert();
        }
    }

    /** Only logging out and in touch the area: logging out saves it per RuneScape profile, the next login reads it. */
    private void followAggroAreaAcrossLogins(GameState state)
    {
        long now = System.currentTimeMillis();
        switch (state)
        {
            case LOGGING_IN:
                aggroArea.loggingIn();
                break;
            case LOGGED_IN:
            {
                Player localPlayer = client.getLocalPlayer();
                aggroArea.loggedIn(configManager, localPlayer != null ? localPlayer.getWorldLocation() : null, now);
                break;
            }
            case LOGIN_SCREEN:
                aggroArea.loggedOut(configManager, now);
                break;
            default:
                break;
        }
    }

    /**
     * Reset Aggro Timer, on the status panel's Shift + right-click menu. In OSRS mode the tile you stand on becomes
     * a fresh area center, as if you had just left both areas; in Custom Minutes the interval starts over.
     */
    void resetAggroTimer()
    {
        if (usesAggroArea())
        {
            Player localPlayer = client.getLocalPlayer();
            aggroArea.reset(localPlayer != null ? localPlayer.getWorldLocation() : null, System.currentTimeMillis());
        }

        clearAggroAlert();
        if (isTracking() && isAlertEnabled(AlertType.AGGRO) && !usesAggroArea())
        {
            startAggroTimer();
        }
    }

    private void clearAggroAlert()
    {
        stopAggroTimer();
        aggroExpiredAwaitingReset = false;
        aggroAlertPending = false;
        aggroFlashUntilMillis = 0L;
    }

    private void stopAggroTimer()
    {
        cancel(aggroFuture);
        aggroFuture = null;
        nextAggroAlertMillis = 0L;
    }

    long getAggroIntervalMillis()
    {
        if (usesAggroArea())
        {
            return AggroArea.AGGRESSIVE_TIME_MS;
        }
        return TimeUnit.MINUTES.toMillis(Math.max(1, config.timerMinutes()));
    }

    // Status panel readouts

    /** When Aggro is due: in OSRS mode the area's timer, which is 0 until the area is known. */
    long getNextAggroAlertMillis()
    {
        return usesAggroArea() ? aggroArea.getEndMillis() : nextAggroAlertMillis;
    }

    long getIdleDurationMillis()
    {
        return System.currentTimeMillis() - lastActivityMillis;
    }

    GuardLures getGuardLures()
    {
        return guardLures;
    }

    /** In Port Piscarilius with Guard Lures on, as of the last tick: the guards' rows show. */
    boolean isGuardLuresShown()
    {
        return guardLuresShown;
    }

    /** Reads the guards; false outside Port Piscarilius, or with no local player yet (logging in). */
    private boolean readGuardLures()
    {
        Player localPlayer = client.getLocalPlayer();
        WorldView worldView = client.getTopLevelWorldView();
        return localPlayer != null && worldView != null
            && guardLures.update(localPlayer.getWorldLocation(), worldView.npcs());
    }

    /** Idle fires once you've been idle this long. */
    long getIdleThresholdMillis()
    {
        return config.idleThresholdMs();
    }

    /** Idle waits while you animate: under every preset, and under Custom with Suppress While Animating. */
    boolean isIdleHeldByAnimation()
    {
        return currentPreset().holdsIdleWhileAnimating(config) && getCurrentAnimationId() != -1;
    }

    /** Time since the last click or key press: the clock Logout's warning and the game's logout run on. */
    long getMillisSinceUserInteraction()
    {
        return System.currentTimeMillis() - lastUserInteractionMillis;
    }

    /** Logout warns once you've gone this long without a click or key press. */
    long getLogoutWarningMillis()
    {
        return Math.max(60_000L, config.logoutWarningMs());
    }

    long getLogoutTimerRemainingMillis()
    {
        int idleTimeoutTicks = client.getIdleTimeout();
        long gameLogoutMillis = idleTimeoutTicks > 0
            ? (long) idleTimeoutTicks * Constants.CLIENT_TICK_LENGTH
            : TimeUnit.MINUTES.toMillis(targetGameLogoutMinutes());
        return Math.max(0L, gameLogoutMillis - getMillisSinceUserInteraction());
    }

    long getPauseRemainingMillis()
    {
        return Math.max(0L, alertsPausedUntilMillis - System.currentTimeMillis());
    }

    int getCurrentAnimationId()
    {
        Player localPlayer = client.getLocalPlayer();
        return localPlayer != null ? localPlayer.getAnimation() : -1;
    }

    private boolean areAlertsPaused()
    {
        return System.currentTimeMillis() < alertsPausedUntilMillis;
    }

    private boolean isStartupDelayActive()
    {
        return System.currentTimeMillis() < startupDelayUntilMillis;
    }

    // Scheduling

    private synchronized ScheduledExecutorService scheduler()
    {
        if (scheduler == null || scheduler.isShutdown())
        {
            scheduler = Executors.newSingleThreadScheduledExecutor(r ->
            {
                Thread thread = new Thread(r, "consts-exp-alerts");
                thread.setDaemon(true);
                return thread;
            });
        }
        return scheduler;
    }

    private synchronized void shutdownScheduler()
    {
        if (scheduler != null)
        {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    private ScheduledFuture<?> scheduleRepeating(Runnable action)
    {
        long interval = Math.max(MIN_REPEAT_INTERVAL_MS, config.repeatIntervalMs());
        return scheduler().scheduleAtFixedRate(action, 0L, interval, TimeUnit.MILLISECONDS);
    }

    private static boolean isActive(ScheduledFuture<?> future)
    {
        return future != null && !future.isDone();
    }

    private static void cancel(ScheduledFuture<?> future)
    {
        if (future != null)
        {
            future.cancel(false);
        }
    }

    /** Beeps every repeat interval for as long as its condition holds (Health, Prayer, Idle, Logout). */
    private final class LoopAlert
    {
        private final AlertType type;
        private ScheduledFuture<?> future;

        private LoopAlert(AlertType type)
        {
            this.type = type;
        }

        synchronized void setFiring(boolean firing)
        {
            if (!firing)
            {
                stop();
            }
            else if (!isActive(future))
            {
                future = scheduleRepeating(() ->
                {
                    if (!isSilencedByClick(type))
                    {
                        beep();
                    }
                });
            }
        }

        synchronized void stop()
        {
            cancel(future);
            future = null;
        }

        synchronized boolean isRunning()
        {
            return isActive(future);
        }
    }

    /**
     * Sounds after a one-off trigger such as a chat message until a click dismisses it or Give Up After runs out. A
     * dismissed alert then ignores its trigger for Quiet After Dismiss, so a repeating message doesn't start it again.
     */
    private final class BurstAlert
    {
        private final AlertType type;
        private ScheduledFuture<?> future;
        private long giveUpAtMillis;
        private long quietUntilMillis;
        private volatile long flashUntilMillis;
        private volatile long panelUntilMillis;

        private BurstAlert(AlertType type)
        {
            this.type = type;
        }

        synchronized void trigger()
        {
            long now = System.currentTimeMillis();
            if (!isAlertEnabled(type) || now < quietUntilMillis)
            {
                return;
            }

            stop();
            giveUpAtMillis = now + TimeUnit.SECONDS.toMillis(Math.max(1, config.giveUpAfterSeconds()));
            future = scheduleRepeating(this::tick);
        }

        private synchronized void tick()
        {
            long now = System.currentTimeMillis();
            if (!sessionActive || !isAlertEnabled(type) || now >= giveUpAtMillis)
            {
                stop();
                return;
            }

            if (isSilencedByClick(type))
            {
                return;
            }

            beep();
            flashUntilMillis = now + BURST_FLASH_WINDOW_MS;
            panelUntilMillis = now + BURST_PANEL_WINDOW_MS;
        }

        /** A click or key press dismisses the alert if it is set to, and keeps it quiet for a while after. */
        synchronized void acknowledge()
        {
            long now = System.currentTimeMillis();
            boolean sounding = isActive(future) || now < panelUntilMillis;
            if (!sounding || !type.dismissesOnClick(config))
            {
                return;
            }

            clear();
            quietUntilMillis = now + TimeUnit.SECONDS.toMillis(Math.max(0, config.quietAfterDismissSeconds()));
        }

        synchronized void clear()
        {
            stop();
            flashUntilMillis = 0L;
            panelUntilMillis = 0L;
            quietUntilMillis = 0L;
        }

        boolean isFlashing(long now)
        {
            return now < flashUntilMillis;
        }

        boolean isPanelLit(long now)
        {
            return now < panelUntilMillis;
        }

        private void stop()
        {
            cancel(future);
            future = null;
        }
    }
}
