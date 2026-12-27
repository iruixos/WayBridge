package com.iruixos.waybridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static com.iruixos.waybridge.MigrationRecovery.Action.*;

public final class MigrationRecoveryTest {
  @Rule public final TemporaryFolder temp=new TemporaryFolder();

  @Test public void privateTargetRemainsPrivateAtEveryDurableBoundary() throws Exception {
    Path journal=temp.newFolder("journal").toPath();
    var folder=temp.newFolder("db");
    var e=new Store.Entry("TARGET","Moon Lake",UUID.randomUUID(),UUID.randomUUID(),12,64,-18,null);
    List<String> original=java.util.Collections.nCopies(8,"{\"text\":\"before\"}");
    List<String> converted=java.util.Collections.nCopies(8,"{\"text\":\"after\"}");
    var member=new MigrationJournal.Member(e,UUID.randomUUID().toString(),UUID.randomUUID().toString(),true,
        "minecraft:oak_sign[rotation=0,waterlogged=false]",original,converted);
    MigrationJournal.save(journal,List.of(member));
    assertEquals(List.of(member),MigrationJournal.read(journal));
    assertEquals(INSTALL,MigrationRecovery.decide(false,false,true,false,false,false,false,false));
    MigrationJournal.mark(journal,member.id()+MigrationJournal.APPLYING);
    assertEquals(INSTALL,MigrationRecovery.decide(false,false,true,false,true,false,false,false));
    try(var db=new Store(folder)){
      db.addImported(e,true,member.id(),member.targetId());
      assertEquals(member.id(),db.registrationId(e));
    }
    try(var db=new Store(folder)){
      assertTrue(db.isPrivate(e));
      assertFalse(db.allowed(e,UUID.randomUUID()));
      assertEquals(member.targetId(),db.targetId(e));
      assertEquals(FINISH_INSTALL,MigrationRecovery.decide(false,true,true,false,true,false,false,false));
      assertEquals(FINISH_INSTALL,MigrationRecovery.decide(false,true,false,true,true,false,false,false));
    }
    MigrationJournal.mark(journal,member.id()+MigrationJournal.ADDED);
    assertTrue(MigrationJournal.marked(journal,member.id()+MigrationJournal.ADDED));
    assertEquals(NO_CHANGE,MigrationRecovery.decide(false,true,false,true,true,true,false,false));
  }

  @Test public void partialRollbackResumesOnlyExpectedRowsAndBlocks() throws Exception {
    assertEquals(REMOVE,MigrationRecovery.decide(true,true,false,true,true,true,false,false));
    assertEquals(REMOVE,MigrationRecovery.decide(true,true,false,true,true,true,true,false));
    assertEquals(FINISH_REMOVAL,MigrationRecovery.decide(true,false,false,true,true,true,true,false));
    assertEquals(FINISH_REMOVAL,MigrationRecovery.decide(true,false,true,false,true,true,true,false));
    assertEquals(NO_CHANGE,MigrationRecovery.decide(true,false,true,false,true,true,true,true));
    assertThrows(IOException.class,()->MigrationRecovery.decide(true,false,false,false,true,true,true,false));
    assertThrows(IOException.class,()->MigrationRecovery.decide(true,false,false,true,true,true,false,false));
    assertThrows(IOException.class,()->MigrationRecovery.decide(true,true,false,true,true,true,true,true));
    assertEquals(NO_CHANGE,MigrationRecovery.decide(true,false,true,false,false,false,false,false));
  }

  @Test public void corruptPlanDoesNotAuthorizeRecovery() throws Exception {
    Path dir=temp.newFolder("partial").toPath();
    Files.writeString(dir.resolve(MigrationJournal.PLAN),"# WayBridge migration plan v2\n");
    assertThrows(IOException.class,()->MigrationJournal.read(dir));
  }
}
