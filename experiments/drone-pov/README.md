# Local drone POV preview

The Minecraft 1.21.1 / NeoForge 21.1.265 client companion adds a local camera to the Goofy Sux web map. Install the companion in the Prism instance used to play, relaunch it, join the world, and run `/dronepreview on`. Open **Drone View (local)** on the map. The panel follows the current map center and angle. Use its close button to return to the full map. If asked, allow the trusted map to connect to the local companion.

Use `/dronepreview locate` for the lens coordinates and whether the server model reached the client. The drone hovers above the terrain near the map center. Nearby players can see it in a loaded chunk while the server receives camera updates. When returning to Minecraft, the companion can keep the last Goofy Sux camera alive for up to one minute. Run `/dronepreview off` to stop the companion immediately. The map itself still signals its own camera while visible.

Without an active shader pack, the panel shows a 640 × 360 Minecraft camera at up to eight frames per second. With Iris shaders enabled, it shows an independent 320 × 180 textured terrain view at up to two frames per second. That view approximates block geometry and omits entities and shader effects. Both modes require a connected client within 64 horizontal blocks, in the same dimension with the target terrain loaded. The server shows the drone to players within 64 blocks of the model in three dimensions.

Frames stay on the renderer PC at loopback port 18963. Only the Goofy Sux public and admin map origins can embed the local page. The Goofy Sux heartbeat carries the camera coordinates and session ID. It contains no images. Closing Minecraft stops the local renderer.

Build with Java 21 from the repository root using `gradlew -p experiments/drone-pov build`. This experimental companion is distributed separately from MCM8.

Version 0.1.2 adds an optional **Minecraft client** source inside Drone View. Run `/dronepreview pilot` on the renderer instance to let the panel use its actual gameplay camera, including active shader and entity renderers. The pilot view captures world frames before the HUD. Use `/dronepreview on` to restore the independent preview, or `/dronepreview off` to disable capture. Browser and client must run on the same machine for this loopback mode. A public remote footage relay is not part of this release.

The default **Server scene** uses the hosted map’s terrain and permitted live overlays. It works with the renderer offline. The browser supplies its lens to MCM8 0.3.33, and the server model expires 90 seconds after its last heartbeat.
