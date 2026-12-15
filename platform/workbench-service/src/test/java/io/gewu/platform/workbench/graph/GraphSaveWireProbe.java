package io.gewu.platform.workbench.graph;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.application.GraphSaveCoordinator;
import io.gewu.platform.workbench.graph.application.PackageGraphClient;
import io.gewu.platform.workbench.graph.config.GraphWorkbenchConfiguration;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import static org.junit.jupiter.api.Assertions.*;

/** 制品验收调用实际工作台装配，构造内部快照以测协调边界。待 Planner 接通后由正式入口提供准备结果。 */
public final class GraphSaveWireProbe {
  private GraphSaveWireProbe() {}

  public static Map<String,Object> run(String settings, String proxy, String bearer, String space,
      String digest, String operatorType, long generation) throws InterruptedException {
    String saveId = UUID.randomUUID().toString();
    GraphSaveIntent committed;
    GraphSaveReference kept;
    GraphSaveIntent interrupted;
    GraphSaveReference interruptedReference;
    var facts = new LinkedHashMap<String,Object>();
    try (var context = start(settings,proxy,false)) {
      var client = context.getBean(PackageGraphClient.class);
      var actor = client.authorize(bearer,space);
      var store = context.getBean(GraphSaveStore.class);
      var drafts = context.getBean(GraphDraftStore.class);
      var coordinator = context.getBean(GraphSaveCoordinator.class);
      String graph = drafts.create(actor,UUID.randomUUID().toString(),"真实包引用验收").graphId();
      var binding = List.of(new GraphPackageBinding(digest,operatorType,generation));
      var prepared = new PreparedGraphSnapshot("真实包引用验收",
          "{\"nodes\":[{\"nodeId\":\"one\",\"packageDigest\":\"" + digest + "\"}],\"edges\":[]}",
          "{}","{\"status\":\"PARTIAL\"}","PARTIAL");

      // 两个意图都先接纳，因而失败方必须关闭自己的 NEW 引用，不能误用成功方的历史引用。
      String losingSave = UUID.randomUUID().toString();
      var losing = store.accept(actor,losingSave,graph,new Revision("0"),prepared,binding);
      interrupted = store.accept(actor,UUID.randomUUID().toString(),graph,new Revision("0"),prepared,binding);
      interruptedReference = store.references(interrupted.operationId(),actor.serviceActor()).get(0);
      committed = coordinator.submit(bearer,space,saveId,graph,new Revision("0"),prepared,binding).intent();
      assertEquals("COMMITTED",committed.phase());
      kept = store.references(committed.operationId(),actor.serviceActor()).get(0);
      assertEquals("ACTIVE",client.get(committed,kept).state());
      var conflict = coordinator.resume(bearer,space,losingSave).intent();
      assertEquals(losing.operationId(),conflict.operationId());
      assertEquals("ABORTED",conflict.phase());
      assertEquals("CAS_CONFLICT",conflict.reason());
      var released = store.references(conflict.operationId(),actor.serviceActor()).get(0);
      assertNotEquals(kept.referenceId(),released.referenceId());
      assertEquals("CLOSED",released.state());
      assertEquals("RELEASED",client.get(conflict,released).state());
      assertEquals("ACTIVE",client.get(committed,kept).state());
      assertEquals("1",drafts.get(actor,graph).revision());
      facts.put("graphId",graph);
      facts.put("committedOperation",committed.operationId());
      facts.put("retainedReference",kept.referenceId());
      facts.put("compensatedReference",released.referenceId());
      facts.put("compensation","RELEASED");
      facts.put("conflict","CAS_CONFLICT");
      // 切在远端已获取、本地尚未确认的位置，重建后只靠服务身份扫描补偿。
      assertEquals("ACTIVE",client.acquire(bearer,interrupted,interruptedReference).state());
      assertEquals("PLANNED",store.references(interrupted.operationId(),actor.serviceActor()).get(0).state());
    }
    // 关闭并重新装配工作台连接池与协调器，查询持久意图并重复原请求。
    try (var context = start(settings,proxy,true)) {
      var client = context.getBean(PackageGraphClient.class);
      var actor = client.authorize(bearer,space);
      assertEquals(committed,context.getBean(GraphSaveStore.class).query(actor,saveId));
      assertEquals(committed,context.getBean(GraphSaveCoordinator.class).resume(bearer,space,saveId).intent());
      assertEquals("ACTIVE",client.get(committed,kept).state());
      facts.put("recoveredOriginalSave",true);
      var store = context.getBean(GraphSaveStore.class);
      long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
      GraphSaveIntent recovered;
      do {
        recovered = store.get(interrupted.operationId(),actor.serviceActor());
        if (recovered.phase().equals("ABORTED")) break;
        Thread.sleep(150);
      } while (System.nanoTime() < deadline);
      assertEquals("ABORTED",recovered.phase());
      assertEquals("CAS_CONFLICT",recovered.reason());
      assertEquals("RELEASED",client.get(recovered,interruptedReference).state());
      assertEquals("ACTIVE",client.get(committed,kept).state());
      facts.put("automaticallyRecoveredOperation",recovered.operationId());
      facts.put("automaticallyRecoveredReference",interruptedReference.referenceId());
      facts.put("automaticCompensation","RELEASED");
    }
    return facts;
  }

  private static AnnotationConfigApplicationContext start(String settings,String proxy,boolean recover) {
    var context = new AnnotationConfigApplicationContext();
    try {
      context.getEnvironment().setActiveProfiles("t02-isolated-test");
      context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("graph-wire-probe",Map.of(
          "gewu.graph-saves.enabled","true","gewu.graph-saves.runtime-file",settings,"gewu.t02.proxy-file",proxy,
          "gewu.graph-saves.recovery-enabled",Boolean.toString(recover),"gewu.graph-saves.recovery-delay-millis","100")));
      context.register(GraphWorkbenchConfiguration.class);
      context.refresh();
      return context;
    } catch (RuntimeException failure) {
      context.close();
      throw failure;
    }
  }
}
