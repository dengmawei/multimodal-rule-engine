package io.gewu.platform.control.application;

import static io.gewu.platform.control.application.ManagedRunMysqlProbe.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Action;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import io.gewu.platform.contracts.RuntimeCommit.Calculation;
import io.gewu.platform.contracts.RuntimeCommit.Input;
import io.gewu.platform.contracts.RuntimeCommit.Lookup;
import io.gewu.platform.contracts.RuntimeCommit.Outcome;
import io.gewu.platform.contracts.RuntimeCommit.Partition;
import io.gewu.platform.contracts.RuntimeCommit.Result;
import io.gewu.platform.contracts.RuntimeCommit.Target;
import io.gewu.platform.control.application.ManagedRunLifecycle.Evidence;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.DeliveryJournal.Binding;
import io.gewu.platform.worker.delivery.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunTransferMapper;
import org.mybatis.spring.SqlSessionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 受控单分区宿主。所有许可取自控制库，交付租约单独授予，原计算帧和交付事件分两个 Kafka 日志。 */
public final class WorkerTransferProbe extends ManagedRunSample {
  private static final Path OUT = Path.of("target/worker-transfer");
  private static final RuntimeJsonCodec JSON = new RuntimeJsonCodec();
  private static final TargetDelivery.Limits LIMITS = new TargetDelivery.Limits(8, 8192);
  private final List<String> trace = new ArrayList<>();
  private final List<TargetDelivery.Timing> timings = new ArrayList<>();
  private final String targetToken = UUID.randomUUID().toString();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final Map<Identity, String> bodies = new HashMap<>();
  private RuntimeArchive content;
  private PartitionAuthority partitions;
  private Authority origin;
  private ManagedRunLifecycle runs;
  private Binding binding;
  private DeliveryEndpoint endpoint;
  private boolean draining;
  private long deliveryLease = 31;
  private Cut frozen;
  private Image loaded;
  private String episode;
  private String recovery;

  WorkerTransferProbe() throws Exception { super(); }

  /** 源端停领与控制决定是两个不同的时点。清除停领后仍必须由数据库拒绝旧代。 */
  @Override public void access(IdentityProof worker, Partition partition) {
    super.access(worker, partition);
    require(!draining, "SOURCE_DRAINING");
    require(binding.partition().equals(partition), "WRONG_PARTITION");
  }

  @Override public Evidence evidence(Command command, State state) {
    var template = super.evidence(command, state);
    if (command.operation() == START) return template;
    require(draining && frozen != null, "SOURCE_NOT_DRAINED");
    var cut = new Cut(frozen.owner(), frozen.authority(), frozen.image(), command.switchMillis());
    var target = command.operation() == MOVE ? Map.of(p0, loaded) : template.restored();
    return new Evidence(template.compiled(), sdk, codec, template.calendars(), template.reservation(),
        Map.of(p0, cut), target, template.restoreBytes());
  }

  @Override public void verify(Command command, Evidence evidence) {
    super.verify(command, evidence);
    if (command.operation() != START)
      require(draining && frozen.image().equals(loaded), "CUT_CHANGED");
  }

  private record Work(List<Cell> cells, Identity alarm, Identity window) {}
  private record Request(String method, String effect, String attempt, String digest, String body) {}

