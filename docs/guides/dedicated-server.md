# MCM8 for dedicated NeoForge servers

Install the same MCM8 JAR on the Minecraft 1.21.1 NeoForge server and on each player's client. Keep Java 21 on the server. Enable the optional web service by creating `config/mcm8-web.properties` before server startup.

```properties
bind=127.0.0.1
port=8787
map.access=password
map.players=false
map.history.access=private
```

Use `map.access=off` for pack sync only, `public` to share the map, or `password` to enable the `viewer` account. For password mode, set the server process environment variable `MCM8_MAP_PASSWORD`. Use a long unique password. The online count is available to map viewers independently of the player location setting.

## HTTPS routes

Put a reverse proxy with a valid HTTPS certificate in front of the loopback HTTP listener. Keep Minecraft authentication enabled. Do not publish the internal HTTP port. For a Minecraft address of `play.example.net:25565`, proxy `https://play.example.net/.well-known/mcm8/25565.json` to the same path on the internal listener. Proxy `https://play.example.net/map/` and its subpaths to the same paths internally. Preserve the prefix and the Authorization header when using the built-in map password. For administrator-hosted pack files, use a separate read-only route on the same HTTPS origin. Never expose the server's instance or configuration directory as a web root.

The discovery URL uses the Minecraft port the player enters. The loopback web handler uses the dedicated server's configured Minecraft port. If Docker or port forwarding makes those ports different, rewrite the public discovery path to the internal one in the proxy.

Clients can explicitly configure a separate HTTPS endpoint in their local `config/mcm8-pack-endpoints.properties` if the Minecraft host and web host differ. Escape the colon in the key:

```properties
play.example.net\:25565=https://packs.example.net/.well-known/mcm8/25565.json
```

## Publish a pack

Set `config/mcm8-pack.json` on the dedicated server. Update the `revision` whenever the pack changes and publish using an atomic rename. Wait until the corresponding server mods are active before advertising them to clients. Server-only files stay off the manifest. The installed server mods and this reviewed manifest are separate administrator responsibilities.

Add an optional `summary` alongside `revision` to tell players what changed. Write a single public line of up to 160 UTF-16 code units. Omit formatting codes, control characters and private information. MCM8 0.3.42 and newer show the text as server notes during review and installation, including trusted updates. The game narrator can read it with the screen title. Earlier clients ignore the field. Editing this text alone leaves the download plan and restart decision unchanged.

```json
{
  "schema": 1,
  "revision": "2026-12-07.1",
  "summary": "New railway quests and two extra train stations to explore.",
  "files": [
    {
      "id": "examplemod",
      "kind": "required",
      "version": "1.2.3",
      "target": "mods/examplemod-1.2.3.jar",
      "url": "https://play.example.net/files/examplemod-1.2.3.jar",
      "sha256": "replace-with-64-lowercase-hex-characters",
      "size": 12345
    }
  ]
}
```

Kinds are `required`, `recommended`, `client`, and `config`. Use the NeoForge mod ID for mod entries. Preserve the same ID across updates, even if the filename changes. Direct Modrinth and CurseForge CDN URLs and files on the manifest's HTTPS origin are accepted. Check the license before hosting a JAR. Create a dependency-resolved draft with the operator commands `/mcm8pack modrinth <project>` or `/mcm8pack curseforge <project-id>`. For CurseForge, supply the server environment variable `MCM8_CURSEFORGE_API_KEY`. Review draft entries and their scope before activation. Draft commands never publish a manifest.

For a first-join setup, have players install MCM8 0.3.2 or later in a fresh Minecraft 1.21.1 NeoForge profile with the pack's required NeoForge version. They can join the normal Minecraft address and review the install prompt before MCM8 downloads anything. MCM8 0.3.41 supports up to 1,024 files and 4 GiB in total, including recommended items. Each JAR or resource/shader archive can be up to 160 MiB. Each config or default file can be up to 8 MiB. Manifest JSON is limited to 1 MiB.

