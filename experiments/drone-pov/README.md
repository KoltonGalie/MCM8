# Dedicated drone renderer

Install the companion in the dedicated camera instance. Set MCM8_CAMERA_UUID to that account's UUID in its service environment. When the matching account joins, the renderer accepts requests from the server relay on loopback port 18963. The browser reads the same-origin feed from the map. Ordinary players need only the browser.

Only world frames rendered at the requested camera pose are captured, before the HUD and while no menu is open. A single background worker encodes at JPEG quality 92, up to 1920 pixels wide and four captures per second.

Set the dedicated camera instance's Minecraft FOV to 100 degrees. The hosted viewer uses that vertical capture angle when framing live footage.

After replacing a world, restore the renderer account to Spectator mode and run
`/gamerule spectatorsGenerateChunks false` in the target dimension before testing
the feed. The camera only flies to saved terrain. If the camera account had a
death or other blocking screen open, clear the screen on the dedicated client.
