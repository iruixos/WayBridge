package com.iruixos.waybridge;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** Validate a separate configuration before replacing any live travel or protection settings. */
final class WayBridgeConfig {
  private WayBridgeConfig() {}

  static YamlConfiguration load(File file, Reader resource)
      throws IOException, InvalidConfigurationException {
    var defaults = new YamlConfiguration();
    defaults.load(resource);
    var candidate = new YamlConfiguration();
    candidate.load(file);
    for (var key : defaults.getKeys(true)) {
      Object value = candidate.get(key);
      if (value == null) continue; // Older configuration files may omit new keys.
      boolean valid =
          switch (defaults.get(key)) {
            case ConfigurationSection section -> value instanceof ConfigurationSection;
            case Integer i ->
                value instanceof Integer
                    || (key.equals("teleport-cooldown-seconds") && value instanceof Long);
            case Number n ->
                value instanceof Number actual && Double.isFinite(actual.doubleValue());
            case Boolean flag -> value instanceof Boolean;
            case String text -> value instanceof String;
            default -> true;
          };
      if (!valid)
        throw new InvalidConfigurationException(
            "Unexpected value type or non-finite number at " + key);
    }
    candidate.setDefaults(defaults);
    return candidate;
  }
}