For packs over 1 GiB, update the server first. The built-in discovery endpoint sets `minimumMcm8Version` to at least `0.3.41` so updater-enabled clients can upgrade before sync. If hosting a static manifest, include this field yourself. Leave free space for staged downloads and backups as well as the installed pack.

The standard managed paths include supported files under `config/fancymenu/`, macOS window icons under `config/fancymenu/assets/`, `config/simple-rpc/simple-rpc.toml`, `config/sdrp-common.json5`, `config/discordrpc.json`, and `config/discordrpc.toml`. Include the assets referenced by a FancyMenu layout or options file at the exact paths they expect. Other config paths require a local client allowlist entry in `config/mcm8-sync-allowlist.txt`. Review configurations for secrets before publishing. Configs apply at the next launch. Players must resolve a conflict if a managed file already exists with unrelated contents. Existing unrelated mods and configs are preserved. Use separate launcher instances for separate server-managed packs once a pack owns files in an instance.

## Operator uploads

With an MCM8 0.3.19 client and compatible dedicated server, an operator can select a catalog project under **H → Browse → Send to server**. This stages the selected release independently of local installation. Dependencies can be submitted separately. The server checks its own operator list and the active player connection, verifies the SHA-256 and archive structure, and stores accepted bytes under `modreloader/server-uploads/`. Transfers use the Minecraft connection. No upload port or proxy route is needed. Limits are 128 MiB per JAR, four simultaneous uploads, and 512 MiB or 128 files in the inbox. An interrupted transfer can be retried.

On an MCM8 0.3.28 client, a level-four operator can open **H → Activity → Server uploads**, select a filename and click **Install on server**. The inbox opens after a successful upload if the operator is still browsing. The client sends the exact checksum behind that button. This UI also works with earlier servers that support the upload inbox.

The console and older clients can use `/mcm8pack uploads` and `/mcm8pack accept-upload <sha256>`. Only approve JARs from publishers you trust. The server verifies the bytes and links the approved file into `mods/` without overwriting an existing filename. The inbox and mods directory must share a filesystem that supports hard links. A server restart can still be necessary. Add the approved project and its dependencies to the reviewed client manifest separately if joining players need them. To discard a staged upload, remove its file from the server upload inbox.

## Trust and recovery

**Only sync packs from people you trust. Mods execute Java code with Minecraft's permissions. HTTPS identifies the web origin and SHA-256 verifies the advertised bytes. Neither guarantees the safety of the software.** Review the files and any removals in the first-join prompt. Select a one-time approval or explicitly permit future updates from the same HTTPS endpoint. Use `/modreloader pack revoke` while in game to stop automatic updates. Configs can influence the behavior of the mods that read them.

MCM8 checks the manifest before opening the Minecraft connection so missing registries do not prevent an update offer. After a successful install it makes one reconnect attempt. A failed download or checksum leaves the installed files alone. If the launcher cannot restart, MCM8 restores the previous files. If Minecraft restarts but cannot reconnect, select **Close and restore**. The recovery process waits for Minecraft to exit before restoring files so loaded mods cannot recreate configs during rollback. Reopen Minecraft after recovery finishes. If a file changed outside MCM8, the recovery process preserves it and keeps the journal for review. Recovery errors are recorded in `modreloader/pack/rollback-worker.log`.

MCM8 preserves backups and the pending journal under `modreloader/pack/` if a launcher or JVM stops before completing the update. For manual recovery, close Minecraft, read `pending.json`, and review each `changes` entry. Restore `backup-<previous SHA-256>` to the target when a previous digest exists. If there was no previous file, remove only the file whose hash matches the journal's `next` value. Save the journal's `state` as `state.json` and remove the pending journal and resume marker after recovery.

## Terrain map

