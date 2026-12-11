# Local drone POV preview

An experimental, opt-in NeoForge 21.1.265 client companion for Minecraft 1.21.1. Install the preview JAR in the renderer instance and launch it. Join the world, run `/dronepreview on`, center the Goofy Sux browser map within 64 horizontal blocks of the player, then select **Drone View (local)**. Run `/dronepreview off` to stop. Disconnecting also turns it off.

The preview page opens on the same PC at loopback port 18963. It draws the world from a separate camera to a 640 × 360 target, requests at most eight captures per second, and sends JPEG frames only on demand. Audio, chat, menus, and desktop windows are outside the capture. No frame is stored on disk. Keep the renderer local.

The account must have a running client connected to the world. A dedicated renderer PC could run your main account when you are away. Disconnect it before using that account on another Minecraft client. This prototype supports a single viewpoint and does not load remote chunks. Iris shaders, other rendering mods and performance in the full production pack still need testing.

Build with Java 21 from the repository root using `gradlew -p experiments/drone-pov build`. The preview is distributed separately from MCM8 and the server pack.
