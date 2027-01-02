package com.iruixos.waybridge;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;
import org.junit.Test;

public class BuildAccessTest {
  @Test public void respectsWorldBorderAndInclusiveSpawnSquareWithAnOperator() {
    var server = mock(Server.class);
    var world = mock(World.class);
    var border = mock(WorldBorder.class);
    var player = mock(Player.class);
    var op = mock(Player.class);
    when(op.isOp()).thenReturn(true);
    when(server.getSpawnRadius()).thenReturn(16);
    when(server.getOperators()).thenReturn(Set.of(op));
    when(server.getRespawnWorld()).thenReturn(world);
    when(world.getSpawnLocation()).thenReturn(new Location(world, 11, 70, -4));
    when(world.getWorldBorder()).thenReturn(border);
    var corner = new Location(world, -5, -30, 12);
    assertFalse(BuildAccess.allowed(server, op, corner));
    when(border.isInside(any())).thenReturn(true);
    assertFalse(BuildAccess.allowed(server, player, corner));
    assertFalse(BuildAccess.allowed(server, null, corner));
    assertTrue(BuildAccess.allowed(server, op, corner));
    assertTrue(BuildAccess.allowed(server, player, new Location(world, -6, 70, 12)));
    when(server.getRespawnWorld()).thenReturn(mock(World.class));
    assertTrue(BuildAccess.allowed(server, player, corner));
    when(server.getRespawnWorld()).thenReturn(world);
    when(server.getOperators()).thenReturn(Set.of());
    assertTrue(BuildAccess.allowed(server, player, corner));
    when(server.getOperators()).thenReturn(Set.of(op));
    when(server.getSpawnRadius()).thenReturn(0);
    assertTrue(BuildAccess.allowed(server, player, new Location(world, 11, 70, -4)));
  }
}
