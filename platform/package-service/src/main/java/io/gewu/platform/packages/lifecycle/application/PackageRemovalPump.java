package io.gewu.platform.packages.lifecycle.application;

import io.gewu.platform.packages.lifecycle.domain.PackageRemovalStore;
import java.io.IOException;
import java.util.concurrent.*;

/** 持久记录驱动有界扫描。进程停止不取消已接纳责任；错误只影响当前操作，后续扫描继续接续。 */
public final class PackageRemovalPump implements AutoCloseable {
  private final PackageRemovalStore store;private final PackageRemovalCoordinator coordinator;
  private final int batch;private final long delay;
  private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"package-removal");t.setDaemon(true);return t;});
  private volatile String scanStatus="NOT_STARTED";
  public PackageRemovalPump(PackageRemovalStore store,PackageRemovalCoordinator coordinator,int batch,long delay){
    if(batch<1||batch>256||delay<100||delay>60000)throw new IllegalArgumentException("bounded removal scan required");
    this.store=store;this.coordinator=coordinator;this.batch=batch;this.delay=delay;
  }
  public void start(){executor.scheduleWithFixedDelay(this::tick,0,delay,TimeUnit.MILLISECONDS);}
  public void tick(){
    try{for(var row:store.pending(batch)){
      try{coordinator.advance(row.scope(),row.operationId());}catch(IOException|RuntimeException pending){/* 明细在原持久操作；不能写出对象凭据或隐私配置。 */}
    }scanStatus="OBSERVED";}catch(RuntimeException unavailable){scanStatus="CANDIDATE_SCAN_UNAVAILABLE";}
  }
  public String scanStatus(){return scanStatus;}
  public void close() throws IOException {
    executor.shutdown();try{if(!executor.awaitTermination(5,TimeUnit.SECONDS))throw new IOException("REMOVAL_STOP_PENDING");}
    catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("REMOVAL_STOP_INTERRUPTED");}
  }
}
