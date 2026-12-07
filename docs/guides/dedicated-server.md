# MCM8 for dedicated NeoForge servers

Install the same MCM8 JAR on the Minecraft 1.21.1 NeoForge server and on each player's client. Keep Java 21 on the server. Enable the optional web service by creating `config/mcm8-web.properties` before server startup.

```properties
bind=127.0.0.1
port=8787
map.access=password
map.players=false
```

Use `map.access=off` for pack sync only, `public` to share the map, or `password` to enable the `viewer` account. For password mode, set the server process environment variable `MCM8_MAP_PASSWORD`. Use a long unique password. Player positions are disabled unless explicitly enabled.

## HTTPS routes

Put a reverse proxy with a valid HTTPS certificate in front of the loopback HTTP listener. Keep Minecraft authentication enabled. Do not publish the internal HTTP port. For a Minecraft address of `play.example.net:25565`, proxy `https://play.example.net/.well-known/mcm8/25565.json` to the same path on the internal listener. Proxy `https://play.example.net/map/` and its subpaths to the same paths internally. Preserve the prefix and the Authorization header when using the built-in map password. For administrator-hosted pack files, use a separate read-only route on the same HTTPS origin. Never expose the server's instance or configuration directory as a web root.

Clients can explicitly configure a separate HTTPS endpoint in their local `config/mcm8-pack-endpoints.properties` if the Minecraft host and web host differ. Escape the colon in the key:

```properties
play.example.net\:25565=https://packs.example.net/.well-known/mcm8/25565.json
```

## Publish a pack

Set `config/mcm8-pack.json` on the dedicated server. Update the `revision` whenever the pack changes and publish using an atomic rename. Wait until the corresponding server mods are active before advertising them to clients. Server-only files stay off the manifest. The installed server mods and this reviewed manifest are separate administrator responsibilities.

```json
{
  "schema": 1,
  "revision": "2026-12-07.1",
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

Use `config/discordrpc.json`, `config/discordrpc.toml`, or an allowed asset or config under `config/fancymenu/` for the initial managed paths. Other files can be added by listing their exact paths in each player's existing local `config/mcm8-sync-allowlist.txt`. Provider-specific filenames vary. Review generated configurations and remove secrets before publishing. Configs apply at the next launch. Players must resolve a conflict if a managed file already exists with unrelated contents. Existing unrelated mods and configs are preserved. Use separate launcher instances for separate server-managed packs once a pack owns files in an instance.

## Trust and recovery

**Only sync packs from people you trust. Mods execute Java code with Minecraft's permissions. HTTPS identifies the web origin and SHA-256 verifies the advertised bytes. Neither guarantees the safety of the software.** Review the files and any removals in the first-join prompt. Select a one-time approval or explicitly permit future updates from the same HTTPS endpoint. Use `/modreloader pack revoke` while in game to stop automatic updates. Configs can influence the behavior of the mods that read them.

MCM8 checks the manifest before opening the Minecraft connection so missing registries do not prevent an update offer. After a successful install it makes one reconnect attempt. A failed download or checksum leaves the installed files alone. If relaunch or reconnect is reported as failed, MCM8 restores the previous files and leaves the player in control. It preserves the backups and pending journal under `modreloader/pack/` if a launcher or JVM stops before opening Minecraft. For manual recovery, close Minecraft, read `pending.json`, and review each `changes` entry. Restore `backup-<previous SHA-256>` to the target when a previous digest exists. If there was no previous file, remove only the file whose hash matches the journal's `next` value. Save the journal's `state` as `state.json` and remove the pending journal and resume marker after recovery.

## Terrain map

The canvas uses an angled projection inspired by [Diorama](https://github.com/SunkenInTime/diorama). MCM8 uses its own web renderer and reads world regions already stored on disk. It does not generate chunks for viewers. Terrain appears once Minecraft saves the chunks. The terrain is derived from surface heights and block map colors. The browser exposes all loaded dimensions and user-specified coordinates. Cached tiles live under `modreloader/map-cache/` and are refreshed when their region changes. Leave player locations disabled unless your community wants them shared.

See the [Linux admin panel prompt](admin-panel-prompt.md) for building a separate operations UI around the mod.
