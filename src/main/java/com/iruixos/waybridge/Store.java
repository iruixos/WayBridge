package com.iruixos.waybridge;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class Store implements AutoCloseable {
  record Entry(String kind, String name, UUID owner, UUID world, int x, int y, int z, UUID targetOwner) {
    String position() { return world+":"+x+":"+y+":"+z; }
    Location location() { World w=Bukkit.getWorld(world); return w==null?null:new Location(w,x,y,z); }
  }
  private record Position(UUID world, int x, int y, int z) {}
  private final java.util.Map<Position,Entry> positions = new java.util.HashMap<>();
  private record Section(UUID world,int x,int y,int z) {}
  private final java.util.Map<Section,Integer> supportSections=new java.util.HashMap<>();
  private final SignAreas signAreas = new SignAreas();
  private final Connection db;

  boolean maySupportSign(UUID world,int x,int y,int z){
    return supportSections.containsKey(new Section(world,x>>3,y>>3,z>>3));
  }

  private void index(Entry entry,boolean add){
    signAreas.update(entry, add);
    if(add)positions.put(position(entry),entry);
    else positions.remove(position(entry));
    // A sign, its direct support, a connected bed half or that bed's floor
    // cannot be farther than three blocks from the registration.
    for(int x=(entry.x()-3)>>3;x<=(entry.x()+3)>>3;x++)
      for(int y=(entry.y()-3)>>3;y<=(entry.y()+3)>>3;y++)
        for(int z=(entry.z()-3)>>3;z<=(entry.z()+3)>>3;z++){
          Section section=new Section(entry.world(),x,y,z);
          if(add)supportSections.merge(section,1,Integer::sum);
          else supportSections.computeIfPresent(section,(key,count)->count==1?null:count-1);
        }
  }


  Entry cachedAt(UUID world, int x, int y, int z) {
    return positions.get(new Position(world,x,y,z));
  }
  private Position position(Entry e) { return new Position(e.world(),e.x(),e.y(),e.z()); }

  boolean overlaps(UUID world, org.bukkit.util.BoundingBox box) {
    return signAreas.overlaps(world, box);
  }

  Store(File folder) throws Exception {
    folder.mkdirs();
    db=DriverManager.getConnection("jdbc:sqlite:"+new File(folder,"data.db").getAbsolutePath());
    try(Statement s=db.createStatement()) {
      s.execute("PRAGMA busy_timeout=5000");
      s.execute("PRAGMA journal_mode=WAL");
      s.execute("CREATE TABLE IF NOT EXISTS signs (kind TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, owner TEXT NOT NULL, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, target_owner TEXT, PRIMARY KEY(world,x,y,z))");
      s.execute("CREATE UNIQUE INDEX IF NOT EXISTS unique_targets ON signs(name) WHERE kind='TARGET'");
      s.execute("CREATE INDEX IF NOT EXISTS linked_warps ON signs(name, target_owner)");
      s.execute("CREATE INDEX IF NOT EXISTS signs_by_chunk ON signs(world, x, z)");
      s.execute("CREATE TABLE IF NOT EXISTS target_access (target_id TEXT PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE, owner TEXT NOT NULL, private INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS target_invites (target_id TEXT NOT NULL, player TEXT NOT NULL, PRIMARY KEY(target_id,player))");
      // Add stable identities without destroying existing sign registrations.
      boolean hasId=false;
      try(ResultSet cols=s.executeQuery("PRAGMA table_info(signs)")){while(cols.next())if("target_id".equalsIgnoreCase(cols.getString("name")))hasId=true;}
      if(!hasId)s.execute("ALTER TABLE signs ADD COLUMN target_id TEXT");
      boolean hasRegistrationId=false;
      try(ResultSet cols=s.executeQuery("PRAGMA table_info(signs)")) {
        while(cols.next()) if("registration_id".equalsIgnoreCase(cols.getString("name"))) hasRegistrationId=true;
      }
      if(!hasRegistrationId) s.execute("ALTER TABLE signs ADD COLUMN registration_id TEXT");
      s.execute("UPDATE signs SET registration_id=lower(hex(randomblob(16))) WHERE registration_id IS NULL");
      s.execute("CREATE UNIQUE INDEX IF NOT EXISTS sign_identities ON signs(registration_id)");
      s.execute("CREATE INDEX IF NOT EXISTS warps_by_identity_owner ON signs(target_id,target_owner) WHERE kind='WARP'");
      // Upgrade existing targets first, then associate only currently valid links.
      try(PreparedStatement q=db.prepareStatement("SELECT world,x,y,z,name,owner FROM signs WHERE kind='TARGET' AND target_id IS NULL");ResultSet r=q.executeQuery()){
        while(r.next()){
          String id=UUID.randomUUID().toString();
          try(PreparedStatement u=db.prepareStatement("UPDATE signs SET target_id=? WHERE world=? AND x=? AND y=? AND z=?")){
            u.setString(1,id);u.setString(2,r.getString(1));u.setInt(3,r.getInt(2));u.setInt(4,r.getInt(3));u.setInt(5,r.getInt(4));u.executeUpdate();}
        }
      }
      s.execute("INSERT OR IGNORE INTO target_access(target_id,name,owner,private) SELECT target_id,name,owner,0 FROM signs WHERE kind='TARGET' AND target_id IS NOT NULL");
      s.execute("UPDATE signs SET target_id=(SELECT t.target_id FROM signs t WHERE t.kind='TARGET' AND t.name=signs.name AND t.owner=signs.target_owner) WHERE kind='WARP' AND target_id IS NULL AND EXISTS(SELECT 1 FROM signs t WHERE t.kind='TARGET' AND t.name=signs.name AND t.owner=signs.target_owner)");
      s.execute("CREATE TABLE IF NOT EXISTS claims (name TEXT PRIMARY KEY COLLATE NOCASE, owner TEXT NOT NULL)");
    }
    for(Entry e:all())index(e,true);
  }
  String cleanupIdentity(Entry e) throws SQLException {
    return identityAt(e, "SELECT registration_id || ':' || coalesce(target_id,'') FROM signs WHERE world=? AND x=? AND y=? AND z=?");
  }
  String registrationId(Entry e) throws SQLException {
    return identityAt(e, "SELECT registration_id FROM signs WHERE world=? AND x=? AND y=? AND z=?");
  }
  String targetId(Entry e) throws SQLException {
    return identityAt(e, "SELECT target_id FROM signs WHERE world=? AND x=? AND y=? AND z=?");
  }
  private String identityAt(Entry e,String sql) throws SQLException {
    try(PreparedStatement p=db.prepareStatement(sql)){
      p.setString(1,e.world().toString());p.setInt(2,e.x());p.setInt(3,e.y());p.setInt(4,e.z());
      try(ResultSet r=p.executeQuery()){return r.next()?r.getString(1):null;}
    }
  }
  record Trip(Entry source, Entry target, String sourceId, String targetId) {}
  Trip captureTrip(Entry source,Entry target) throws SQLException {
    String sourceId=registrationId(source), destinationId=targetId(target);
    if(sourceId==null || destinationId==null || !validLink(source,target))return null;
    return new Trip(source,target,sourceId,destinationId);
  }
  boolean matchesTrip(Trip trip) throws SQLException {
    Entry source=trip.source(),target=trip.target();
    return source.equals(cachedAt(source.world(),source.x(),source.y(),source.z()))
        && target.equals(cachedAt(target.world(),target.x(),target.y(),target.z()))
        && trip.sourceId().equals(registrationId(source))
        && trip.targetId().equals(targetId(target)) && trip.targetId().equals(targetId(source));
  }
  int linkedCount(Entry target) throws SQLException {
    String id=targetId(target);
    if(id==null)return 0;
    try(PreparedStatement p=db.prepareStatement("SELECT COUNT(*) FROM signs WHERE kind='WARP' AND target_id=? AND target_owner=?")){
      p.setString(1,id);p.setString(2,target.owner().toString());
      try(ResultSet r=p.executeQuery()){return r.next()?r.getInt(1):0;}
    }
  }
  // A relink is an explicit identity change, never an automatic name match.
  boolean relink(Entry warp, Entry target) throws SQLException {
    if(!"WARP".equals(warp.kind())||!"TARGET".equals(target.kind())
        ||!warp.name().equalsIgnoreCase(target.name())
        ||!target.owner().equals(warp.targetOwner()))return false;
    String id=targetId(target);
    if(id==null)return false;
    try(PreparedStatement p=db.prepareStatement("UPDATE signs SET target_id=? WHERE kind='WARP' AND world=? AND x=? AND y=? AND z=? AND name=? AND target_owner=? AND (target_id IS NULL OR target_id<>?)")){
      p.setString(1,id);p.setString(2,warp.world().toString());p.setInt(3,warp.x());p.setInt(4,warp.y());p.setInt(5,warp.z());p.setString(6,warp.name());p.setString(7,warp.targetOwner().toString());p.setString(8,id);
      return p.executeUpdate()==1;
    }
  }
  boolean validLink(Entry warp, Entry target) throws SQLException {
    String a=targetId(warp), b=targetId(target);
    return a!=null&&a.equals(b)&&warp.targetOwner().equals(target.owner());
  }
  boolean isPrivate(Entry target) throws SQLException {
    String id=targetId(target);if(id==null)return false;
    try(PreparedStatement p=db.prepareStatement("SELECT private FROM target_access WHERE target_id=?")){
      p.setString(1,id);try(ResultSet r=p.executeQuery()){return r.next()&&r.getInt(1)!=0;}}
  }
  void setPrivate(Entry target, boolean value) throws SQLException {
    try(PreparedStatement p=db.prepareStatement("UPDATE target_access SET private=? WHERE target_id=?")){
      p.setInt(1,value?1:0);p.setString(2,targetId(target));if(p.executeUpdate()!=1)throw new SQLException("Target identity missing");}
  }
  boolean allowed(Entry target, UUID player) throws SQLException {
    if(!isPrivate(target)||target.owner().equals(player))return true;
    try(PreparedStatement p=db.prepareStatement("SELECT 1 FROM target_invites WHERE target_id=? AND player=?")){
      p.setString(1,targetId(target));p.setString(2,player.toString());try(ResultSet r=p.executeQuery()){return r.next();}}
  }
  void invite(Entry target, UUID player, boolean add) throws SQLException {
    try(PreparedStatement p=db.prepareStatement(add?"INSERT OR IGNORE INTO target_invites(target_id,player) VALUES(?,?)":"DELETE FROM target_invites WHERE target_id=? AND player=?")){
      p.setString(1,targetId(target));p.setString(2,player.toString());p.executeUpdate();}
  }
  List<UUID> invites(Entry target) throws SQLException {
    List<UUID> result=new ArrayList<>();try(PreparedStatement p=db.prepareStatement("SELECT player FROM target_invites WHERE target_id=?")){
      p.setString(1,targetId(target));try(ResultSet r=p.executeQuery()){while(r.next())result.add(UUID.fromString(r.getString(1)));}}return result;
  }
  private Entry read(ResultSet r) throws SQLException { return new Entry(r.getString("kind"),r.getString("name"),UUID.fromString(r.getString("owner")),UUID.fromString(r.getString("world")),r.getInt("x"),r.getInt("y"),r.getInt("z"),r.getString("target_owner")==null?null:UUID.fromString(r.getString("target_owner"))); }
  private List<Entry> query(String sql, Object... args) throws SQLException {
    try(PreparedStatement p=db.prepareStatement(sql)) {for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);try(ResultSet r=p.executeQuery()){List<Entry> out=new ArrayList<>();while(r.next())out.add(read(r));return out;}}
  }
  record PageRow(long cursor, Entry entry) {}
  List<PageRow> chunkPage(UUID world,int cx,int cz,long cursor,int limit) throws SQLException {
    return page("SELECT rowid,* FROM signs WHERE world=? AND x>=? AND x<? AND z>=? AND z<? AND rowid>? ORDER BY rowid LIMIT ?",
        world.toString(),cx*16,cx*16+16,cz*16,cz*16+16,cursor,limit);
  }
  List<PageRow> linkPage(String name,UUID owner,long cursor,int limit) throws SQLException {
    return page("SELECT rowid,* FROM signs WHERE kind='WARP' AND name=? AND target_owner=? AND rowid>? ORDER BY rowid LIMIT ?",name,owner.toString(),cursor,limit);
  }
  private List<PageRow> page(String sql,Object... args) throws SQLException {
    try(var p=db.prepareStatement(sql)){
      for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);
      List<PageRow> rows=new ArrayList<>();
      try(var result=p.executeQuery()){while(result.next())rows.add(new PageRow(result.getLong(1),read(result)));}
      return rows;
    }
  }
  Entry at(Location l) throws SQLException {return query("SELECT * FROM signs WHERE world=? AND x=? AND y=? AND z=?",l.getWorld().getUID().toString(),l.getBlockX(),l.getBlockY(),l.getBlockZ()).stream().findFirst().orElse(null);}
  Entry target(String name) throws SQLException {return query("SELECT * FROM signs WHERE kind='TARGET' AND name=?",name).stream().findFirst().orElse(null);}
  List<Entry> inChunk(UUID world,int cx,int cz) throws SQLException {return query("SELECT * FROM signs WHERE world=? AND x>=? AND x<? AND z>=? AND z<?",world.toString(),cx*16,cx*16+16,cz*16,cz*16+16);}
  List<Entry> all() throws SQLException {return query("SELECT * FROM signs");}
  List<Entry> links(String name, UUID owner) throws SQLException {return query("SELECT * FROM signs WHERE kind='WARP' AND name=? AND target_owner=?",name,owner.toString());}
  UUID claim(String name) throws SQLException {try(PreparedStatement p=db.prepareStatement("SELECT owner FROM claims WHERE name=?")){p.setString(1,name);try(ResultSet r=p.executeQuery()){return r.next()?UUID.fromString(r.getString(1)):null;}}}
  record Reservation(String name, UUID owner, int linkedSigns) {}
  Reservation reservation(String name) throws SQLException {
    try(PreparedStatement p=db.prepareStatement(
        "SELECT c.name,c.owner,(SELECT COUNT(*) FROM signs s WHERE s.kind='WARP' AND s.name=c.name AND s.target_owner=c.owner) AS links FROM claims c WHERE c.name=?")) {
      p.setString(1,name);
      try(ResultSet r=p.executeQuery()) {
        return r.next()?new Reservation(r.getString("name"),UUID.fromString(r.getString("owner")),r.getInt("links")):null;
      }
    }
  }
  List<String> reservations() throws SQLException {
    List<String> out=new ArrayList<>();
    try(PreparedStatement p=db.prepareStatement("SELECT name FROM claims ORDER BY name COLLATE NOCASE");ResultSet r=p.executeQuery()) {
      while(r.next())out.add(r.getString(1));
    }
    return out;
  }
  /** Atomic, conditional delete: never remove an active target's name or a changed claim. */
  boolean clearReservation(String name,UUID expectedOwner,int expectedLinks) throws SQLException {
    boolean auto=db.getAutoCommit();db.setAutoCommit(false);
    try {
      int changed;
      try(PreparedStatement p=db.prepareStatement(
          "DELETE FROM claims WHERE name=? AND owner=? " +
          "AND NOT EXISTS (SELECT 1 FROM signs WHERE kind='TARGET' AND name=?) " +
          "AND (SELECT COUNT(*) FROM signs WHERE kind='WARP' AND name=? AND target_owner=?)=?")) {
        p.setString(1,name);p.setString(2,expectedOwner.toString());p.setString(3,name);
        p.setString(4,name);p.setString(5,expectedOwner.toString());p.setInt(6,expectedLinks);
        changed=p.executeUpdate();
      }
      db.commit();return changed==1;
    }catch(SQLException ex){db.rollback();throw ex;}finally{db.setAutoCommit(auto);}
  }
  void add(Entry e) throws SQLException { add(e,false); }
  void add(Entry e,boolean privateTarget) throws SQLException {
    insert(e,privateTarget,UUID.randomUUID().toString(),null);
  }
  void addImported(Entry e, boolean privateTarget, String registrationId, String expectedTargetId) throws SQLException {
    if(registrationId == null || expectedTargetId == null) throw new SQLException("Missing migration identity");
    insert(e,privateTarget,registrationId,expectedTargetId);
  }
  private void insert(Entry e, boolean privateTarget, String registrationId, String expectedTargetId) throws SQLException {
    boolean auto=db.getAutoCommit();db.setAutoCommit(false);
    try {
      if(e.kind().equals("TARGET")) {
        try(PreparedStatement p=db.prepareStatement("INSERT OR IGNORE INTO claims(name,owner) VALUES(?,?)")){p.setString(1,e.name());p.setString(2,e.owner().toString());p.executeUpdate();}
      }
      try(PreparedStatement p=db.prepareStatement("INSERT INTO signs(kind,name,owner,world,x,y,z,target_owner) VALUES(?,?,?,?,?,?,?,?)")){
        p.setString(1,e.kind());p.setString(2,e.name());p.setString(3,e.owner().toString());p.setString(4,e.world().toString());p.setInt(5,e.x());p.setInt(6,e.y());p.setInt(7,e.z());p.setString(8,e.targetOwner()==null?null:e.targetOwner().toString());p.executeUpdate();
      }
      String id=expectedTargetId!=null?expectedTargetId:UUID.randomUUID().toString();
      if(e.kind().equals("WARP")) {
        Entry target=target(e.name());
        if(target==null||!target.owner().equals(e.targetOwner()))throw new SQLException("Target is no longer available");
        id=targetId(target);
        if(id==null || (expectedTargetId!=null && !expectedTargetId.equals(id)))throw new SQLException("Target identity changed");
      }
      try(PreparedStatement p=db.prepareStatement("UPDATE signs SET registration_id=?,target_id=? WHERE world=? AND x=? AND y=? AND z=?")){
        p.setString(1,registrationId);p.setString(2,id);p.setString(3,e.world().toString());p.setInt(4,e.x());p.setInt(5,e.y());p.setInt(6,e.z());p.executeUpdate();}
      if(e.kind().equals("TARGET"))try(PreparedStatement p=db.prepareStatement("INSERT INTO target_access(target_id,name,owner,private) VALUES(?,?,?,?)")){
        p.setString(1,id);p.setString(2,e.name());p.setString(3,e.owner().toString());p.setInt(4,privateTarget?1:0);p.executeUpdate();}
      db.commit();
      index(e,true);
    } catch(SQLException ex){db.rollback();throw ex;}finally{db.setAutoCommit(auto);}
  }
  void backup(File destination) throws SQLException {
    try (Statement statement=db.createStatement()) {
      statement.execute("VACUUM INTO '"+destination.getAbsolutePath().replace("'","''")+"'");
    }
  }
  void remove(Entry e) throws SQLException {
    boolean auto=db.getAutoCommit();db.setAutoCommit(false);
    try {
      String removedTargetId=e.kind().equals("TARGET")?targetId(e):null;
      try(PreparedStatement p=db.prepareStatement("DELETE FROM signs WHERE world=? AND x=? AND y=? AND z=? AND kind=?")){
        p.setString(1,e.world().toString());p.setInt(2,e.x());p.setInt(3,e.y());p.setInt(4,e.z());p.setString(5,e.kind());
        if(p.executeUpdate()!=1)throw new SQLException("Sign registration was not found for deletion");
      }
      if(e.kind().equals("TARGET")) {
        String id=removedTargetId;
        if(id!=null){
          try(PreparedStatement p=db.prepareStatement("DELETE FROM target_invites WHERE target_id=?")){p.setString(1,id);p.executeUpdate();}
          try(PreparedStatement p=db.prepareStatement("DELETE FROM target_access WHERE target_id=?")){p.setString(1,id);p.executeUpdate();}
        }
      }
      // Retain ownership reservations while orphaned Warp signs still refer to
      // this owner. Release the name once no target or linked signs remain.
      try(PreparedStatement p=db.prepareStatement("DELETE FROM claims WHERE name=? AND NOT EXISTS (SELECT 1 FROM signs WHERE name=?)")){
        p.setString(1,e.name());p.setString(2,e.name());p.executeUpdate();
      }
      db.commit();
      index(e,false);
    }catch(SQLException ex){db.rollback();throw ex;}finally{db.setAutoCommit(auto);}
  }
  @Override public void close() throws SQLException {db.close();}
}
