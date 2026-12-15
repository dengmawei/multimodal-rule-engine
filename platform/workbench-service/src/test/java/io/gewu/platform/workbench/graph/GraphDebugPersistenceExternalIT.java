package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.DebugRun;
import io.gewu.platform.workbench.graph.domain.GraphActor;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.workbench.persistence.WorkbenchDataSources;
import java.nio.file.*;
import java.util.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class GraphDebugPersistenceExternalIT {
  @Test void reservationRollbackVisibilityAndMonotonicReceipt() throws Exception {
    String config = System.getProperty("t02.connections");
    org.junit.jupiter.api.Assumptions.assumeTrue(config != null);
    var settings = new Properties();
    try (var reader = Files.newBufferedReader(Path.of(config))) { settings.load(reader); }
    try (var source = WorkbenchDataSources.create(settings,"debug-session-it")) {
      try (var connection = source.getConnection()) {
        assertEquals("gewu_it",connection.getCatalog());
        var scripts = new ScriptRunner(connection);
        scripts.setLogWriter(null); scripts.setErrorLogWriter(null); scripts.setStopOnError(true);
        for (String migration : List.of("V004__rule_debug_session.sql","V005__rule_debug_node_plan.sql")) {
          try (var reader = new java.io.InputStreamReader(getClass().getResourceAsStream("/db/migration/"+migration))) {
            scripts.runScript(reader);
          }
        }
        try (var columns=connection.getMetaData().getColumns(connection.getCatalog(),null,"rule_debug_session","dispatch_started")) {
          if (!columns.next()) {
            try (var reader=new java.io.InputStreamReader(getClass().getResourceAsStream("/db/migration/V006__rule_debug_dispatch_guard.sql"))) {
              scripts.runScript(reader);
            }
          }
        }
      }
      var mapper = new SqlSessionTemplate(GraphDraftPersistence.sessions(source)).getMapper(GraphDebugSessionMapper.class);
      var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
      String id = UUID.randomUUID().toString();
      String digest = PackageDigest.ofBytes(new byte[0]).value();
      var actor = new GraphActor("debug-test","org-"+id,"space-"+id,"reader","workbench",Long.MAX_VALUE,false);
      var row = new GraphDebugSessionMapper.Row(id,id,"graph","1",digest,digest,digest,digest,"{}","CREATED",0,
          null,null,0,null,"NOT_ACQUIRED",null);
      tx.executeWithoutResult(status -> {
        mapper.lockSpaceBudget(actor);
        assertEquals(0,mapper.active(actor));
        mapper.reserve(actor,row);
        assertEquals(row,mapper.byRequest(actor,id));
        assertEquals(1,mapper.active(actor));
        // 一条命令刚发出但没有结果；另一条只建了会话。库钟到期只能收回后者。
        mapper.dispatch(actor,id);
        var unusedId = UUID.randomUUID().toString();
        var unused = new GraphDebugSessionMapper.Row(unusedId,unusedId,"graph","1",digest,digest,digest,digest,"{}",
            "CREATED",0,null,null,0,null,"NOT_ACQUIRED",null);
        mapper.reserve(actor,unused);
        try {
          Thread.sleep(1200);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(interrupted);
        }
        assertEquals(1,mapper.expireUnused(actor,1));
        assertEquals("UNUSED_SESSION_EXPIRED",mapper.bySession(actor,unusedId).waitReason());
        assertEquals("CREATED",mapper.bySession(actor,id).phase());
        assertEquals(1,mapper.active(actor));
        var binding = new DebugRun.Binding(id,actor.spaceId(),"graph","1",digest,digest,digest,digest,null);
        var receipt = new DebugRun.Status(binding,1,0,"CANCELLED",null,null,null,"RELEASED");
        assertEquals(1,mapper.observe(GraphDebugSessionMapper.Owner.of(actor),receipt));
        assertEquals(0,mapper.observe(GraphDebugSessionMapper.Owner.of(actor),receipt));
        assertEquals(0,mapper.active(actor));
        mapper.saveNodePlan(id,digest,"{}");
        assertEquals(digest,mapper.nodePlan(id).payloadDigest());
        status.setRollbackOnly();
      });
      assertNull(mapper.bySession(actor,id));
      assertNull(mapper.nodePlan(id));
    }
  }
}
