package com.iruixos.waybridge;

import java.util.List;
import java.util.function.Predicate;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockSupport;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.HangingSign;
import org.bukkit.block.data.type.Sign;
import org.bukkit.block.data.type.WallHangingSign;
import org.bukkit.block.data.type.WallSign;

/** Physical attachments shared by creation, protection, physics and migration. */
final class SignSupports {
  private static final List<BlockFace> EAST_WEST = List.of(BlockFace.EAST, BlockFace.WEST);
  private static final List<BlockFace> NORTH_SOUTH = List.of(BlockFace.NORTH, BlockFace.SOUTH);
  private static final List<BlockFace> ADJACENT =
      List.of(
          BlockFace.UP,
          BlockFace.DOWN,
          BlockFace.NORTH,
          BlockFace.SOUTH,
          BlockFace.EAST,
          BlockFace.WEST);
  private final Store store;

  SignSupports(Store store) {
    this.store = store;
  }

  static boolean loaded(Block block) {
    return block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4);
  }

  private static BlockFace supportFace(BlockData data) {
    return switch (data) {
      case WallSign wall -> wall.getFacing().getOppositeFace();
      case HangingSign hanging -> BlockFace.UP;
      case Sign standing -> BlockFace.DOWN;
      default -> null;
    };
  }

  private static List<BlockFace> sides(WallHangingSign hanging) {
    return hanging.getFacing().getModX() == 0 ? EAST_WEST : NORTH_SOUTH;
  }

  private static boolean supportsHangingSign(
      WallHangingSign hanging, BlockFace toward, Block support) {
    var data = support.getBlockData();
    if (data instanceof WallHangingSign next) {
      return sides(next).equals(sides(hanging));
    }
    return data.isFaceSturdy(toward.getOppositeFace(), BlockSupport.FULL);
  }

  static boolean attachedTo(Block sign, Block support) {
    BlockFace toward = sign.getFace(support);
    if (toward == null) return false;
    var data = sign.getBlockData();
    if (data instanceof WallHangingSign hanging) {
      return sides(hanging).contains(toward)
          && loaded(support)
          && supportsHangingSign(hanging, toward, support);
    }
    return toward == supportFace(data);
  }

  record Attachment(Block block, String hazard) {}

  /** Never approve a second unsafe attachment just because the first is solid. */
  static Attachment inspect(Block sign) {
    var data = sign.getBlockData();
    Block primary = null;
    if (data instanceof WallHangingSign hanging) {
      for (var face : sides(hanging)) {
        Block support = sign.getRelative(face);
        if (!loaded(support)) return new Attachment(support, "an unavailable support");
        if (!supportsHangingSign(hanging, face, support)) continue;
        String hazard = unsafe(support.getType());
        if (hazard != null) return new Attachment(support, hazard);
        if (primary == null || support.getType().hasGravity()) primary = support;
      }
    } else {
      var face = supportFace(data);
      if (face != null) primary = sign.getRelative(face);
    }
    if (primary != null && !loaded(primary))
      return new Attachment(primary, "an unavailable support");
    if (primary == null || primary.getType().isAir())
      return new Attachment(null, "a missing support");
    return new Attachment(primary, unsafe(primary.getType()));
  }

  // Registration protects more than the sign's own coordinate. Check the same
  // supports a subsequent break would protect, including both sides of a wall hanger.
  static boolean mayClaim(Block sign, Predicate<Block> allowed) {
    var data = sign.getBlockData();
    if (data instanceof WallHangingSign hanging) {
      boolean found = false;
      for (BlockFace side : sides(hanging)) {
        Block support = sign.getRelative(side);
        if (!loaded(support)) return false;
        if (!supportsHangingSign(hanging, side, support)) continue;
        if (!mayClaimSupport(support, allowed)) return false;
        found = true;
      }
      return found;
    }
    BlockFace face = supportFace(data);
    return face != null && mayClaimSupport(sign.getRelative(face), allowed);
  }

  private static boolean mayClaimSupport(Block support, Predicate<Block> allowed) {
    if (!loaded(support) || !allowed.test(support)) return false;
    if (!(support.getBlockData() instanceof Bed bed)) return true;
    Block other = support.getRelative(
        bed.getPart() == Bed.Part.FOOT ? bed.getFacing() : bed.getFacing().getOppositeFace());
    return loaded(other)
        && other.getBlockData() instanceof Bed otherBed
        && otherBed.getPart() != bed.getPart()
        && otherBed.getFacing() == bed.getFacing()
        && other.getType() == support.getType()
        && allowed.test(other)
        && allowed.test(support.getRelative(BlockFace.DOWN))
        && allowed.test(other.getRelative(BlockFace.DOWN));
  }

  private static String unsafe(Material material) {
    return switch (material) {
      case TNT -> "TNT";
      case STRAW_BED -> "straw beds";
      default -> null;
    };
  }

  // Break the sign first so its normal ownership and deregistration checks can run.
  boolean protectedSupport(Block support) {
    if (!store.maySupportSign(
        support.getWorld().getUID(), support.getX(), support.getY(), support.getZ())) return false;
    if (!loaded(support) || directlySupportsRegisteredSign(support)) return true;
    if (support.getBlockData() instanceof Bed bed) return otherHalfSupportsSign(support, bed);
    Block above = support.getRelative(BlockFace.UP);
    return above.getBlockData() instanceof Bed bed
        && (directlySupportsRegisteredSign(above) || otherHalfSupportsSign(above, bed));
  }

  private boolean directlySupportsRegisteredSign(Block support) {
    for (BlockFace face : ADJACENT) {
      if (store.cachedAt(
              support.getWorld().getUID(),
              support.getX() + face.getModX(),
              support.getY() + face.getModY(),
              support.getZ() + face.getModZ())
          == null) continue;
      Block neighbor = support.getRelative(face);
      if (!loaded(neighbor) || attachedTo(neighbor, support)) return true;
    }
    return false;
  }

  private boolean otherHalfSupportsSign(Block half, Bed bed) {
    BlockFace towardOther =
        bed.getPart() == Bed.Part.FOOT ? bed.getFacing() : bed.getFacing().getOppositeFace();
    Block other = half.getRelative(towardOther);
    if (!loaded(other)) return directlySupportsRegisteredSign(other);
    // Removing either half or its floor can pop the whole bed. Ignore unrelated adjacent beds.
    return other.getBlockData() instanceof Bed otherBed
        && otherBed.getPart() != bed.getPart()
        && otherBed.getFacing() == bed.getFacing()
        && other.getType() == half.getType()
        && directlySupportsRegisteredSign(other);
  }
}
