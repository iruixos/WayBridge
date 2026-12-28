package com.iruixos.waybridge;

import static org.junit.Assert.*;

import org.bukkit.util.BoundingBox;
import org.junit.Test;

public final class ArrivalSearchTest {
  @Test
  public void borderAppliesToFullPlayerWidthOnEachAxis() {
    var border = new ArrivalSearch.Border(-1.8, -2.8, 1.8, 2.8);
    assertTrue(border.contains(1, 2));
    assertTrue(border.contains(-2, -3));
    assertFalse(new ArrivalSearch.Border(-1.799, -2.8, 1.8, 2.8).contains(-2, -3));
    assertFalse(new ArrivalSearch.Border(-1.8, -2.8, 1.799, 2.8).contains(1, 2));
    assertFalse(new ArrivalSearch.Border(-1.8, -2.799, 1.8, 2.8).contains(-2, -3));
    assertFalse(new ArrivalSearch.Border(-1.8, -2.8, 1.8, 2.799).contains(1, 2));
  }

  @Test
  public void genericFullSupportRequiresAFullHeightBoxCoveringThePlayer() {
    assertTrue(ArrivalSearch.fullSupport(new BoundingBox(0, 0, 0, 1, 1, 1)));
    assertFalse(ArrivalSearch.fullSupport(new BoundingBox(0, .5, 0, 1, 1, 1)));
    assertFalse(ArrivalSearch.fullSupport(new BoundingBox(0, 0, 0, 1, .5, 1)));
    assertFalse(ArrivalSearch.fullSupport(new BoundingBox(0, 0, 0, 1, 1.5, 1)));
    assertFalse(ArrivalSearch.fullSupport(new BoundingBox(.25, 0, 0, .75, 1, 1)));
  }
}
