package io.gewu.platform.control.persistence;

import io.gewu.platform.control.config.ControlPersistence;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 在授权的 InnoDB 库验证 R 前禁止领取、重试隔离以及完成帧的独立确认。 */
class StrictAsyncOperationExternalIT {
  private static final String MAPPER = "io.gewu.platform.control.persistence.StrictAsyncMapper.";
  private static final String MIGRATION = "V032__task_strict_async_operation.sql";

  @Test
  void reservedAttemptRequiresProtectedStartAndOnlyCurrentAttemptCanComplete() throws Exception {
    var connections = Path.of(System.getProperty("t02.connections"));
    try (var db = ControlPersistence.dataSource(TimeInputExternalIT.configuration(connections))) {
      var sessions = ControlPersistence.sessions(db);
      assertTrue(sessions.getConfiguration().hasStatement(MAPPER + "reserve"), "缺少 R 后领取语句");
      TimeInputExternalIT.applyMigration(db, MIGRATION);
      try (var session = sessions.openSession(false)) {
        var p = new HashMap<String,Object>(Map.of("operation", UUID.randomUUID().toString(),
            "unit", "unit","stage","stage","delivery","sample","sequence",1L,"event","{}",
            "now",1000L,"deadline",101000L,"maxAttempts",2));
        p.putAll(Map.of("request","request","start","{}","digest","a".repeat(64),"attempt","attempt-one",
            "session","first","branch","original","epoch",1L,"expires",46000L,"generation",1));
        assertEquals(1, session.insert(MAPPER + "admit", p));
        assertEquals(1, session.update(MAPPER + "start", p));
        assertEquals(0, session.update(MAPPER + "reserve", p));
        assertEquals(1, session.update(MAPPER + "protectStart", p));
        assertEquals(1, session.update(MAPPER + "reserve", p));
        assertEquals(0, session.update(MAPPER + "reserve", p));
        p.put("now",31000L);
        assertEquals(0, session.update(MAPPER + "retry", p));
        assertTrue(sessions.getConfiguration().hasStatement(MAPPER+"retryPhysicalTimeout"),"提前返回的物理超时必须允许安全重试");
        assertEquals(1, session.update(MAPPER + "retryPhysicalTimeout", p));
        p.putAll(Map.of("generation",2,"session","second","branch","successor","epoch",2L,
            "attempt","attempt-two","expires",76000L,"outcome","{}","status","SUCCESS"));
        assertEquals(1, session.update(MAPPER + "reserve", p));
        var late = new HashMap<>(p);
        late.putAll(Map.of("session","first","branch","original","epoch",1L,"attempt","attempt-one","generation",1));
        assertEquals(0, session.update(MAPPER + "receive", late));
        assertEquals(1, session.update(MAPPER + "receive", p));
        assertEquals(0, session.update(MAPPER + "receive", p));
        p.putAll(Map.of("end","{}","endDigest","b".repeat(64)));
        assertEquals(0,session.update(MAPPER+"finish",p),"尚未进入 R 的 B 不能产生 C");
        assertEquals(1,session.update(MAPPER+"protectResult",p));
        assertEquals(1, session.update(MAPPER + "finish", p));
        assertEquals(1, session.update(MAPPER + "protectEnd", p));
        assertEquals(0, session.update(MAPPER + "protectEnd", p));
        session.rollback();
      }
    }
  }

  @Test
  void actualTimerPersistsRegistrationConsumptionAndSeparateConfirmation() throws Exception {
    var config=Path.of(System.getProperty("t02.connections"));
    try (var db=ControlPersistence.dataSource(TimeInputExternalIT.configuration(config))) {
      TimeInputExternalIT.applyMigration(db,"V033__task_strict_async_timer.sql");
      var sessions=ControlPersistence.sessions(db);
      try (var session=sessions.openSession(false)) {
        var timers=session.getMapper(StrictAsyncTimerMapper.class);
        String operation=UUID.randomUUID().toString();
        var slot=new StrictAsyncTimerMapper.Slot(operation,"unit","afterLookup",1L,"data-one",60000L,
            "{}","ACTIVE",null,null,null,null);
        assertEquals(1,timers.insert(slot));
        assertEquals(slot,timers.active(operation,"unit").get(0));
        assertEquals(1,timers.consume(slot,"w60",3L,"sha256:"+"a".repeat(64),"{}"));
        assertEquals(0,timers.consume(slot,"w60",3L,"sha256:"+"a".repeat(64),"{}"));
        assertEquals(1,timers.activeCount(operation));
        assertTrue(timers.effects(operation,"unit","w60").isEmpty());
        var committed=timers.latest(operation,"unit","w60");
        assertEquals("CONSUMED",committed.phase());
        assertEquals(1,timers.confirm(committed));
        assertEquals(0,timers.confirm(committed));
        assertTrue(timers.active(operation,"unit").isEmpty());
        assertEquals(0,timers.activeCount(operation));
        assertEquals(3L,timers.effects(operation,"unit","w60").get(0).stateSeq());
        session.rollback();
      }
    }
  }

  @Test
  void backgroundDispatchOnlyClaimsOriginalGroupAndTakesOverExpiredLease() throws Exception {
    var config=Path.of(System.getProperty("t02.connections"));
    String mapper="io.gewu.platform.control.persistence.StrictAsyncDispatchMapper.";
    try (var db=ControlPersistence.dataSource(TimeInputExternalIT.configuration(config))) {
      var sessions=ControlPersistence.sessions(db);
      assertTrue(sessions.getConfiguration().hasStatement(mapper+"reserve"),"缺少有界后台调度领取");
      TimeInputExternalIT.applyMigration(db,"V034__task_strict_async_dispatch.sql");
      try (var session=sessions.openSession(false)) {
        var ticket=new HashMap<String,Object>(Map.of("operationId",UUID.randomUUID().toString(),"deliveryId","D1",
            "runScope","scope","tenantId","tenant","orgId","org","spaceId","space","serviceActor","service","dispatchGroup","group"));
        var p=new HashMap<String,Object>(Map.of("t",ticket,"now",100L,"until",200L,"lease","lease-one"));
        assertEquals(1,session.insert(mapper+"insert",p));
        ticket.put("dispatchGroup","other");
        assertEquals(0,session.update(mapper+"reserve",p));
        ticket.put("dispatchGroup","group");
        assertEquals(1,session.update(mapper+"reserve",p));
        assertEquals(0,session.update(mapper+"reserve",p));
        p.putAll(Map.of("lease","lease-two","now",201L,"until",301L));
        assertEquals(1,session.update(mapper+"reserve",p));
        p.put("lease","lease-one");
        assertEquals(0,session.delete(mapper+"finish",p));
        p.put("lease","lease-two");
        assertEquals(1,session.delete(mapper+"finish",p));
        session.rollback();
      }
    }
  }
}
