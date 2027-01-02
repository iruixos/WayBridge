package com.iruixos.waybridge;

import java.lang.reflect.Method;
import java.util.function.Predicate;
import org.bukkit.block.Block;
import org.bukkit.plugin.Plugin;

/** A virtual Nexora opening can look like ordinary air to Paper. */
final class NexoraGates implements Predicate<Block> {
  static final Predicate<Block> NONE = block -> false;
  private final Plugin plugin;
  private final Plugin provider;
  private final Method interior;
  private boolean warned;

  static boolean frameReserved(Plugin plugin, Block block) {
    Plugin provider = plugin.getServer().getPluginManager().getPlugin("Nexora");
    if (provider == null) return false;
    if (!provider.isEnabled()) return true;
    try {
      var frame = provider.getClass().getMethod("isGateFrame", Block.class);
      return !Boolean.FALSE.equals(frame.invoke(provider, block));
    } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
      return true;
    }
  }

  static Predicate<Block> bind(Plugin plugin) {
    Plugin provider = plugin.getServer().getPluginManager().getPlugin("Nexora");
    if (provider == null || !provider.isEnabled()) return NONE;
    try {
      return new NexoraGates(
          plugin, provider, provider.getClass().getMethod("isGateInterior", Block.class));
    } catch (NoSuchMethodException | LinkageError | SecurityException ex) {
      plugin.getLogger().warning("Nexora gate checks are unavailable for this version. " + ex);
      return NONE;
    }
  }

  private NexoraGates(Plugin plugin, Plugin provider, Method interior) {
    this.plugin = plugin;
    this.provider = provider;
    this.interior = interior;
  }

  @Override
  public boolean test(Block block) {
    if (!provider.isEnabled()) return false;
    try {
      return !Boolean.FALSE.equals(interior.invoke(provider, block));
    } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
      if (!warned) {
        warned = true;
        plugin
            .getLogger()
            .warning("Cannot verify Nexora gate interiors. Skipping unsafe arrivals. " + ex);
      }
    }
    return true;
  }
}
