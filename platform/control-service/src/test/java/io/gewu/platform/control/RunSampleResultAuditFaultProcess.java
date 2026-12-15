package io.gewu.platform.control;

import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.persistence.MyBatisRunStartStore;
import io.gewu.platform.control.persistence.RunStartMapper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 独立验收进程，从真实持久运行读报告，故障仅限本次结果读取的最小审计写入。 */
public final class RunSampleResultAuditFaultProcess {
  private RunSampleResultAuditFaultProcess() {}

  public static void main(String[] args) throws Exception {
    Path fixture=Path.of(args[0]);
    var context=read(fixture.resolve("context.properties"));
    var connections=read(Path.of(context.getProperty("connections")));
    require(connections.getProperty("jdbc.url").matches(
        "jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"),"UNAUTHORIZED_DATABASE");
    var clock=Clock.systemUTC();
    var reader=new SampleResultPolicy.Reader(context.getProperty("tenant"),context.getProperty("org"),
        context.getProperty("space"),"sample-result-user","control-runtime",clock.millis()+Duration.ofMinutes(2).toMillis());
    String operation=context.getProperty("operation");
    var viewer=new SampleObservation.Viewer(reader.tenantId(),reader.orgId(),reader.spaceId(),reader.actorId(),
        reader.serviceActor(),reader.validUntilMillis());
    try(var data=ControlPersistence.dataSource(connections); var evidenceRead=data.getConnection()) {
      evidenceRead.setReadOnly(true);
      var mapper=new SqlSessionTemplate(ControlPersistence.sessions(data)).getMapper(RunStartMapper.class);
      var transaction=new TransactionTemplate(new DataSourceTransactionManager(data));
      var before=mapper.scopedSampleObservation(viewer,operation);
      require(before!=null && before.capturedEffects()>0,"MISSING_REAL_CAPTURE");
      int auditBefore=auditCount(evidenceRead,reader,operation);
      require(auditBefore==1,"READER_AUDIT_BASELINE_MISMATCH");
      var attempts=new AtomicInteger();
      var fault=(RunStartMapper)Proxy.newProxyInstance(RunStartMapper.class.getClassLoader(),
          new Class<?>[]{RunStartMapper.class},(proxy,method,values)->{
            if(method.getName().equals("auditSampleResult")) {
              require(reader.equals(values[2]) && "SAMPLE_REPORT_READ".equals(values[3]),"UNEXPECTED_READER_OR_AUDIT");
              require(operation.equals(((io.gewu.platform.control.domain.RunStart.Row)values[1]).operationId()),
                  "UNEXPECTED_OPERATION");
              attempts.incrementAndGet();
              return 0;
            }
            try { return method.invoke(mapper,values); }
            catch(InvocationTargetException failure) { throw failure.getCause(); }
          });
      try {
        new MyBatisRunStartStore(fault,transaction,clock).readSampleReport(reader,operation,true,2,
            SampleResultPolicy.parse("payload.count"));
        throw new IllegalStateException("UNRECORDED_SAMPLE_RESULT_RETURNED");
      } catch(IllegalStateException expected) {
        if(!"START_ATOMIC_WRITE_FAILED".equals(expected.getMessage())) throw expected;
      }
      require(attempts.get()==1,"EXPECTED_ONE_AUDIT_ATTEMPT");
      int after=auditCount(evidenceRead,reader,operation);
      require(auditBefore==after && before.equals(mapper.scopedSampleObservation(viewer,operation)),
          "FAILED_READ_CHANGED_DURABLE_FACTS");
      System.out.println("auditAttempts=1; committedBefore="+auditBefore+"; committedAfter="+after
          +"; resultWithheld=true; progressUnchanged=true");
    }
  }

  private static int auditCount(Connection connection,SampleResultPolicy.Reader reader,String operation) throws Exception {
    try(var query=connection.prepareStatement("""
        SELECT COUNT(*) FROM task_run_start_audit WHERE tenant_id=? AND org_id=? AND space_id=?
        AND operation_id=? AND actor_id=? AND event_type='SAMPLE_REPORT_READ'
        """)) {
      query.setString(1,reader.tenantId());query.setString(2,reader.orgId());query.setString(3,reader.spaceId());
      query.setString(4,operation);query.setString(5,reader.actorId());
      try(var rows=query.executeQuery()) {
        require(rows.next(),"AUDIT_BASELINE_UNAVAILABLE");
        return rows.getInt(1);
      }
    }
  }

  private static Properties read(Path path) throws Exception {
    var properties=new Properties();
    try(var input=Files.newBufferedReader(path)) { properties.load(input); }
    return properties;
  }

  private static void require(boolean correct,String code) {
    if(!correct) throw new IllegalStateException(code);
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
