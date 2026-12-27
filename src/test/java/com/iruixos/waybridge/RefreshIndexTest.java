package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class RefreshIndexTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();

  @Test
  public void skipEmptyChunksAndOnlyListCommittedTargets() throws Exception {
    var owner = UUID.randomUUID();
    var world = UUID.randomUUID();
    var west = new Store.Entry("TARGET", "West Gate", owner, world, -17, 63, -1, null);
    var east = new Store.Entry("TARGET", "east", owner, world, 1, 63, 10, null);
    var warp = new Store.Entry("WARP", "West Gate", owner, world, -18, 64, -2, owner);
    try (var store = new Store(folder.getRoot())) {
      assertFalse(store.hasSigns(world, -2, -1));
      store.add(west);
      assertTrue(store.hasSigns(world, -2, -1));
      assertFalse(store.hasSigns(world, -1, -1));
      assertFalse(store.hasSigns(UUID.randomUUID(), -2, -1));
      store.add(east);
      store.add(warp);
      assertEquals(List.of(east, west), List.copyOf(store.targets()));
      assertEquals(west, store.cachedTarget("west gate"));
      assertEquals(3, store.signCount());
      store.remove(west);
      assertNull(store.cachedTarget(west.name()));
      assertTrue(store.hasSigns(world, -2, -1));
    }
    try (var store = new Store(folder.getRoot())) {
      assertEquals(List.of(east), List.copyOf(store.targets()));
      assertTrue(store.hasSigns(world, -2, -1));
      store.remove(warp);
      assertFalse(store.hasSigns(world, -2, -1));
      assertEquals(1, store.signCount());
      assertThrows(UnsupportedOperationException.class, () -> store.targets().clear());
    }
  }
}
