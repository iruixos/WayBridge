package com.iruixos.waybridge;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicesManager;

/** Bind the optional service through its own class loader. Never ship a copy of its API. */
final class SuperintendentTravel {
  private static final String SERVICE = "com.iruixos.superintendent.api.SuperintendentService";
  private final Class<?> type;
  private final Method acquire;

  static SuperintendentTravel bind(Plugin provider) throws ReflectiveOperationException {
    return new SuperintendentTravel(
        Class.forName(SERVICE, false, provider.getClass().getClassLoader()));
  }

  SuperintendentTravel(Class<?> type) throws NoSuchMethodException {
    this.type = type;
    this.acquire = type.getMethod("tryAcquireTravelPreparation");
  }

  @FunctionalInterface
  interface Preparation {
    CompletableFuture<Void> start() throws SQLException;
  }

  void prepare(ServicesManager services, Preparation preparation)
      throws SQLException, ReflectiveOperationException {
    // A provider may unregister while the plugin remains enabled. Never cache the service.
    Object service = services.load(type);
    if (service == null) return;
    Object decision = acquire.invoke(service);
    if (!(decision instanceof Optional<?> result)
        || !(result.orElse(null) instanceof AutoCloseable permit)) return;
    try {
      preparation.start().whenComplete((ignored, error) -> release(permit));
    } catch (SQLException | RuntimeException | LinkageError failure) {
      release(permit);
      throw failure;
    }
  }

  private static void release(AutoCloseable permit) {
    try {
      permit.close();
    } catch (Exception | LinkageError ex) {
      // The service contract specifies a non-throwing, thread-safe close.
      java.util.logging.Logger.getLogger("WayBridge")
          .warning("Unable to release travel permit: " + ex);
    }
  }
}