The 2D and Angled views share world coordinates, dimension, zoom, and layer settings. The Angled projection is inspired by [Diorama](https://github.com/SunkenInTime/diorama). MCM8 renders saved surface heights and block colors, with headless biome tinting for grass, foliage, and water and lower-detail overview tiles at wider zooms. The viewer never generates chunks. Terrain becomes available after Minecraft saves it. The Nether shows its saved top surface, which usually includes the bedrock roof.

MCM8 0.3.13 adds `/map/blocks/{dimension-index}/{chunk-x}/{chunk-z}` for the live Angled view at zoom 14 and closer. The server reads saved block states and checks neighbouring chunks for exposed top and side faces. The mesh covers exterior air and skylit openings, including gaps under trees and bridges. Block shapes use full cubes and map colours, so slabs, stairs and custom models are approximate. A bounded cache holds recently requested chunks and meshes. Edits appear after Minecraft saves the affected region and the viewer refreshes. History continues to show the surface captured at the time.

The existing `/map/dimensions`, `/map/players`, and `/map/tile/{dimension-index}/{chunk-x}/{chunk-z}` GET routes remain available. The new viewer also uses `/map/online`, `/map/landmarks`, `/map/overview/…`, and `/map/history/…`. Proxy the whole `/map/` prefix, including the viewer script. Keep the listener on loopback and forward HTTPS requests, including the Authorization header. Keep proxy caching disabled for these routes.

### Camera and vegetation

In Angled view, left-drag pans and right-drag rotates or tilts the map. On a touchscreen, **Touch orbit** toggles between rotating and panning with one finger. Two fingers pan and pinch to zoom. With the map focused, Shift + arrow keys adjust the camera in 5° steps. The turn buttons still rotate by 90°. Shared links preserve rotation and tilt. Choose **Follow** in the player dropdown to stay centered across dimensions. The server samples visible players every five ticks. A visible live viewer polls twice per second and animates swings and paddles locally. Follow shows altitude, overhead cover and boat type. Equipment appears directly on the close-up character. A visible player's name tag stays readable through terrain. Overhead cover can include structures and dimension ceilings. Up close, the character model uses each visible player's skin and turns with them. At lower zoom levels, their face appears above their name.

For version 0.3.16, rebuild the texture atlas to enable plant and crop geometry and directional side textures. The close-up renderer uses model-defined planes, biome tint, and saved growth stages. Supporting soil stays visible through cutout pixels. This covers modded plants using these block models. Custom code-rendered models can still use a representative texture.

### Optional live map layers

With MCM8 0.3.15 or newer, set the desired keys in `config/mcm8-web.properties` and restart the server. All three default to false. A shared map exposes the enabled layers to its viewers. In either 2D or Angled view, open **Layers** and select the overlays. Choices persist in that browser. Zoom in if the visible region is too large. History excludes these live layers.

| Setting | What viewers can see |
| --- | --- |
| `map.layers.claims=true` | Claimed chunks in the selected dimension. FTB Chunks teams need public claim visibility. Open Parties and Claims adds claims for explicitly shared owners. Dashed boundaries mark chunks configured for force-loading. |
| `map.layers.mobs=true` | Visible, loaded mobs, including modded mobs. The atlas supplies supported head icons or static Xaero resource-pack sprites. Other types have a category-colored dot and a close-up label. |
| `map.layers.craft=true` | Create contraptions and Sable sublevels such as Create Aeronautics aircraft. Small craft show their upper block surfaces at their current world position and orientation. Large craft show a marker. |

FTB Chunks, Open Parties and Claims, AeroClaims, Create, and Sable are optional integrations. To share OPAC claims, set `map.layers.opac-public-owners` to a comma-separated list of approved claim-owner UUIDs. Set `map.layers.opac-public-server-claims=true` separately to publish server-owned OPAC claims. Both are empty or off by default. When publicly visible claims overlap, the map shows OPAC's claim. With both Claims and Moving structures selected, active AeroClaims craft owned by the configured UUIDs show a claim label. The map only labels loaded craft. These settings expose claim locations to anyone with access to the map. The map greys out unavailable layers. Each layer tile covers 256 × 256 blocks. Requests read existing claims, loaded entities, and loaded craft plots. They do not force-load chunks. Custom entity renderers, animated machine parts and detailed model silhouettes are outside the atlas format.

### Close-up block textures

Starting with 0.3.14, live Angled views can draw Minecraft textures on the exposed top, east and south faces. Prepare the atlas on a machine with Python, Pillow and a Minecraft 1.21.1 client installation. Run this from the MCM8 source checkout:

```sh
python -m pip install Pillow
python tools/map_textures.py --output map-textures /path/to/minecraft-1.21.1-client.jar
```

Use `--mods-dir /path/to/instance/mods` to index enabled mod JARs and their declared nested mods, including bundled Aeronautics content. Append resource-pack ZIPs in increasing priority. The final override wins. Rebuild the atlas after updating the pack. Choose sources you are entitled to use on the map. Copy the generated `texture-atlas-<sha256>.png` first, then `texture-index.json`, to the server instance's `config/mcm8-map-textures/` directory. Both files must be readable by Minecraft. Reload the browser after changing packs. The release contains the renderer; game and pack artwork stays in the administrator-provided atlas.

The 0.3.20 atlas builder also indexes standard worn armor sheets and layered item sprites. Supply the mod JARs and resource packs for those items when generating the atlas. A 0.3.20 server reports the material texture paths for each armor slot. The viewer can also resolve conventional equipment on a 0.3.19 server. Custom entity-rendered items, dyes, trims and enchantment effects have limited or missing visuals.

Rebuild the texture index with 0.3.21 or newer to use item model third-person hand rotations, offsets and scale in the viewer. Both hands inherit display settings from the item model and its parents, including mod and resource-pack overrides. Custom code-rendered poses and active-use animations can differ from Minecraft.

The atlas samples pixel art at 16×16 per face. Supported block-state variants choose face artwork and orientation, including horizontal log ends. Biome tint applies to the layers marked for tinting. Animated blocks use a still frame. Partial models can use their own representative texture. Unresolved multipart or custom models keep their existing map rendering. Wide zoom and archive playback use their existing terrain data.

At close zoom, live viewers on 0.3.24 or newer check region timestamps every 2.5 seconds and fetch visible terrain only when needed. Minecraft still supplies saved chunks. By default, MCM8 queues only block placement and break events for earlier saves, deduplicates edits to the same chunk, and allows at most one queued save per second while average tick time is below 40 ms. The normal region IO worker writes the chunk. Other world changes still follow Minecraft's usual save cycle. Set `map.liveSaveEdits=false` to use the normal save cadence for all terrain.

### Landmarks and player labels

World spawn is automatic. A level-2 Minecraft operator can change landmarks with commands. Run `add` and `move` at the intended location. Console automation can use Minecraft's `execute in … positioned … run` prefix.

```text
/mcm8map landmark add workshop base Workshop
/mcm8map landmark describe workshop Main building and storage
/mcm8map landmark rename workshop Community workshop
/mcm8map landmark icon workshop town
/mcm8map landmark move workshop
/mcm8map landmark clear-description workshop
/mcm8map landmark remove workshop
```

Icons and toggleable layers are `base`, `portal`, `town`, and `landmark`, with a separate world spawn layer. Open a pin to copy a link that includes its dimension and coordinates. At low zoom the map hides labels and keeps the icons.

Set `map.players=true` to enable player locations. On 0.3.11 and later, new players appear by default when the server shares positions. Players can use `/mcm8map visibility off` to stay hidden across reconnects and restarts, or `/mcm8map visibility on` to appear again. When upgrading an old world that has saved map preferences, previously saved players who were absent from the old opt-in list stay hidden until they choose to appear. `/mcm8map visibility off` suppresses their position immediately in the HTTP feed, and the browser clears it on its next poll. Disconnecting removes the marker as well. When a visible player changes dimension, Follow switches to their new dimension. If their Minecraft profile supplies a skin, the player-head layer uses the official Minecraft texture host. Players' movement stays out of the archive.

### Terrain history and sharing

Switch to **History** to scrub saved snapshots, play grouped changes at different speeds, or jump to the next event within the current view. Use **Compare snapshots** to highlight differences in either map style. Terrain entries distinguish the initial baseline, newly mapped tiles, and changes to previously mapped tiles. Landmark changes appear in their own list. File timestamps reflect when MCM8 observed the saved terrain. They cannot reliably identify who placed or broke a block.

With the default settings, MCM8 keeps detailed terrain history for the current UTC day and days up to 30 days old. Days 31 through 90 get one end-of-day snapshot each, including days without terrain changes. **Daily snapshots (UTC)** lists those dates for playback and comparison. Each snapshot uses the last recorded tile for each chunk that changed that day and carries forward unchanged terrain. Existing archives are read in place. Data already pruned by an older release cannot be recovered.

| Property | Default | Effect |
| --- | --- | --- |
| `map.history.record` | `true` | Scan saved chunks and record revisions in the background. Turning this off leaves the on-disk archive in place and disables its endpoints. |
| `map.history.access` | `private` | Require the `historian` password for all history endpoints. Use `public` to share history with the map's permitted viewers or `off` to disable archive access while allowing recording. |
| `map.history.retentionDays` | `30` | Keep detailed history through this many days of UTC age. Older terrain rolls up daily through day 90. An existing detailed setting above 90 days still applies. |
| `map.history.maxMiB` | `256` | One cap for compressed terrain revisions, daily indexes, and landmark events. Older history is removed first. Checkpoints needed for listed snapshots stay available. If a complete checkpoint cannot fit, recording pauses until the cap is raised and the server restarts. |
| `map.history.windowSeconds` | `300` | Group terrain revisions in the current view into time windows. |
| `map.history.chunksPerSlice` | `24` | Limit recorder work per background pass, with a pause between passes. |

Set the dedicated server environment variable `MCM8_MAP_HISTORY_PASSWORD` to enable private archive viewing. Without it, private history endpoints return HTTP 404 to every viewer. The viewer's normal map password grants access to the live map only. Review production sharing before switching to `public`.

The private timeline endpoint adds a `daily` array. Each entry includes the UTC date, the end-of-day timestamp in milliseconds to pass to the existing history tile endpoint, and the number of changed chunks in the requested area. Intraday requests in the rolled-up period resolve to the latest available daily checkpoint at or before the requested time. Landmark logs keep their existing detailed retention and are excluded from daily terrain snapshots.

The map stores its cache, landmarks, visibility preferences, and history under `<world>/mcm8-map/`. Include this directory when backing up the world. Daily indexes are verified and published atomically before redundant terrain revisions are deleted. The regenerable live cache is separate from the history storage cap. The recorder sees the most recent saved state at scan time, so edits made and reverted between saves or scans can be absent. Time or space limits can leave gaps. The viewer shows when a period or area has no retained data.

See the [Linux admin panel prompt](admin-panel-prompt.md) for building a separate operations UI around the mod.

MCM8 0.3.23 accepts two exact client-map settings paths for approved packs: `config/ftbchunks-client.snbt` and `diorama/config.json`. The normal consent and local-file conflict rules apply. Include only settings you intend to share. Waypoints and map caches remain local.

### First-install client preferences and visual packs

MCM8 0.3.25 supports `default` entries for `config/iris.properties` and `options.txt`. Iris settings are seeded only when absent on the first sync. The options preset merges only keybinds and resource-pack selections on first sync, leaving unrelated settings intact. Set `enableShaders=false` and leave `shaderPack` empty for a fresh install with shaders off.

Use `asset` entries for ZIP files directly inside `shaderpacks/` or `resourcepacks/`. Supply exact versions, SHA-256 hashes and approved HTTPS downloads. Assets can be used at the player's discretion. Updates preserve existing copies and do not reinstall an asset the player removed. Distribute only files you have permission to share, or link to an approved official source. For Euphoria Patcher, distribute the official base shader and let the patcher build the variants locally.

Use `config` for admin-managed settings like the FTB Chunks or Diorama minimap. Since 0.3.43, a client keeps local map changes while the same server advertises the same managed preset. To update the preset, keep its ID and target and publish the new file and hash. Clients that chose **Trust and install** for that exact endpoint back up the previous file and apply the revised preset automatically. Replacing local edits without trust or taking over an unmanaged minimap file still requires approval.

Existing clients need 0.3.25 before joining via a manifest with the new kinds. The private staging manifest can use these kinds directly. The legacy admin import panel still needs corresponding support.

## JEI bookmarks

Since 0.3.44, MCM8 preserves the selected server name and address across pack restarts and client updates. When an older client left only the address, MCM8 looks it up in the local server list. The address still determines where the client connects.

On a managed join, MCM8 asks JEI for the paths of the saved server and the earlier address-only entry. If they differ, it appends missing pins from the address-only file to the saved profile, keeping the existing order. Before changing anything it saves the original bookmark files under `modreloader/jei-recovery/<pair>/originals-*/` inside the instance. The address-only file stays intact. The `complete` marker prevents removed pins from returning on later joins.

Recovery supports JEI version 2 bookmark files up to 2 MiB. Unsupported formats are skipped. Local bookmarks and backups stay on each player's computer. Leave `config/jei/world/` out of pack manifests.

## Client self-updates

MCM8 0.3.30 and later checks its official GitHub releases after discovering a server pack and before syncing files. Keep MCM8 out of the client manifest. The updater checks the release asset's SHA-256, size, NeoForge mod ID, version and required client dependencies. A server can declare a minimum with a top-level field such as `"minimumMcm8Version": "0.3.30"`. Older clients without the updater cannot interpret that field.

On Prism, **Update and rejoin** replaces the loaded JAR after Minecraft exits. **Later** continues the join when the update is optional, or returns to the previous screen if the server requires it. If GitHub is unavailable, compatible clients continue normally. Auto-updates require a separate opt-in for that pack endpoint. Revoke it with `/modreloader updates manual`.

On other launchers, reopen the instance after the update to reconnect. The loaded filename is preserved. If the game fails to launch, close Minecraft and replace the MCM8 file in `mods/` with the matching `modreloader/self-update/update-*/previous.jar`. The job's `update.log` is in the same directory.

## Operator restart

On dedicated servers, level-four operators and the console can run `/restart`. The server broadcasts a 60-second countdown and a warning at ten seconds. Use `/restart cancel` before the countdown ends. When it expires, MCM8 creates a request file at the absolute path configured in `MCM8_RESTART_REQUEST`. The supervisor consumes the file, stops the server gracefully and starts it again. A missing supervisor leaves the game running. The normal stop command still stops the server.

For a Linux server already managed by `mcm8-live.service`, copy [the drop-in](systemd/mcm8-restart.conf) to `/etc/systemd/system/mcm8-live.service.d/mcm8-restart.conf` and copy [the path unit](systemd/mcm8-restart.path) and [the service unit](systemd/mcm8-restart.service) into `/etc/systemd/system/`. On other hosts, replace the game service name in both the drop-in location and the fixed restart service command. Keep those unit files owned by root. Run `systemctl daemon-reload` and `systemctl enable --now mcm8-restart.path`, then restart the game service during the planned update to load the environment setting. The game user only needs write access to its runtime directory. Players reconnect normally when the server is ready.
