package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.nio.file.Files;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class WayBridgeConfigTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private YamlConfiguration load(String text) throws Exception {
    var file = temp.newFile();
    Files.writeString(file.toPath(), text);
    try (var defaults =
        new java.io.InputStreamReader(getClass().getResourceAsStream("/config.yml"))) {
      return WayBridgeConfig.load(file, defaults);
    } finally {
      assertEquals(text, Files.readString(file.toPath()));
    }
  }

  @Test
  public void oldFilesKeepTheirSettingsAndInheritNewDefaults() throws Exception {
    var config = load("respect-worldguard: false\nteleport:\n  countdown:\n    seconds: 0\n");
    assertFalse(config.getBoolean("respect-worldguard"));
    assertEquals(0, config.getInt("teleport.countdown.seconds"));
    assertEquals(5, config.getInt("teleport.safe-arrival.horizontal-radius"));
    assertEquals(4096, config.getInt("performance.max-pending-signs"));
  }

  @Test
  public void rejectsSyntaxErrorsWrongSectionsAndInvalidNumbers() {
    for (var text :
        new String[] {
          "teleport: [\n",
          "teleport: disabled",
          "respect-worldguard: 'false'",
          "effects:\n  failure:\n    volume: .NaN",
          "teleport-cooldown-seconds: 0.5"
        }) {
      assertThrows(text, InvalidConfigurationException.class, () -> load(text));
    }
  }
}
