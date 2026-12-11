# Dedicated drone renderer

Install the companion in the dedicated camera instance. Set MCM8_CAMERA_UUID to that account's UUID in its service environment. When the matching account joins, the renderer accepts requests from the server relay on loopback port 18963. The browser reads the same-origin feed from the map. Ordinary players need only the browser.

Only world frames rendered at the requested camera pose are captured, before the HUD and while no menu is open. A single background worker encodes at JPEG quality 92, up to 1920 pixels wide and four captures per second.

Set the dedicated camera instance's Minecraft FOV to 100 degrees. The hosted viewer uses that vertical capture angle when framing live footage.

When the camera UUID is configured on the server, MCM8 puts that account in Spectator on login and disables spectator chunk generation at startup. The dedicated client must be in-game without a blocking screen.
