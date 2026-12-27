package com.iruixos.waybridge;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;

/** Non-generating bounded chunk acquisition. Holds only this job's current ticket. */
final class MigrationChunks {
  record Key(UUID world,int x,int z){}
  interface Step<T>{void accept(T item) throws Exception;}
  private final WayBridge plugin;
  private long generation;
  private Chunk ticket;
  MigrationChunks(WayBridge plugin){this.plugin=plugin;}
  void stop(){generation++;release();}
  private void release(){if(ticket!=null){ticket.removePluginChunkTicket(plugin);ticket=null;}}
  <T> void run(List<T> items, Function<T,Key> key,Step<T> step,Runnable done, Consumer<Exception> failed) {
    final long token=++generation;
    class Batch implements Runnable {
      int index;
      @Override public void run() {
        if(!plugin.isEnabled()||token!=generation)return;
        try {
          if(index==items.size()){done.run();return;}
          Key current=key.apply(items.get(index));
          World world=Bukkit.getWorld(current.world());
          if(world==null)throw new IOException("World unavailable for candidate chunk "+current);
          world.getChunkAtAsync(current.x(),current.z(),false).whenComplete((chunk,error)->{
            if(!plugin.isEnabled()||token!=generation)return;
            Runnable process=()->{
              if(!plugin.isEnabled()||token!=generation)return;
              try {
                if(error!=null||chunk==null||!chunk.isLoaded())throw new IOException("Existing candidate chunk unavailable: "+current,error);
                if(chunk.addPluginChunkTicket(plugin))ticket=chunk;
                int count=0;
                while(index<items.size()&&count++<8&&key.apply(items.get(index)).equals(current))step.accept(items.get(index++));
                Bukkit.getScheduler().runTask(plugin,this);
              }catch(Exception ex){failed.accept(ex);}finally{release();}
            };
            if(Bukkit.isPrimaryThread())process.run();else Bukkit.getScheduler().runTask(plugin,process);
          });
        }catch(Exception ex){release();failed.accept(ex);}
      }
    }
    Bukkit.getScheduler().runTask(plugin,new Batch());
  }
}