  /** 回环目标保留首次 PUT，故意不返回回执。GET 必须命中原效果、原尝试和摘要，禁止携带业务原文。 */
  private void receive(HttpExchange exchange) throws IOException {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      if (!List.of("Bearer " + targetToken).equals(headers.get("Authorization"))
          || !List.of(binding.targetId().value()).equals(headers.get("X-Gewu-Target-Id"))) {
        exchange.sendResponseHeaders(403, -1);
        return;
      }
      var request = new Request(exchange.getRequestMethod(),
          exchange.getRequestURI().getPath().substring("/effects/".length()),
          headers.getFirst("X-Gewu-Attempt-Id"), headers.getFirst("X-Gewu-Effect-Digest"),
          new String(exchange.getRequestBody().readAllBytes(), UTF_8));
      requests.add(request);
      if ("PUT".equals(request.method())) {
        exchange.sendResponseHeaders(204, -1);
        return;
      }
      var first = requests.get(0);
      if (!request.equals(new Request("GET", first.effect(), first.attempt(), first.digest(), ""))) {
        exchange.sendResponseHeaders(409, -1);
        return;
      }
      var reply = write(Map.of("targetId", binding.targetId().value(), "effectId", first.effect(),
          "payloadDigest", first.digest(), "receiptId", "receipt1")).getBytes(UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, reply.length);
      exchange.getResponseBody().write(reply);
    }
  }

  /** 固定会话不能切换到新许可。每次恢复、登记、出网及交付日志提交前均重读控制行。 */
  private final class Session implements RuntimeRecovery.Access, DeliveryJournal.Access, TargetDelivery.Access,
      RuntimeJournal.Access, AutoCloseable {
    final Grant grant;
    Authority owner;
    RuntimeJournal journal;
    boolean loseReply;

    Session(Decision decision) {
      grant = decision.state().grants().get(0);
      owner = authority(grant, grant.origin());
    }

    void open(SchedulerKafka kafka, KafkaBatchLog.Binding log) {
      var pending = partitions.latest(scope, grant.worker(), owner)
          .filter(a -> a.outcome() == Outcome.UNKNOWN).map(PartitionAuthority.Attempt::candidate).orElse(null);
      journal = new RuntimeJournal(kafka.settings(), log, content, this, origin, owner, pending);
      owner = journal.current();
    }

    @Override public void close() { journal.close(); }
    @Override public void check(Authority before) { runs.requireCurrent(scope, grant.worker(), before); }
    @Override public void reserve(Authority before, RuntimeCommit frame) {
      partitions.register(scope, grant.worker(), before, frame);
    }
    @Override public void settle(Authority before, Lookup result) {
      if (loseReply) throw new IllegalStateException("SIMULATED_LOST_COMMIT_REPLY");
      partitions.settle(scope, grant.worker(), before, result);
    }

    @Override public Authority current() {
      runs.requireCurrent(scope, grant.worker(), owner);
      return owner;
    }

    @Override public void requireWriter(long epoch) {
      current();
      partitions.checkDelivery(scope, grant.worker(), owner, epoch, digest(write(binding)));
    }

    @Override public void requireDelivery(Binding requested, DeliveryEndpoint route, TargetDelivery.Operation op) {
      requireWriter(deliveryLease);
      require(binding.equals(requested) && route == endpoint, "BINDING_DENIED");
    }

    @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
      frame.requireAppend(current());
      require(additions.bytes() <= LIMITS.bytes(), "RETAIN_LIMIT");
    }

    @Override public Lookup lookup(Boundary original) {
      return journal.lookup(original);
    }

    @Override public RuntimeCommit committed(Boundary ref) { return journal.committed(ref); }
    @Override public byte[] state(Boundary ref) { return content.read(committed(ref).stateDigest()); }
    @Override public int size(Target target) { return read(target).length; }
    @Override public byte[] read(Target target) { return content.read(target.payloadDigest()); }

    TargetDelivery sender(DeliveryJournal journal) {
      return new TargetDelivery(journal, this, LIMITS,
          Map.of(binding, new TargetDelivery.Route(endpoint, LIMITS, LIMITS)), timings::add);
    }

    /** 旧方缓存的前驱和许可彼此仍匹配。真正阻止新候选占用额度的是 requireStorage 中的实时核权。 */
    void staleClaim(TargetDelivery sender) {
      var candidate = new RuntimeCommit(2, owner.head(), grant.epoch(), grant.permit(),
          owner.head().commitSeq() + 1, List.of(), codec, digest("stale"),
          List.of(), List.of(), List.of());
      candidate.requireAppend(owner);
      sender.reserve(candidate, owner);
    }

    /** 受控宿主按真实提交许可和原前驱写入 v2 帧。仅模拟输入与业务状态，提交未知不重试。 */
    void append(SchedulerKafka kafka, KafkaBatchLog.Binding log, TargetDelivery sender, Work work,
                List<Result> outputs) throws Exception {
      var key = work.cells().get(0).key();
      long next = owner.nextPositions().get(id("in")) + 1;
      byte[] state = write(work).getBytes(UTF_8);
      var timer = new Action(node, key, id("deadline"), RuntimeWindow.Domain.EVENT_TIME, boundary + 10, 7);
      var frame = new RuntimeCommit(2, owner.head(), owner.ownerEpoch(), owner.permitId(),
          owner.head().commitSeq() + 1, List.of(new Input(id("in"), next - 1, next, digest("source-" + next))),
          codec, PackageDigest.ofBytes(state), List.of(timer),
          List.of(new Calculation(key, null, id("trigger-" + next), outputs)), List.of());
      plans.get(1).partitions().requireFrame(frame);
      outputs.forEach(result -> result.targets().forEach(target ->
          content.retain(target.payloadDigest(), bodies.get(target.payloadRef()).getBytes(UTF_8))));
      var ref = sender.reserve(frame, current()).original();
      assertEquals(JSON.reference(frame), ref);

      if (ref.commitSeq() == 1) {
        loseReply = true;
        assertEquals("SIMULATED_LOST_COMMIT_REPLY", assertThrows(IllegalStateException.class,
            () -> journal.append(frame, state, this::read)).getMessage());
        assertEquals(Outcome.UNKNOWN, partitions.original(scope, grant.worker(), owner, ref).orElseThrow().outcome());
        assertThrows(IllegalStateException.class, journal::current);
        blocked("pending-duplicate", "QUERY_ORIGINAL_COMMIT", () -> reserve(owner, frame));
        decideAndRead(cmd("drain", 1, MOVE, "v1", 1), "QUERY_ORIGINAL_COMMIT");
        close();
        loseReply = false;
        open(kafka, log);
        trace.add("computeReply=lost mysql=UNKNOWN reopenedKafka=COMMITTED attempts=1");
      } else {
        owner = journal.append(frame, state, this::read);
      }
      assertEquals(Outcome.COMMITTED, partitions.original(scope, grant.worker(), owner, ref).orElseThrow().outcome());
      assertEquals(ref, owner.head());
      assertEquals(frame, journal.committed(ref));
      assertEquals(RuntimeCommit.Decision.RESTORE_COMMITTED, sender.scan(ref));
      trace.add("commit version=" + ref.partition().version().value() + " epoch=" + owner.ownerEpoch()
          + " sequence=" + ref.commitSeq() + " in=" + next + " outputs=" + outputs.size());
    }
  }

  private Result output(String name, String body) {
    var ref = id(name);
    bodies.put(ref, body);
    var target = new Target(binding.targetId(), binding.bindingVersion(), ref, digest(body));
    return new Result(node, binding.portId(), ref, new Revision("1"), 110000, null, List.of(target));
  }

  private Image image(RuntimeCheckpoint checkpoint) {
    var state = read(checkpoint.stateBytes(), Work.class);
    var anchor = checkpoint.delivery();
    assertNull(anchor.unresolved());
    assertEquals(checkpoint.at(), anchor.scanned());
    return new Image(checkpoint.at(), checkpoint.positions(), checkpoint.stateFormat(), checkpoint.proof().digest(),
        digest("single-source"), anchor.digest(), state.cells(), checkpoint.pendingActions(), Set.of(state.alarm()),
        Set.of(state.window()), !anchor.releaseThrough().equals(checkpoint.at()), false);
  }

  private Decision decideAndRead(Command command, String result) {
    var applied = runs.execute(actor, command);
    var stored = runs.lookup(actor, command).orElseThrow();
    assertEquals(applied, stored);
    assertEquals(result, stored.result());
    trace.add(command.operation() + " result=" + stored.result() + " revision=" + stored.state().revision()
        + " version=" + stored.state().plan().version().value());
    return stored;
  }

  private void blocked(String name, String expected, Runnable attempt) {
    int before = requests.size();
    assertEquals(expected, assertThrows(Refused.class, attempt::run).getMessage());
    assertEquals(before, requests.size());
    trace.add(name + " rejected=" + expected + " httpDelta=0");
  }

  private void execute(SchedulerKafka kafka, HttpServer peer) throws Exception {
    var computation = kafka.newLog();
    var receipts = kafka.newLog();
    var started = decideAndRead(cmd("start", 0, START, "v1", 1), "START");
    var old = new Session(started);
    var start = old.owner.head();
    binding = new Binding(start.partition(), node, id("out"), id("test-target"), new Revision("1"));
    endpoint = new DeliveryEndpoint.Http(new HttpTarget(new ResultDelivery.Target(binding.targetId(),
        binding.bindingVersion()), "http://127.0.0.1:" + peer.getAddress().getPort(), targetToken,
        Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1));
    var probe = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
        "http://127.0.0.1:" + peer.getAddress().getPort() + "/effects/unapproved"))
        .timeout(Duration.ofSeconds(5)).header("X-Gewu-Target-Id", binding.targetId().value()).GET().build();
    var local = java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build();
    assertEquals(403, local.send(probe, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
    assertTrue(requests.isEmpty());
    trace.add("target=loopback noBearer=403 effects=0");
    var events = Files.readAllLines(Path.of("../operator-examples/sustained-alarm/target/events.csv"));
    assertEquals(Files.readAllLines(Path.of("../operator-examples/sustained-alarm/package/events.csv")), events);
    assertEquals(3, events.size());
    var trigger = events.get(1).split(",");
    var end = events.get(2).split(",");
    assertEquals("TRIGGERED", trigger[0]);
    assertEquals("RECOVERED", end[0]);
    assertEquals(trigger[6], end[6]);
    episode = trigger[6];
    recovery = end[7];
    var cells = new ArrayList<>(old.grant.origin().cells());
    cells.set(0, new Cell(cells.get(0).key(), digest(events.get(1))));
    var work = new Work(cells, id(episode), id("W1"));
    var archive = Files.createTempDirectory(OUT, "checkpoint-").toAbsolutePath();
    content = new RuntimeArchive(archive, 1_048_576);
    origin = old.owner;
    old.open(kafka, computation);
    partitions.issue(scope, old.owner, new PartitionAuthority.Lease(first, deliveryLease,
        System.currentTimeMillis() + 120000, digest(write(binding))));
    RuntimeDelivery original;
    Decision rejected;
    Decision move;
    RuntimeCheckpoint base;
    try (old; var journal = DeliveryJournal.open(kafka.settings(), receipts, start, deliveryLease, old)) {
      var sender = old.sender(journal);
      old.append(kafka, computation, sender, work,
          List.of(output("alarm", events.get(1)), output("observation", "window-open")));
      original = sender.poll(binding, SEND).orElseThrow().attempt();
      assertEquals(1, sender.status(binding).unknown());
      assertTrue(sender.poll(binding, SEND).isEmpty());
      assertEquals(1, requests.size());
      assertEquals(original.attemptId().value(), requests.get(0).attempt());
      assertEquals(events.get(1), requests.get(0).body());

      var frozenFrame = old.committed(old.owner.head());
      var frozenState = old.state(old.owner.head());
      draining = true;
      blocked("old-before-move", "SOURCE_DRAINING", () -> sender.poll(binding, LOOKUP));
      var checkpoint = RuntimeCheckpoint.capture(old.owner, frozenFrame, frozenState, journal);
      var proof = checkpoint.retain(archive);
      base = RuntimeCheckpoint.load(archive, proof);
      frozen = new Cut(old.grant.worker(), old.owner, image(checkpoint), null);
      loaded = image(base);
      assertTrue(loaded.pendingDelivery());
      assertEquals(16, loaded.cells().size());

      rejected = decideAndRead(cmd("switch", 1, SWITCH, "v2", 2), "OLD_VERSION_OWNS_ALARM");
      assertEquals(started.state(), rejected.state());
      draining = false;
      assertEquals(old.owner, old.current());
      trace.add("after-refusal originalOwner=authorized epoch=" + old.owner.ownerEpoch());
      draining = true;
      move = decideAndRead(cmd("move", 1, MOVE, "v1", 1), "MOVE");
      assertEquals(loaded, move.state().grants().get(0).origin());
      assertEquals(List.of(loaded), move.sources());
      draining = false;
      blocked("old-after-move-send", "FENCED_WRITER", () -> sender.poll(binding, SEND));
      blocked("old-after-move-lookup", "FENCED_WRITER", () -> sender.poll(binding, LOOKUP));
      blocked("old-after-move-reserve", "FENCED_WRITER", () -> old.staleClaim(sender));
      assertNull(sender.reserved());
    }

    var next = new Session(move);
    assertEquals(2, next.owner.ownerEpoch());
    assertEquals(first, old.grant.worker());
    assertEquals(second, next.grant.worker());
    assertNotEquals(old.grant.permit(), next.grant.permit());
    deliveryLease = 32;
    content = new RuntimeArchive(archive, 1_048_576);
    bodies.clear();
    next.open(kafka, computation);
    partitions.issue(scope, next.owner, new PartitionAuthority.Lease(second, deliveryLease,
        System.currentTimeMillis() + 120000, digest(write(binding))));
    blocked("wrong-delivery-lease", "DELIVERY_LEASE_DENIED", () -> next.requireWriter(31));
    try (next; var journal = DeliveryJournal.open(kafka.settings(), receipts, start, deliveryLease, next, base.delivery())) {
      var recovered = RuntimeRecovery.restore(kafka.settings(), computation, base.proof(), base, journal, next);
      assertEquals(work, read(recovered.checkpoint().stateBytes(), Work.class));
      assertEquals(loaded.actions(), recovered.checkpoint().pendingActions());
      assertEquals(7L, recovered.checkpoint().pendingActions().get(0).generation());
      assertEquals(next.owner.nextPositions(), recovered.checkpoint().nextPositions());
      assertEquals(original, journal.item(original.effectId()).attempts().get(0).delivery());
      trace.add("recovered keys=16 timerGeneration=7 alarm=active window=W1 deliveryLease=32");

      var sender = next.sender(journal);
      assertEquals(1, sender.status(binding).unknown());
      assertTrue(sender.poll(binding, SEND).isEmpty());
      assertEquals(1, requests.size());
      var lookup = sender.poll(binding, LOOKUP).orElseThrow();
      assertEquals(original, lookup.attempt());
      assertEquals(DeliveryEndpoint.Finding.CONFIRMED, lookup.evidence().finding());
      assertEquals(1, journal.item(original.effectId()).attempts().size());
      assertEquals(1, sender.status(binding).confirmed());
      trace.add("original PUT=1 GET=1 sameEffect=true sameAttempt=true confirmed=1");

      next.append(kafka, computation, sender, work, List.of());
      // 从首代切点按 Kafka 已提交记录重建，核实第二代无输出帧仍推进输入且未丢失开启中的告警。
      var replay = RuntimeRecovery.restore(kafka.settings(), computation, base.proof(), base, journal, next);
      assertEquals(next.owner.head(), replay.checkpoint().at());
      assertEquals(Map.of("in", 2L), replay.checkpoint().positions());
      assertEquals(work, read(replay.checkpoint().stateBytes(), Work.class));
      assertEquals(loaded.actions(), replay.checkpoint().pendingActions());
      trace.add("replay from=1 through=2 in=2 alarm=active actions=unchanged");
      var pending = sender.poll(binding, SEND).orElseThrow().attempt();
      assertNotEquals(original.effectId(), pending.effectId());
      assertEquals(1, sender.status(binding).unknown());
      var before = journal.anchor();
      var stop = decideAndRead(cmd("revoke", 2, REVOKE, null, 0), "INTERRUPTED");
      blocked("revoked-send", "FENCED_WRITER", () -> sender.poll(binding, SEND));
      blocked("revoked-lookup", "FENCED_WRITER", () -> sender.poll(binding, LOOKUP));
      blocked("revoked-reserve", "FENCED_WRITER", () -> next.staleClaim(sender));
      assertNull(sender.reserved());
      assertEquals(before, journal.anchor());
      assertEquals(pending, journal.item(pending.effectId()).attempts().get(0).delivery());
      assertEquals(move.state().grants(), stop.state().grants());
      assertTrue(stop.state().interrupted());
      assertEquals(List.of("PUT", "GET", "PUT"), requests.stream().map(Request::method).toList());
      assertEquals("window-open", requests.get(2).body());
      assertEquals(pending.attemptId().value(), requests.get(2).attempt());
      assertFalse(requests.stream().anyMatch(r -> r.body().contains(recovery)));
      assertEquals(2, next.owner.head().commitSeq());
      assertEquals(List.of(SEND, LOOKUP, SEND), timings.stream().map(TargetDelivery.Timing::operation).toList());
      assertEquals(List.of(0, 1, 0), timings.stream().map(TargetDelivery.Timing::confirmed).toList());
      assertEquals(timings.get(0).attempts(), timings.get(1).attempts());
      for (var timing : timings) {
        assertFalse(timing.interrupted());
        assertEquals(binding, timing.binding());
        assertTrue(timing.elapsedNanos() > 0);
        trace.add("target=" + timing.binding().targetId().value() + " op=" + timing.operation()
            + " confirmed=" + timing.confirmed() + " elapsedNs=" + timing.elapsedNanos());
      }
      trace.add("revoke remainingUnknown=1 http=PUT/GET/PUT recoveryEvents=0");
      save("alarm-refusal", rejected, old, next);
      save("move-decision", move, old, next);
      save("interrupted-state", stop.state(), old, next);
      Files.write(OUT.resolve("joint.txt"), trace);
    }
  }

  /** 样本只来自控制库回读。运行身份均为夹具名，随机签发的许可只保留代次关联。 */
  private void save(String name, Object value, Session old, Session next) throws IOException {
    var raw = write(value);
    for (var grant : List.of(old.grant, next.grant)) {
      raw = raw.replace(grant.permit().value(), "masked-" + grant.epoch());
    }
    assertFalse(raw.contains(old.grant.permit().value()));
    assertFalse(raw.contains(next.grant.permit().value()));
    assertFalse(raw.contains(recovery));
    var mapper = JsonMapper.builder().build();
    if (value instanceof Decision) read(raw.getBytes(UTF_8), Decision.class);
    else read(raw.getBytes(UTF_8), State.class);
    Files.writeString(OUT.resolve(name + ".json"),
        mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(raw)) + "\n");
  }

  public static void main(String[] args) throws Exception {
    var probe = new WorkerTransferProbe();
    var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    peer.createContext("/effects/", probe::receive);
    peer.start();
    try (var pool = openPool(); var kafka = new SchedulerKafka()) {
      probe.runs = lifecycle(pool, probe);
      var sql = new SqlSessionTemplate(ControlPersistence.sessions(pool));
      probe.partitions = new PartitionAuthority(probe.runs, sql.getMapper(RunTransferMapper.class),
          java.time.Clock.systemUTC());
      kafka.start();
      probe.execute(kafka, peer);
    } finally {
      peer.stop(0);
    }
  }
}
