package io.gewu.platform.control;

import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.persistence.MyBatisRunStartStore;
import io.gewu.platform.control.persistence.RunStartMapper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 独立验收进程，仅让本次运行的新 STOP 审计意图写入失败。应用制品没有故障注入入口。 */
public final class RunStopAuditFaultProcess {
  private RunStopAuditFaultProcess() {}

  public static void main(String[] args) throws Exception {
    Path fixture=Path.of(args[0]);
    Properties context=read(fixture.resolve("context.properties"));
    Properties connections=read(Path.of(context.getProperty("connections")));
    require(connections.getProperty("jdbc.url").matches(
        "jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"),"UNAUTHORIZED_DATABASE");
    var clock=Clock.systemUTC();
    var actor=new Actor(context.getProperty("tenant"),context.getProperty("org"),context.getProperty("space"),
        context.getProperty("actor"),context.getProperty("service"),clock.millis()+Duration.ofMinutes(2).toMillis());
    try (var source=ControlPersistence.dataSource(connections)) {
      var mapper=new SqlSessionTemplate(ControlPersistence.sessions(source)).getMapper(RunStartMapper.class);
      var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
      var store=new MyBatisRunStartStore(mapper,tx,clock);
      var row=store.find(actor,context.getProperty("request"));
      require(row.operationId().equals(context.getProperty("operation")),"UNEXPECTED_RUN");
      Files.createFile(fixture.resolve("ready"));
      awaitSignal(fixture.resolve("execute"));
      var initial=store.readInitialAuthority(actor,row);
      require("RUNNING".equals(initial.gate().mode()),"GATE_NOT_RUNNING");
      var original=store.readSampleFrame(actor,row,1);
      require(SampleExecution.ISSUED.equals(original.state()),"ROUND_NOT_ISSUED");
      require(mapper.sampleTermination(row)==null && stopAudits(source,row)==0,"STOP_ALREADY_EXISTS");

      var attempts=new AtomicInteger();
      var fault=(RunStartMapper)Proxy.newProxyInstance(RunStartMapper.class.getClassLoader(),
          new Class<?>[]{RunStartMapper.class},(proxy,method,values) -> {
            if (method.getName().equals("audit") && "SAMPLE_STOP_REQUESTED".equals(values[2])) {
              require(row.equals(values[1]),"UNEXPECTED_AUDIT_OWNER");
              // 正常 STOP 已在本事务内写入切点和排空门。只拒绝最后的最小审计写入。
              require(mapper.sampleTermination(row)!=null && "DRAINING".equals(mapper.gate(row).mode()),
                  "STOP_WRITES_MISSING_BEFORE_AUDIT");
              attempts.incrementAndGet();
              return 0;
            }
            try { return method.invoke(mapper,values); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
          });
      try {
        new MyBatisRunStartStore(fault,tx,clock).beginSampleTermination(actor,row,SampleTermination.Reason.STOP);
        throw new IllegalStateException("UNAUDITED_STOP_ACCEPTED");
      } catch (IllegalStateException failure) {
        if (!"START_ATOMIC_WRITE_FAILED".equals(failure.getMessage())) throw failure;
      }
      require(attempts.get()==1,"AUDIT_FAULT_NOT_INJECTED_ONCE");
      require(mapper.sampleTermination(row)==null && stopAudits(source,row)==0,"FAILED_STOP_PERSISTED");
      require(initial.equals(store.readInitialAuthority(actor,row)),"FAILED_STOP_CHANGED_AUTHORITY");
      require(original.equals(store.readSampleFrame(actor,row,1)),"FAILED_STOP_CHANGED_FRAME");
      var proof=new Properties();
      proof.setProperty("workDigest",original.workDigest());
      proof.setProperty("failure","START_ATOMIC_WRITE_FAILED");
      proof.setProperty("stopAuditAttempts",Integer.toString(attempts.get()));
      proof.setProperty("gateRevision",Long.toString(initial.gate().revision()));
      try (var out=Files.newBufferedWriter(fixture.resolve("proof.properties"))) { proof.store(out,null); }
    }
  }

  private static int stopAudits(DataSource source,Row row) throws Exception {
    try (var connection=source.getConnection(); var query=connection.prepareStatement("""
        SELECT COUNT(*) FROM task_run_start_audit
        WHERE tenant_id=? AND org_id=? AND space_id=? AND operation_id=? AND event_type='SAMPLE_STOP_REQUESTED'
        """)) {
      query.setString(1,row.tenantId());
      query.setString(2,row.orgId());
      query.setString(3,row.spaceId());
      query.setString(4,row.operationId());
      try (var records=query.executeQuery()) {
        require(records.next(),"AUDIT_READ_FAILED");
        return records.getInt(1);
      }
    }
  }

  private static Properties read(Path path) throws Exception {
    var properties=new Properties();
    try (var input=Files.newBufferedReader(path)) { properties.load(input); }
    return properties;
  }

  private static void awaitSignal(Path path) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
    while (!Files.exists(path)) {
      require(System.nanoTime()<deadline,"AUDIT_FIXTURE_SIGNAL_TIMEOUT");
      Thread.sleep(25);
    }
  }

  private static void require(boolean correct,String code) {
    if (!correct) throw new IllegalStateException(code);
  }

  // 允许的数据库主机由测试环境独立指定。缺失或格式不合法时，在打开连接前拒绝。
  private static String approvedMysqlHostPattern() {
    String host = System.getenv("GEWU_IT_MYSQL_HOST");
    if (host == null || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) {
      throw new IllegalStateException("GEWU_IT_MYSQL_HOST required for external tests");
    }
    return java.util.regex.Pattern.quote(host);
  }
}
