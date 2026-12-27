package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class ScanQueueTest {
  @Rule public TemporaryFolder root = new TemporaryFolder();

  @Test
  public void lazyCoordinatesHandleNegativeRegionsAndRejectBrokenHeaders() throws Exception {
    var folder = new ScanQueue.Folder(UUID.randomUUID(), root.getRoot().toPath());
    var header = ByteBuffer.allocate(4096);
    header.putInt(0, 2 << 8 | 1).putInt(4, 0).putInt(8, 1 << 8 | 1).putInt(4092, 500 << 8 | 3);
    Files.write(folder.region().resolve("r.-3.1.mca"), header.array());
    Files.writeString(folder.region().resolve("r.1.1.mca"), "interrupted");
    Files.writeString(folder.region().resolve("r.2147483647.0.mca"), "overflow");
    Files.writeString(folder.region().resolve("r.0.0.mca.bak"), "other world");
    var warnings = new ArrayList<String>();
    var queue = ScanQueue.enumerate(List.of(folder), () -> false, warnings::add);
    assertEquals(2, queue.failures());
    assertEquals(2, warnings.size());
    assertEquals(2, queue.total());
    assertEquals(new ScanQueue.Position(folder.world(), -96, 32), queue.remove());
    assertEquals(new ScanQueue.Position(folder.world(), -65, 63), queue.remove());
    assertTrue(queue.isEmpty());
    assertEquals(2, queue.total());
    var cancelled = ScanQueue.enumerate(List.of(folder), () -> true, message -> fail(message));
    assertTrue(cancelled.isEmpty());
  }

  @Test
  public void loadedChunksStayInOrderAndInTheirWorld() {
    var queue = new ScanQueue();
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    queue.addLoaded(first, 0, -1);
    queue.addLoaded(second, 0, -1);
    assertEquals(2, queue.total());
    assertEquals(first, queue.remove().world());
    assertEquals(second, queue.remove().world());
    assertTrue(queue.isEmpty());
  }
}
