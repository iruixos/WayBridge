package com.iruixos.waybridge;

import com.iruixos.superintendent.api.SuperintendentService;
import org.bukkit.plugin.ServicesManager;
import java.util.concurrent.CompletableFuture;
import java.sql.SQLException;

/** Loaded only when the optional plugin is enabled. No travel callback runs on completion. */
final class SuperintendentTravel {
  private SuperintendentTravel() {}

  @FunctionalInterface
  interface Preparation {
    CompletableFuture<Void> start() throws SQLException;
  }

  static void prepare(ServicesManager services, Preparation preparation) throws SQLException {
    SuperintendentService service = services.load(SuperintendentService.class);
    if (service == null) return;
    var permit = service.tryAcquireTravelPreparation().orElse(null);
    if (permit == null) return;
    try {
      preparation.start().whenComplete((ignored, error) -> permit.close());
    } catch (SQLException | RuntimeException | LinkageError failure) {
      permit.close();
      throw failure;
    }
  }
}
