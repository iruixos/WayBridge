package com.iruixos.waybridge;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

/** Resolve registry keys once per successful reload, never once per sign or player. */
final class TravelEffects {
  private static final List<String> EVENTS =
      List.of(
          "failure",
          "target-created",
          "link-created",
          "linked-target",
          "unlinked",
          "teleport-departure",
          "teleport-arrival");

  private record Effect(Sound sound, float volume, float pitch, Particle particle, int count) {}

  private final Map<String, Effect> effects = new HashMap<>();
  private final String click;
  private final float volume, pitch;

  TravelEffects(ConfigurationSection config, Consumer<String> warn) {
    String key = "teleport.countdown.click-sound.";
    String id = config.getString(key + "sound", "minecraft:block.stone_button.click_on").trim();
    if (!config.getBoolean(key + "enabled", true) || disabled(id)) click = null;
    else if (NamespacedKey.fromString(id) != null) click = id;
    else {
      click = null;
      warn.accept("Invalid countdown sound key " + id);
    }
    volume = (float) Math.clamp(config.getDouble(key + "volume", .7), 0, 10);
    pitch = (float) Math.clamp(config.getDouble(key + "pitch", 1.2), .5, 2);
    if (!config.getBoolean("effects.enabled", true)) return;

    Map<String, Sound> sounds = new HashMap<>();
    for (Sound sound : Registry.SOUNDS) {
      NamespacedKey name = Registry.SOUNDS.getKey(sound);
      if (name == null) continue;
      sounds.put(name.toString(), sound);
      if (name.getNamespace().equals(NamespacedKey.MINECRAFT))
        sounds.putIfAbsent(name.getKey().replace('.', '_'), sound);
    }
    for (String event : EVENTS) {
      String prefix = "effects." + event + ".";
      String soundId =
          config
              .getString(prefix + "sound", "BLOCK_NOTE_BLOCK_PLING")
              .trim()
              .toLowerCase(Locale.ROOT);
      Sound sound = null;
      if (!disabled(soundId)) {
        sound = sounds.get(soundId);
        if (sound == null && !soundId.contains(":")) sound = sounds.get(soundId.replace('.', '_'));
        if (sound == null) warn.accept("Unknown sound at " + prefix + "sound (" + soundId + ")");
      }
      String name = config.getString(prefix + "particle", "HAPPY_VILLAGER").trim();
      Particle particle = null;
      if (!disabled(name)) {
        try {
          particle = Particle.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
          NamespacedKey particleId = NamespacedKey.fromString(name.toLowerCase(Locale.ROOT));
          if (particleId != null) particle = Registry.PARTICLE_TYPE.get(particleId);
        }
        if (particle == null || particle.getDataType() != Void.class) {
          warn.accept(
              "Unknown particle or missing particle data at " + prefix + "particle (" + name + ")");
          particle = null;
        }
      }
      effects.put(
          event,
          new Effect(
              sound,
              (float) Math.clamp(config.getDouble(prefix + "volume", .8), 0, 10),
              (float) Math.clamp(config.getDouble(prefix + "pitch", 1), 0, 2),
              particle,
              Math.clamp(config.getInt(prefix + "count", 12), 0, 1024)));
    }
  }

  private static boolean disabled(String value) {
    return value.isEmpty() || value.equalsIgnoreCase("NONE");
  }

  void click(Player player) {
    if (click != null && volume > 0) player.playSound(player.getLocation(), click, volume, pitch);
  }

  void play(Location location, String event) {
    Effect effect = effects.get(event);
    if (effect == null
        || location == null
        || !location.isWorldLoaded()
        || !location.isChunkLoaded()) return;
    var world = location.getWorld();
    Location center = location.clone().add(.5, .5, .5);
    if (effect.sound() != null && effect.volume() > 0)
      world.playSound(center, effect.sound(), effect.volume(), effect.pitch());
    if (effect.particle() != null && effect.count() > 0)
      world.spawnParticle(effect.particle(), center, effect.count(), .3, .35, .3, .02);
  }
}
