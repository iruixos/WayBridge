# WayBridge 1.1.1

![WayBridge 1.1.1 Release](https://raw.githubusercontent.com/iruixos/WayBridge/c31fcf9d9b3d18f0f0fcd85f7b583424f8eeca90/assets/releases/waybridge-1.1.1.png)

For Minecraft Java Edition 26.4.1 on Paper 26.4.1 with Java 25. Tested on build 88 beta. Players can join with a vanilla client.

## Safer arrivals in tight spaces

- A one-block-wide hallway can now work as a destination. WayBridge looks for a solid, dry floor with two clear blocks above it and checks all eight neighbours for hazards, including lava, fire and exposed drops.
- You need room to take two steps away from the landing. The path can turn or change height by one block at a time. Sealed pockets, diagonal gaps and dead ends with only one step of space fail this check.
- If no suitable 1×1 spot exists in range, WayBridge falls back to the nearest qualifying 2×2 platform.
- WayBridge rechecks the landing during the teleport. If the exit closes or the floor gives way, the trip stops and you can try again immediately.

## Updating from 1.1.0

Stop Paper and back up the worlds and `plugins/WayBridge/`. Replace the old WayBridge JAR with `waybridge-1.1.1.jar` and restart. Keep your signs, database and settings. The search radii and configuration keys are unchanged.
