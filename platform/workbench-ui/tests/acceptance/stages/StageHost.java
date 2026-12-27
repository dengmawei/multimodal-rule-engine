import io.gewu.platform.control.api.PointRunObservationController;
import io.gewu.platform.control.api.StageObservationController;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.control.domain.StageProgress.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.WorkbenchJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.Context;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.json.WorkbenchObservation.*;
import io.gewu.platform.packages.admission.security.Permission;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.installation.api.InstallationController;
import io.gewu.platform.packages.installation.application.InstallationService;
import io.gewu.platform.packages.installation.domain.InstallationStore;
import io.gewu.platform.packages.installation.domain.ValidationBinding;
import io.gewu.platform.packages.references.api.RunReferenceController;
import io.gewu.platform.packages.references.application.RunReferenceService;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.SamplingTrial;
import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.apache.catalina.startup.Tomcat;
import org.springframework.context.annotation.*;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** 回环联验。只登记受控宿主，授权、控制器、窗口限时、查询和查证走原服务实现。 */
public class StageHost {
  @Configuration @EnableWebMvc static class Web {}
  static final Scope scope = new Scope("stage-tenant", "stage-org");
  static final String space = scope.spaceId();
  static final String serviceToken = UUID.randomUUID().toString();
  static final Clock clock = Clock.systemUTC();
  static final List<Tomcat> servers = new ArrayList<>();
  static Path root;

  static URI serve(String name, Object... controllers) throws Exception {
    Tomcat server = new Tomcat();
    var dir = Files.createDirectory(root.resolve(name));
    server.setBaseDir(dir.toString());
    server.setPort(0);
    server.getConnector().setProperty("address", "127.0.0.1");
    var web = server.addContext("", dir.toString());
    var spring = new GenericWebApplicationContext();
    new AnnotatedBeanDefinitionReader(spring).register(Web.class);
    for (var c : controllers) spring.getBeanFactory().registerSingleton(c.getClass().getSimpleName(), c);
    Tomcat.addServlet(web, "mvc", new DispatcherServlet(spring)).setLoadOnStartup(1);
    web.addServletMappingDecoded("/", "mvc");
    server.start();
    servers.add(server);
    return URI.create("http://127.0.0.1:" + server.getConnector().getLocalPort());
  }

  // 同一个测试主体和令牌分别装载完整、无样本、无运行权限三份授权，按测试指令切换授权服务实例。
  static URI packages(String name, Set<Permission> grants) throws Exception {
    var until = Instant.now().plusSeconds(600);
    var realm = new TestIdentityRealm(List.of(
        new TestIdentityRealm.Account("observer", false, TestIdentityRealm.hash(System.getenv("STAGE_TEST_TOKEN")),
            until, Map.of(scope, grants)),
        new TestIdentityRealm.Account("control", true, TestIdentityRealm.hash(serviceToken), until,
            Map.of(scope, Set.of(Permission.DELEGATE, Permission.RUN_CONTROL)))));
    var digest = PackageDigest.ofBytes(new byte[]{1});
    var unused = (InstallationStore) java.lang.reflect.Proxy.newProxyInstance(StageHost.class.getClassLoader(),
        new Class<?>[]{InstallationStore.class}, (proxy, method, args) -> { throw new AssertionError(method); });
    var access = new InstallationService(unused, new ValidationBinding(digest, digest, digest), (a,b)->false, clock);
    return serve(name, new InstallationController(access, realm, clock),
        new RunReferenceController(new RunReferenceService(null, clock), realm, clock));
  }

  static Object read(String name) throws Exception {
    var raw = Files.readString(Path.of("../contract-json/src/test/resources/workbench/v2/" + name + ".json"));
    return new WorkbenchJsonCodec().read(raw.replace("\"demo\"", "\"" + space + "\"")).data();
  }

