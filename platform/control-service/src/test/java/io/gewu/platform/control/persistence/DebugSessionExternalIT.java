package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.DebugRun.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 MySQL 的冻结、命令查重和 FRESH/取消。在第一次应答被丢弃后重建整个本地驱动。 */
class DebugSessionExternalIT {
  @Test @Timeout(90)
  void lostFreshReceiptReopensOriginalScopeAndOtherOwnersCannotCancel() throws Exception {
    var settings = TimeInputExternalIT.configuration(Path.of(System.getProperty("t02.connections")));
    try (var source = ControlPersistence.dataSource(settings);
        var commands = new io.gewu.platform.control.config.DebugCommandDatabase(settings)) {
      TimeInputExternalIT.applyMigration(source,"V035__control_debug_session_binding.sql");
      var actor = TimeInputExternalIT.actor("debug-" + UUID.randomUUID());
      var authority = mock(RunPreparationAuthority.class);
      when(authority.authorize("owner",actor.spaceId())).thenReturn(actor);
      when(authority.authorize("other",actor.spaceId())).thenReturn(new Actor(actor.tenantId(),actor.orgId(),
          actor.spaceId(),"other-account",actor.serviceActor(),actor.validUntilMillis()));
      var store = TimeInputExternalIT.store(source);
      var runs = new RunStartCoordinator(store,authority,null,null);
      var sql = new SqlSessionTemplate(ControlPersistence.sessions(source));
      var mapper = sql.getMapper(DebugSessionMapper.class);
      var fixture = new DebugFixture(List.of("p1"),0,60_000,0L,List.of(),List.of(),5);
      String digest = PackageDigest.ofBytes(new byte[]{1}).value();
      var session = UUID.randomUUID().toString();
      var binding = new Binding(session,actor.spaceId(),"debug-graph","1",digest,digest,fixture.digest().value(),digest,null);
      var begin = new Command("open",0,binding,fixture);
      var driver = new DebugSessionDriver(sql, commands,
          runs,authority,store,60_000,actor.spaceId());
      var clients = java.util.concurrent.Executors.newFixedThreadPool(2);
      Status first;
      try {
        var startBoth = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Status> simultaneous = () -> {
          startBoth.await();
          return driver.command("owner",actor.spaceId(),session,begin,false);
        };
        var left = clients.submit(simultaneous);
        var right = clients.submit(simultaneous);
        startBoth.countDown();
        first = left.get(40,java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(first,right.get(40,java.util.concurrent.TimeUnit.SECONDS));
      } finally { clients.shutdownNow(); }
      assertEquals("FRESH_ACCEPTED",first.waitReason());
      assertEquals("NOT_ACQUIRED",first.releaseState());
      var restored = new DebugSessionDriver(sql, commands,
          runs,authority,store,60_000,actor.spaceId());
      assertEquals(first, restored.command("owner",actor.spaceId(),session,begin,false));
      assertEquals(first, restored.status("owner",actor.spaceId(),session));
      assertEquals(first, restored.reconcile(actor.spaceId(),session,binding));
      assertEquals("DEBUG_SESSION_NOT_FOUND",assertThrows(RunStartException.class,
          () -> restored.reconcile(actor.spaceId(),session,new Binding(session,actor.spaceId(),binding.graphId(),"2",
              digest,digest,fixture.digest().value(),digest,null))).code());
      assertEquals(first.runScope(),store.find(actor,mapper.find(session).requestId()).runScope());
      assertEquals("DEBUG_COMMAND_CONFLICT",assertThrows(RunStartException.class,
          () -> restored.command("owner",actor.spaceId(),session,begin,true)).code());
      var cancel = new Command("close",first.version(),binding,fixture);
      assertEquals(404,assertThrows(RunStartException.class,
          () -> restored.command("other",actor.spaceId(),session,cancel,true)).status());
      var closed = restored.command("owner",actor.spaceId(),session,cancel,true);
      assertEquals("CANCELLED",closed.phase());
      assertEquals("RELEASED",closed.releaseState());
      assertEquals("ABORTED",store.find(actor,mapper.find(session).requestId()).phase().name());
      assertEquals(closed, restored.command("owner",actor.spaceId(),session,cancel,true));
      assertEquals("DEBUG_VERSION_STALE", assertThrows(RunStartException.class,() -> restored.command("owner",
          actor.spaceId(),session,new Command("late",first.version(),binding,fixture),false)).code());
      assertEquals(first, restored.command("owner",actor.spaceId(),session,begin,false));
      assertEquals(closed, restored.status("owner",actor.spaceId(),session));
      var expiring = new DebugSessionDriver(sql,commands,
          runs,authority,store,3000,actor.spaceId());
      String timed = UUID.randomUUID().toString();
      var expires = new Binding(timed, actor.spaceId(),binding.graphId(),binding.graphRevision(),digest,digest,
          fixture.digest().value(),digest,null);
      var timedStatus = expiring.command("owner",actor.spaceId(),timed,new Command("open",0,expires,fixture),false);
      for (int i=0; i<120 && !Boolean.TRUE.equals(mapper.expired(timed)); i++) Thread.sleep(100);
      assertEquals(true,mapper.expired(timed));
      expiring.retireExpired(actor.serviceActor());
      var retired = expiring.status("owner",actor.spaceId(),timed);
      assertEquals("CANCELLED",retired.phase());
      assertEquals("SESSION_EXPIRED",retired.waitReason());
      assertEquals(0L,retired.clockMillis());
      assertEquals("RELEASED",retired.releaseState());
      assertEquals("ABORTED",store.find(actor,mapper.find(timed).requestId()).phase().name());
      assertNotEquals(first.runScope(),timedStatus.runScope());
      System.out.println("DEBUG_EXPIRED_SCOPE_RELEASE_PASS scope="+timedStatus.runScope());
      System.out.println("DEBUG_FRESH_REPLAY_CANCEL_PASS operation="+first.operationId()+" scope="+first.runScope());
    }
  }
}
