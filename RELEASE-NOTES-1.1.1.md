# WayBridge 1.1.1

![WayBridge 1.1.1 Release](https://raw.githubusercontent.com/iruixos/WayBridge/c31fcf9d9b3d18f0f0fcd85f7b583424f8eeca90/assets/releases/waybridge-1.1.1.png)

For Minecraft Java Edition 26.4.1 on Paper 26.4.1 with Java 25. Tested on build 88 beta. Players can join with a vanilla client.

## Safer arrivals in tight spaces

- Arrive facing the front of the WarpTarget. Both searches check the view towards the sign, so a floor behind a wall or a gate frame can no longer win just because it’s close.
- A dry trapdoor folded upright directly over the front of the sign can stay there. WayBridge looks for clear floor beyond the cover and leaves the trapdoor in place. Other barriers still block the route.
- Every dry slab material works, including wood, stone brick, deepslate and copper. Bottom, top and double slabs, dirt paths and farmland all use their actual surface height. Waterlogged slabs stay excluded.
- A one-block-wide hallway can now work as a destination. WayBridge looks for a solid, dry floor with two clear blocks above it and checks all eight neighbours for hazards, including lava, fire and exposed drops.
- You need room to take two steps away from the landing. The path can turn or change height by one block at a time. Sealed pockets, diagonal gaps and dead ends with only one step of space fail this check.
- When Nexora provides gate checks, active openings are excluded from landings, sight lines and walking routes.
- If no suitable 1×1 spot exists in range, WayBridge looks for a level 2×2 platform in front of the sign. If the sign turns, the view becomes blocked or the landing becomes unsafe during a teleport, the trip stops and you can try again immediately.
- Look at a sign and run `/waybridge inspect` to preview the landing coordinates and floor material in loaded terrain. This requires travel access.

## Updating

Stop Paper and back up the worlds and `plugins/WayBridge/`. Replace the old WayBridge JAR with `waybridge-1.1.1.jar` and restart. If you tested an earlier 1.1.1 build, replace its JAR even though the filename and version match. Keep your signs, database and settings. The search radii and configuration keys are unchanged.