  static StageProgress section(WorkbenchObservation evidence) {
    var w = Window.of(evidence);
    boolean waiting = w.state() == State.WAITING;
    boolean slow = w.computation() == Commit.COMMITTED;
    var source = new Source(space, "source-1", "temperature", "8", "3", "strict", "U01",
        io.gewu.platform.contracts.RuntimeWindow.Policy.STRICT,
        List.of(new Lane(0,"D1",13,9000L,10000L,false,false), new Lane(0,"D2",13,1L,
            waiting?null:10000L,false,waiting)), new Lag(waiting?54:0, null, waiting?200L:null));
    var compute = new Compute(space, "run-1", "v1", "temperature", "p0", "8", slow?42:41, null,
        new Lag(waiting||slow?0:6446, null, waiting||slow?null:1340L), 100L, 200L, 300L);
    var backup = new Backup(new BackupObservation(new BackupObservation.Query("worker", space, "source-1"),
        BackupObservation.State.RETRYING, 9000, 8000L), new Lag(5, 500L, 50L));
    return new StageProgress(w, source, compute, new Timers(2, waiting?0:1, 10000L, 15000L),
        new Projection(41L, 40L, 41L), slow?List.of(
            new Destination("A","1",new Lag(0,0L,null),0,0,5000),
            new Destination("B","2",new Lag(490,49000L,3500L),1,1,4510)):List.of(), backup);
  }

  public static void main(String[] args) throws Exception {
    root = Path.of(args[0]);
    URI full = packages("full", Set.of(Permission.READ,Permission.RUN_VIEW,Permission.SAMPLE_RESULT_READ));
    URI limited = packages("limited", Set.of(Permission.READ,Permission.RUN_VIEW));
    URI denied = packages("denied", Set.of(Permission.READ));
    Supplier<URI> endpoint = () -> Files.exists(root.resolve("deny-run")) ? denied :
        Files.exists(root.resolve("deny-sample")) ? limited : full;
    var auth = new HttpRunPreparationAuthority(endpoint, endpoint, "control", UUID.randomUUID().toString(),
        serviceToken, Duration.ofSeconds(5));
    var captures = new DiagnosticCapture(auth::authorizeSampleResults,
        SampleResultPolicy.parse("entityKey,eventTime,payload.temperature,payload.mean"), System::nanoTime);
    var runs = new PointRunObservations(auth::authorizeObservation, null, null, captures);
    var windows = new LinkedHashMap<Context,WorkbenchObservation>();
    var first = (WorkbenchObservation) read("complete-12");
    var last = (WorkbenchObservation) read("diagnostic");
    var confirmed = (Target) read("attempt-confirmed");
    // 15 个主动等待点、一个明确未提交点和一个慢端点跨越 16 条分页边界。
    for (int i=0;i<16;i++) {
      boolean pending = i==15;
      var base = pending?last:first;
      var c = base.context();
      var at = new Context(c.graph(), c.runId(), c.objectId(), c.sourceId(), c.nodeId(), c.eventId(),
          c.startMillis(), c.endMillis(), pending?13000:12000+50*i);
      var item = new WorkbenchObservation(at, base.branch(), base.cutoffMillis(), base.trustedThroughMillis(),
          base.finalizedAtMillis(), base.result(), base.members(), base.expectedMembers(), base.samples(),
          pending?Commit.NOT_COMMITTED:base.computation(), List.of());
      windows.put(at,item);
    }
    var c = last.context();
    var later = new Context(c.graph(),c.runId(),c.objectId(),c.sourceId(),c.nodeId(),c.eventId(),0,10000,13500);
    windows.put(later,new WorkbenchObservation(later,last.branch(),null,10000L,13000L,last.result(),last.members(),
        last.expectedMembers(),last.samples(),last.computation(),last.targets()));
    var archive = new StageObservations.Archive() {
      public WorkbenchObservation window(Context context, Branch branch) { return windows.get(context); }
      public Target attempt(AttemptRef ref) { return ref.equals(confirmed.original()) ? confirmed : null; }
    };
    var host = runs.stages().track(new PointRunObservations.Scope(scope.tenantId(),scope.orgId(),space,"control"),
        c.graph(), c.runId(), "v1", Set.of("temperature","mean"), archive, window -> {
          if (!window.context().equals(later)) throw new AssertionError("wrong capture point");
          var row = new SamplingTrial.Row("input","D1",5000,Map.of("temperature",20d));
          return new StageObservations.Captured(window,new DiagnosticCapture.Sample("42",row));
        });
    windows.values().forEach(item -> host.record(section(item)));
    URI control = serve("control",new StageObservationController(runs),new PointRunObservationController(runs));
    System.out.println("READY " + control + " " + full + " " + space);
    System.out.flush();
    System.in.read();
    host.close();
    for (var server:servers) {server.stop(); server.destroy();}
  }
}
