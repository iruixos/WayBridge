package com.iruixos.waybridge;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockSupport;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Sign;
import org.bukkit.block.data.type.WallHangingSign;
import org.bukkit.entity.Player;
import org.junit.Test;

public class SignSecurityTest {
  private final World world = mock(World.class);

  private Block block(BlockData data) {
    var block = mock(Block.class);
    when(block.getWorld()).thenReturn(world);
    when(block.getBlockData()).thenReturn(data);
    return block;
  }

  interface GraveSites extends org.bukkit.plugin.Plugin {
    boolean hasProtectedDeathChests(World world, org.bukkit.util.BoundingBox box);
  }

  @Test
  public void signCannotReserveADeathChestAsItsSupport() {
    var site = mock(GraveSites.class);
    var sign = block(mock(Sign.class));
    var support = block(mock(BlockData.class));
    when(sign.getY()).thenReturn(65);
    when(support.getY()).thenReturn(64);
    when(sign.getRelative(BlockFace.DOWN)).thenReturn(support);
    when(world.isChunkLoaded(0, 0)).thenReturn(true);
    assertFalse(WayBridge.graveReserved(null, support));
    assertTrue(WayBridge.graveReserved(site, support));
    when(site.isEnabled()).thenReturn(true);
    when(site.hasProtectedDeathChests(eq(world), argThat(b -> b.contains(.5, 64.5, .5))))
        .thenReturn(true);
    assertFalse(WayBridge.graveReserved(site, sign));
    assertFalse(SignSupports.mayClaim(sign, b -> !WayBridge.graveReserved(site, b)));
    doThrow(new IllegalStateException()).when(site).hasProtectedDeathChests(any(), any());
    assertTrue(WayBridge.graveReserved(site, sign));
  }

  @Test
  public void operatorDefaultsDoNotOverrideAnExplicitDenial() {
    var plugin = mock(WayBridge.class, CALLS_REAL_METHODS);
    var player = mock(Player.class);
    when(player.isOp()).thenReturn(true);
    assertFalse(plugin.admin(player));
    when(player.hasPermission("waybridge.admin")).thenReturn(true);
    assertTrue(plugin.admin(player));
  }

  @Test
  public void bothSidesOfAHangerNeedPermission() {
    when(world.isChunkLoaded(0, 0)).thenReturn(true);
    var hanging = mock(WallHangingSign.class);
    when(hanging.getFacing()).thenReturn(BlockFace.NORTH);
    var sign = block(hanging);
    var data = mock(BlockData.class);
    when(data.isFaceSturdy(any(BlockFace.class), eq(BlockSupport.FULL))).thenReturn(true);
    var east = block(data);
    var west = block(data);
    when(sign.getRelative(BlockFace.EAST)).thenReturn(east);
    when(sign.getRelative(BlockFace.WEST)).thenReturn(west);
    assertTrue(SignSupports.mayClaim(sign, b -> true));
    assertFalse(SignSupports.mayClaim(sign, b -> b != west));
    assertFalse(SignSupports.mayClaim(sign, b -> b != east));
    when(west.getX()).thenReturn(16);
    assertFalse(SignSupports.mayClaim(sign, b -> true));
  }

  @Test
  public void bedAndBothFloorsArePartOfTheClaim() {
    when(world.isChunkLoaded(0, 0)).thenReturn(true);
    var sign = block(mock(Sign.class));
    var headData = mock(Bed.class);
    var footData = mock(Bed.class);
    when(headData.getPart()).thenReturn(Bed.Part.HEAD);
    when(footData.getPart()).thenReturn(Bed.Part.FOOT);
    when(headData.getFacing()).thenReturn(BlockFace.NORTH);
    when(footData.getFacing()).thenReturn(BlockFace.NORTH);
    var foot = block(footData);
    var head = block(headData);
    var floor1 = block(null);
    var floor2 = block(null);
    when(sign.getRelative(BlockFace.DOWN)).thenReturn(foot);
    when(foot.getRelative(BlockFace.NORTH)).thenReturn(head);
    when(foot.getRelative(BlockFace.DOWN)).thenReturn(floor1);
    when(head.getRelative(BlockFace.DOWN)).thenReturn(floor2);
    assertTrue(SignSupports.mayClaim(sign, b -> true));
    for (Block denied : List.of(foot, head, floor1, floor2)) {
      assertFalse(SignSupports.mayClaim(sign, b -> b != denied));
    }
  }

  @Test
  public void inviteSuggestionsRespectPlayerVisibility() throws Exception {
    var store = mock(Store.class);
    var actor = mock(Player.class);
    var guest = mock(Player.class);
    var owner = UUID.randomUUID();
    var target = new Store.Entry("TARGET", "Market", owner, UUID.randomUUID(), 1, 64, 2, null);
    when(actor.getUniqueId()).thenReturn(owner);
    when(guest.getUniqueId()).thenReturn(UUID.randomUUID());
    when(guest.getName()).thenReturn("Guest");
    when(store.target("Market")).thenReturn(target);
    String[] args = {"invite", "Market", "G"};
    var tabs = new WayBridgeTabCompleter(store);
    try (var bukkit = mockStatic(Bukkit.class)) {
      bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(guest));
      bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("Guest")).thenReturn(guest);
      assertTrue(tabs.onTabComplete(actor, null, "waybridge", args).isEmpty());
      when(actor.canSee(guest)).thenReturn(true);
      assertEquals(List.of("Guest"), tabs.onTabComplete(actor, null, "waybridge", args));
    }
  }
}
