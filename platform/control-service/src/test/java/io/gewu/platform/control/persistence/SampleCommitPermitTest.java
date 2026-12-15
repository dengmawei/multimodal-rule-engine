package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class SampleCommitPermitTest {
  private final RunStartMapper mapper=mock(RunStartMapper.class);
  private final MyBatisSampleExecution execution=new MyBatisSampleExecution(mapper,new MyBatisSampleIngress(mapper));
  private final String digest=SampleRound.hash("layout");
  private final String previous=SampleRound.hash("prefix");
  private final Row run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
      "run","scope",Phase.PREPARED,null,null,null,null);
  private final Gate gate=new Gate("operation","run","scope","decision","command","worker","session",digest,Gate.RUNNING,2);
  private final Assignment owner=new Assignment("operation","stage","unit","replica","worker","session","permit",
      1,1,"branch",Assignment.ARMED);
  private final Snapshot authority=new Snapshot(gate,List.of(owner));
  private final SampleRound.Work work=new SampleRound.Work("command","session","run",digest,digest,"stage","unit","permit",
      "branch",1,1,"delivery",SampleRound.hash("{}"),"{}",0);
  private final SampleRound.Result result=SampleRound.Result.of(work,List.of());

  @Test void delayedReplyCannotMakeAFirstCommitAtTheDeadlineEvenWhileTheOwnerStillMatches() {
    var frame=frame(false);
    stubFrame(frame);
    when(mapper.sampleCommitMillis()).thenReturn(2000L);
    var permit=new SampleExecution.CommitPermit(work.digest(),2000L);

    var expired=assertThrows(RunStartException.class,() -> execution.commit(run,authority,work,result,permit));

    assertEquals("SAMPLE_COMMIT_PERMIT_EXPIRED",expired.code());
    assertEquals(409,expired.status());
    verify(mapper).sampleExecution(run);
    verify(mapper).sampleFrame(run,1);
    verify(mapper).sampleCommitMillis();
    verifyNoMoreInteractions(mapper);
  }

  @Test void aCommittedReceiptRemainsReadableAfterTheCommitPermitExpires() {
    var frame=frame(true);
    stubFrame(frame);
    var permit=new SampleExecution.CommitPermit(work.digest(),1L);

    assertEquals(frame.progress(),execution.commit(run,authority,work,result,permit));
    verify(mapper).sampleExecution(run);
    verify(mapper).sampleFrame(run,1);
    verifyNoMoreInteractions(mapper);
  }

  @Test void retryKeepsTheIssuedWorkButCannotExtendAnEarlierInvocation() {
    var frame=frame(false);
    stubFrame(frame);
    var actor=new Actor("tenant","org","space","actor","service",Long.MAX_VALUE);
    var transactions=mock(TransactionTemplate.class);
    when(transactions.execute(any())).thenAnswer(call ->
        call.<TransactionCallback<?>>getArgument(0).doInTransaction(new SimpleTransactionStatus()));
    var store=new MyBatisRunStartStore(mapper,transactions,Clock.systemUTC(),null,1_000L);
    when(mapper.lock(actor,run.requestId())).thenReturn(run);
    when(mapper.gate(run)).thenReturn(gate);
    when(mapper.assignments(run)).thenReturn(List.of(owner));
    when(mapper.sampleCommitMillis()).thenReturn(1_000L,2_001L);

    var previousAttempt=store.issueSampleFrame(actor,run,1);
    var retry=store.issueSampleFrame(actor,run,1);

    assertEquals(frame,previousAttempt.frame());
    assertEquals(frame,retry.frame());
    assertEquals(2_000L,previousAttempt.permit().deadlineMillis());
    assertEquals(3_001L,retry.permit().deadlineMillis());
    assertThrows(RunStartException.class,() -> previousAttempt.permit().require(work,2_001L));
    assertDoesNotThrow(() -> retry.permit().require(work,2_001L));
    verify(mapper,never()).insertSampleFrame(any());
  }

  @Test void anOldPermitCannotBeUsedForAnotherWorkAndTheFinalSqlUsesTheDatabaseClock() throws Exception {
    var frame=frame(false);
    stubFrame(frame);
    var mismatch=new SampleExecution.CommitPermit(digest,2000L);
    assertEquals("SAMPLE_COMMIT_PERMIT_MISMATCH",
        assertThrows(RunStartException.class,() -> execution.commit(run,authority,work,result,mismatch)).code());

    var dataSource=mock(DataSource.class);
    var settings=ControlPersistence.sessions(dataSource).getConfiguration();
    String prefix=RunStartMapper.class.getName()+".";
    var clockStatement=settings.getMappedStatement(prefix+"sampleCommitMillis");
    assertTrue(clockStatement.isFlushCacheRequired());
    var issueClock=clockStatement.getBoundSql(Map.of());
    var finalWrite=settings.getMappedStatement(prefix+"commitSampleFrame")
        .getBoundSql(Map.of("frame",frame,"prefix",previous,"result","{}","deadlineMillis",2000L));
    assertTrue(issueClock.getSql().contains("UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))"));
    String clockExpression=issueClock.getSql().strip().substring("SELECT ".length()).replaceAll("\\s+","");
    assertTrue(finalWrite.getSql().replaceAll("\\s+","").contains(clockExpression+"<?"),finalWrite.getSql());
    assertEquals("deadlineMillis",finalWrite.getParameterMappings().get(finalWrite.getParameterMappings().size()-1).getProperty());
    verifyNoInteractions(dataSource);
  }

  private void stubFrame(SampleExecution.Frame frame) {
    when(mapper.sampleExecution(run)).thenReturn(new SampleExecution.Binding("operation","decision","stage","unit","sink",
        "capture",digest,"exchange"));
    when(mapper.sampleFrame(run,1)).thenReturn(frame);
  }

  private SampleExecution.Frame frame(boolean committed) {
    return new SampleExecution.Frame("operation",1,work.digest(),WorkerPreparationCodec.write(work),previous,
        committed ? SampleRound.framePrefix(previous,work,result) : null,
        committed ? WorkerPreparationCodec.write(result) : null,
        committed ? SampleExecution.COMMITTED : SampleExecution.ISSUED);
  }
}
