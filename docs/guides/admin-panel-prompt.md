# Prompt for the Linux server agent

```text
Set up an admin panel for my existing dedicated Minecraft 1.21.1 NeoForge server running MCM8. Start by inspecting how the Minecraft service, backups, and HTTPS reverse proxy are already deployed. Read the MCM8 dedicated server guide in the existing repository at https://github.com/KoltonGalie/MCM8/blob/main/docs/guides/dedicated-server.md. Back up the current instance and configuration before changes. Keep online-mode enabled.

Build an authenticated admin UI with three tabs.

1. Mods. Show the live server modlist, the active client pack manifest, and pending changes. Let me search Modrinth or CurseForge, resolve dependencies, pin versions and SHA-256 hashes, and assign each entry as server-only, required on clients, recommended, or managed client-only. Use a review screen and a draft manifest before activation. Activate changes using a validated atomic update to config/mcm8-pack.json. If someone adds a server mod that requires a restart, show that requirement, schedule it with my approval, and publish its client requirement only after the target server version is active. Preserve pack history and give me a rollback action.

2. Client configs. Let me review and version explicit files and assets, starting with Discord Rich Presence and FancyMenu. Show which paths players will receive. Reject credentials and files outside the agreed sync paths. Keep private API keys in the service environment. Use the same draft and activation flow for mod and config changes.

3. World map. Link to or proxy MCM8's /map/ browser viewer. Give me a share URL and controls for access and player position visibility. Keep public map sharing separate from authenticated administration. Leave the private admin interface and Minecraft control APIs inaccessible to unauthenticated users.

Run the panel with a dedicated service identity and least privilege. Reuse my existing HTTPS proxy. Keep MCM8's own HTTP listener on loopback, and expose only the reviewed pack discovery route, approved download files, and the map routes I choose to share. Store session secrets outside Git, require CSRF protection for changes, and record an administrative audit log. Use a restricted service controller or localhost-only RCON for the few necessary Minecraft actions. Never expose RCON publicly.

Verify the UI against a staging copy first. Test login, a small reversible manifest change, rollback, backup recovery, and viewing the map as an unauthenticated user with sharing disabled and enabled. Give me the administration and map URLs and document the service, proxy, and rollback commands. Ask before enabling public map sharing or restarting my live server.
```
