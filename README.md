# CineFile

A client-side Fabric mod that picks cinematic camera shots from a [Flashback](https://modrinth.com/mod/flashback/) recording and adds them to the timeline while you watch.

The mod source, Gradle build, and Java tests live in [`fabric/`](fabric/).

## Requirements

- Minecraft 26.4 or 26.4.1
- Java 25
- Fabric Loader 0.20.1 or newer
- Fabric API
- Flashback 0.50.x
- Mod Menu

## Build and install

With Java 25 installed, run from the repository root:

```bash
cd fabric
./gradlew build
```

On Windows, use `gradlew.bat build`. The build runs the Java tests and produces the mod jar in `fabric/build/libs/` (relative to the repository root). Copy `cinefile-<version>.jar`, not the `-sources.jar`, to your Minecraft instance's `mods/` folder alongside Fabric API, Flashback, and Mod Menu. Launch the instance with Fabric Loader.

Flashback is downloaded as a build dependency; it isn't bundled in the mod jar.

To run just the tests from `fabric/`, use `./gradlew test`. The optional real-replay test requires `CINEFILE_TEST_REPLAY` (the replay zip path) and `CINEFILE_TEST_EXPECT` (comma-separated pose count, cut count, and total ticks); it is skipped when those variables are unset.

## Use

Open a replay in Flashback and click **Auto Create** in the top row. A dialog shows the clip count, estimated cost, and a budget for this run. Click **Start** to begin. Clips appear as they are verified. The button shows `Cancel (placed/target)` while it runs. The budget starts at **Max spend** and does not change that setting.

Existing tracks are kept, and only empty time is used. Each placed clip can be undone on its own.

## Direct shots from an MCP client

Auto Create picks shots for you. With the MCP server on, you can instead ask an MCP client such as Claude Code for the shots you want, and it previews and places them in the open replay. The two are separate: MCP needs no API key in CineFile, and Auto Create works the same whether MCP is on or off. They can't run at the same moment.

1. In settings, turn on **Let an MCP client direct**, click **Copy command**, and close settings.
2. Run the copied command once in a terminal. To connect a different Minecraft instance later, run `claude mcp remove --scope user cinefile` first, then that instance's command.
3. Open a replay in Flashback, start Claude Code, and ask, for example, "make a 3-minute cut of the castle build".

You sign in to your own client; CineFile never sees that login. The client's usage counts against your own plan or API key.

| Tool | What it does |
|------|--------------|
| `get_replay_info` | Length, players, teleports, used time, styles, and your CineFile settings. |
| `list_windows` | Free, active time windows spread over the replay. |
| `preview_shot` | Runs the clip checks below and returns screenshots from the start, middle, and end. Takes a style preset, or exact start and end cameras. |
| `place_shot` | Places a previewed shot that passed the checks. One undo step. |
| `finish_scene` | Fills gaps between the placed shots and sets the export range if there is none. |

Previews move the playhead. The top row shows what the client is doing, with a `Cancel` button.

## What each clip is checked for

The camera path is checked in the real world at that moment in the replay.

| Setting | Meaning |
|---------|---------|
| Reject cuts | Drops clips where the player teleports. |
| Reject dimension changes | Drops clips where the player changes dimension. |
| Reject camera through blocks | Drops clips where the camera passes through blocks, sits in glass, or comes within 0.2 blocks of a solid surface. Also rejects unloaded chunks, since they can't be checked. `straight-dolly` first shortens its move along the same line, and only tries another shot if it would move under 1 block. |
| Reject blocked view | Drops clips where the player is hidden in more than a quarter of the checks. |
| Reject player off screen | Drops clips where the player is off screen for more than a quarter of the checks. |
| Teleport distance | How far the player must jump, in blocks, to count as a teleport. |
| Check every N ticks | How often the camera path is sampled. |

## Other tools

- **Cut** opens a menu with **Remove all cuts** and **Reset cuts**. Each asks first. Reset removes all cuts and adds one in each gap of 5+ ticks between camera tracks, using the current cut length. Each action is one undo step. Undo restores cuts but not their names, matching Delete All's limit.
- To add a cut, click **Add Element** in the timeline, then **Cut**. It runs from the playhead to 5 seconds later. Drag its keyframes to change the range.
- **Delete All** asks first, then removes every track from the current scene and clears the export range. Undo restores the tracks, but not the range or custom track names.
- Scrolling: the wheel scrolls tracks, Ctrl+wheel zooms, and Shift+wheel pans.

## Cuts and short timelapses

Cut length 0 removes all frames between the two keyframes. Cut length 1 or more plays a normal timelapse of that length.

Sounds inside a cut are dropped in preview and export, including sounds from note blocks, pistons, and other block and entity events. Particles are cleared when a cut ends, including any from before it. A jukebox song that starts inside a cut starts when the cut ends, at the position it would have reached. A song already playing when a cut starts keeps its position, so it is out of sync after the cut.

Short timelapses leave stray frames from the middle of the skipped range. Measured on Flashback 0.43.6's export code for a 1-tick timelapse: 1 frame at 24 or 30 fps, 2-3 at 60, and 5-6 at 120.

Cuts are saved as timelapse tracks, so the replay still opens without this mod. A length-0 cut then plays as a 1-tick timelapse. Export still simulates the ticks inside a cut, so very long cuts export more slowly.

A timelapse also changes how Flashback times later camera moves: its speed carries on after the track ends, until the next speed change. Very fast timelapses can make later cameras stutter. Length 0 cuts are not affected.

## Settings and API keys

Open settings through Mod Menu.

| Setting | Meaning |
|---------|---------|
| API key | Key for your AI provider. Leave blank to use heuristics only. |
| Base URL | Any OpenAI-compatible API. DeepSeek by default. |
| Model | Model name sent to the API. |
| Max spend | Default budget for each run, estimated at DeepSeek prices. |
| Think harder | Lets the model use its default reasoning effort instead of low, which costs more. |
| Screenshot review | Sends screenshots to the model for review. Off by default. |
| Let an MCP client direct | Runs the MCP server. Off by default. |
| Port | Port for the MCP server. 28461 by default. Run the setup command again after changing it. |
| Claude Code setup | Copies the command that connects Claude Code. |
| Project | Your project description, sent to the API and to a connected MCP client. |
| Clip length | Target length of each clip. |
| Total duration | Target length of the whole scene. |
| Style | Shot style. `auto` by default. `straight-dolly` moves level and straight, forward or back, trying both. `top-down` looks straight down and moves slightly up or down, trying both; focus levels don't change it. |
| Focus level | `Auto` tries player center, eye level, high angle, and low angle, then keeps the best shot that passes checks. You can also fix one of those levels or choose the style preset. |
| Focus player | `auto` compares every player the recording saw, shot by shot. A player can only be filmed while they were near the recording player. Enter a UUID to follow one player; a UUID absent from the replay stops the run with an error. |
| Tries per clip | How many candidates to try per clip. 5 by default; Auto also tries each candidate at every focus level. |
| Plain camera elements | Off by default. When Auto Create places a clip, removes the `CineFile: ` name from that clip and earlier CineFile clips in the scene, so they show as normal Camera elements. Each clip stays its own track. |
| Fill gaps with | What goes between placed clips: a cut, a 1-second timelapse, or nothing. |
| Cut length | Length in ticks of newly made cuts. See above. |

Leaving the key blank uses heuristics only.

Camera distance, side offset, and orbit adjust to the replay's FOV, using 53 degrees as the reference. The replay uses Flashback's FOV override when enabled, or the game's FOV otherwise.

## Privacy

The key is stored in plain text in `config/cinefile.json`, owner-only where the OS allows.

Plain `http://` is refused except for localhost.

Shot timings and your project description go to the API. Screenshots go only if Screenshot review is on, and it is off by default.

The MCP server is off by default. When on, it accepts connections only from this computer and only with its token, which is also stored in `config/cinefile.json`. The setup command contains that token, so don't share it. A connected client receives shot data, your project description, player UUIDs and positions, and screenshots of your world, even when Screenshot review is off.
