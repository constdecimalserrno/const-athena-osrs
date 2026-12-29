# consts-OwO-Bridge

Connects RuneLite to a local [OwO Mux](https://github.com/OwO-Workshop/owo-mux) instance over `~/Library/Application Support/owo/mux/control.sock`: shows RuneLite as a session in the OwO Mux sidebar, surfaces `consts-EXP` alerts and logged-out status, hands off alert chimes while connected, pixel-locks RuneLite into OwO Mux's center stage pane, and docks `consts-Models` Export Model viewer windows as separate OwO Mux sessions. Gracefully no-ops when OwO Mux is not installed or running, and automatically yields window docking and `consts-EXP` chime control if OwO Core's `owo-osrs-bridge` (`dev.owo.osrs.OwoOsrsBridgePlugin`) is enabled in RuneLite.

## Sidebar panel

Click the **OwO** icon in RuneLite's sidebar for the master switch, bridge settings, and an overview of OwO Mux.

## Settings

| Setting | Default | What it does |
|---|---|---|
| Enable OwO Mux Bridge | On | Master switch for connecting RuneLite to a local OwO Mux instance. |
| Mute Chimes When Connected | On | Silences `consts-EXP` alert chimes while connected to OwO Mux; chimes resume if OwO Mux disconnects. |
| Dock to Terminal Pane | On | Pixel-locks RuneLite onto OwO Mux's center stage pane when selected, and parks behind OwO Mux when another session is selected. |
| Session Title | `OSRS` | Title shown for this RuneLite session in the OwO Mux sidebar. |
| Session Folder | *(blank)* | Optional OwO Mux sidebar folder for this session. |
| owo-mux Binary Path | *(blank)* | Optional override for the OwO Mux `control.sock` path; leave blank to use `~/Library/Application Support/owo/mux/control.sock`. |

## License

[MIT](LICENSE). `ConfigSidePanel.java` is ported from RuneLite's Configuration panel by Adam (BSD 2-Clause, see [NOTICE](NOTICE)).
