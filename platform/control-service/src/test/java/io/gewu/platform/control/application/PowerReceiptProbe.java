package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 分模块复核隔离 Kafka 已查回的实际计算头、责任和独立回执，不把测试许可复用为新的控制确认。 */
class PowerReceiptProbe {
  private static <T> T read(String type, Class<T> target) throws Exception {
    return WorkerPreparationCodec.read(Files.readAllBytes(
        Path.of("../worker-service/target/power-http-" + type + ".json")), target);
  }

  @Test void verifyOriginalEffectsAndRejectUnprovenChanges() throws Exception {
    var start = read("start", Start.class);
    var initial = read("unknown", Result.class);
    var result = read("result", Result.class);
    var committed = Set.copyOf(Arrays.asList(read("committed", RuntimeCommit.Boundary[].class)));
    assertEquals(108, committed.size());
    var fields = SampleResultPolicy.parse("entityKey,eventTime,quality,payload.confirmed,payload.full,payload.missingMillis");
    var lost = PowerDispatch.summary(start, initial, fields, committed::contains);
    assertEquals("COMMITTED", lost.calculation());
    assertEquals("UNKNOWN", lost.delivery());
    assertEquals(List.of("UNKNOWN", "PENDING", "PENDING", "PENDING"),
        lost.effects().stream().map(PowerDispatch.Effect::status).toList());
    var confirmed = PowerDispatch.summary(start, result, fields, committed::contains);
    var pending = PowerDispatch.summary(start, read("pending", Result.class), fields, committed::contains);
    assertEquals("PENDING", pending.delivery());
    assertEquals(1, pending.effects().stream().filter(e -> "ACKNOWLEDGED".equals(e.status())).count());
    assertEquals("COMMITTED", confirmed.calculation());
    assertEquals("DELIVERED", confirmed.delivery());
    assertEquals(lost.values(), confirmed.values());
    assertEquals(4, confirmed.effects().stream().map(PowerDispatch.Effect::effectId).distinct().count());
    assertTrue(confirmed.effects().stream().allMatch(e -> "ACKNOWLEDGED".equals(e.status())));
    assertEquals(lost.effects().get(0).effectId(), confirmed.effects().get(0).effectId());
    assertThrows(Refused.class, () -> PowerDispatch.summary(start, result, fields, ignored -> false));

    var swapped = new ArrayList<>(result.settlements());
    var first = swapped.get(0);
    swapped.set(0, new Settlement(first.frame(), swapped.get(1).attempt()));
    assertThrows(Refused.class, () -> PowerDispatch.summary(start, new Result(result.request(), result.nextOffset(),
        result.stages(), result.lanes(), result.values(), result.late(), swapped), fields, committed::contains));
    var duplicate = new ArrayList<>(result.values());
    duplicate.set(1, duplicate.get(0));
    assertThrows(Refused.class, () -> PowerDispatch.summary(start, new Result(result.request(), result.nextOffset(),
        result.stages(), result.lanes(), duplicate, result.late(), result.settlements()), fields, committed::contains));
  }

  @Test void missingCoverageIsDeliveredWithOriginalQuality() throws Exception {
    var start = read("sparse-start", Start.class);
    var result = read("sparse-result", Result.class);
    var committed = Set.copyOf(Arrays.asList(read("sparse-committed", RuntimeCommit.Boundary[].class)));
    assertEquals(20, committed.size());
    var fields = SampleResultPolicy.parse("entityKey,eventTime,quality,payload.confirmed,payload.full,payload.missingMillis");
    var confirmed = PowerDispatch.summary(start, result, fields, committed::contains);
    assertEquals("DELIVERED", confirmed.delivery());
    assertEquals(4, confirmed.values().size());
    var json = new tools.jackson.databind.json.JsonMapper();
    for (var value : confirmed.values()) {
      var event = json.readTree(value).required("value");
      assertEquals("UNKNOWN", event.at("/quality/flags/0").stringValue());
      var payload = event.at("/payload/data/values");
      assertEquals("45000", payload.at("/missingMillis/data/value").stringValue());
      assertEquals("0.250000", payload.at("/confirmed/data/value").stringValue());
      assertEquals("null", payload.at("/full/kind").stringValue());
    }
  }

  @Test void batchReadUsesOnlyOriginalCommittedFrames() throws Exception {
    var start = read("start", Start.class);
    var result = read("result", Result.class);
    var committed = Set.copyOf(Arrays.asList(read("committed", RuntimeCommit.Boundary[].class)));
    var refs = PowerSettlement.frames(result);
    assertTrue(committed.containsAll(refs));
    assertEquals(4, refs.size());
    var route = start.route();
    var scope = new Scope(new Identity(route.spaceId()), PowerPlan.RULE, new Identity(route.operationId()));
    var writer = start.writers().get(1).authority();
    var mapper = mock(RunTransferMapper.class);
    var runs = mock(ManagedRunLifecycle.class);
    when(runs.withCurrent(eq(scope), eq(start.host()), eq(writer), any()))
        .thenAnswer(call -> call.getArgument(3, java.util.function.Supplier.class).get());
    var authority = new PartitionAuthority(runs, mapper, java.time.Clock.systemUTC());
    var rows = new ArrayList<String>();
    var codec = new RuntimeJsonCodec();
    for (var proof : result.settlements()) {
      var frame = codec.read(proof.frame(), RuntimeCommit.class);
      var input = frame.inputs().get(0);
      rows.add(ControlJson.write(new PartitionAuthority.Attempt(frame.predecessor(), codec.reference(frame),
          Map.of("input", input.position()), Map.of("input", input.nextPosition()), RuntimeCommit.Outcome.COMMITTED)));
    }
    var digests = refs.stream().map(r -> r.frameDigest().value()).toList();
    when(mapper.originals(anyString(), eq(digests))).thenReturn(rows);
    assertEquals(refs, authority.committed(scope, start.host(), writer, refs));
    verify(mapper).originals(anyString(), eq(digests));
    verifyNoMoreInteractions(mapper);
    rows.remove(0);
    assertThrows(Refused.class, () -> authority.committed(scope, start.host(), writer, refs));
    assertThrows(Refused.class, () -> authority.committed(scope, start.host(),
        start.writers().get(0).authority(), refs));
  }

  @Test void approvalRequiresMatchingOriginalAndSingleLease() throws Exception {
    var start = read("start", Start.class);
    var request = read("request", Reserve.class);
    var prepared = SamplingRuntimeWire.Prepared.event(read("origins", EventChannel.Prepared.class));
    var route = start.route();
    var scope = new Scope(new Identity(route.spaceId()), PowerPlan.RULE, new Identity(route.operationId()));
    var policy = new ManagedRunHost.Policy("tenant", "org", "plant", "service", "actor",
        scope.rules().value(), scope.run().value(), Long.MAX_VALUE, Set.of(Operation.START));
    var issuers = Map.of("D101", "issuer-1", "D102", "issuer-2");
    var approval = new PowerDispatch.Approval("tenant", "org", "service", "actor",
        route, issuers, start.marks(), Long.MAX_VALUE, start.delivery());
    var grants = new AtomicReference<>(new PowerDispatch.Approval[]{approval});
    var partitions = mock(PartitionAuthority.class);
    var dispatch = new PowerDispatch(grants::get, () -> new SamplingChannel.Storage[0], partitions);
    var worker = new PointAdmission.Host(start.host(), request.target().capabilities(), 1);
    var ready = new SamplingLifecycle.Ready(null, request.command(), worker,
        new SamplingProtection.Inputs(request.assets(), new SamplingAdmission(request.proofs())), Long.MAX_VALUE);
    var compiled = request.compile(worker.capabilities());
    var plan = Plan.freeze(scope, request.version(), compiled, new PackageDigest(start.host().sdkDigest()),
        request.format(), List.of());
    var origins = new ArrayList<Grant>();
    for (var writer : start.writers()) {
      var partition = writer.origin().partition();
      var image = prepared.origins().get(writer.index()).initial();
      origins.add(new Grant(new Slot(partition.stageId(), partition.partitionId()), start.host(),
          writer.epoch(), writer.permit(), image));
    }
    var state = new State(1, plan, null, origins, false);
    var id = new Identity(start.requestId());
    var receipt = prepared.receipt();
    var fields = SampleResultPolicy.parse("payload.confirmed");
    var wrong = new Delivery("graph", "2", start.delivery().target(), start.delivery().endpointDigest());
    for (var denied : Arrays.asList(null, wrong)) {
      grants.set(new PowerDispatch.Approval[]{new PowerDispatch.Approval("tenant", "org", "service", "actor",
          route, issuers, start.marks(), Long.MAX_VALUE, denied)});
      assertThrows(SecurityException.class, () ->
          dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, true));
    }
    verifyNoInteractions(partitions);
    grants.set(new PowerDispatch.Approval[]{approval});
    var issued = dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, true);
    assertEquals(start.delivery(), issued.delivery());
    assertEquals(start.writers(), issued.writers());
    for (boolean execute : List.of(false, true))
      assertEquals(issued, dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, execute));
    var writer = issued.writers().get(1);
    verify(partitions).issue(scope, writer.authority(), new PartitionAuthority.Lease(issued.host(),
        writer.deliveryEpoch(), issued.until(), issued.digest()));
    verifyNoMoreInteractions(partitions);
    dispatch.requireCallback(scope, writer.authority(), null, 1L, issued.digest());
    assertThrows(SecurityException.class, () ->
        dispatch.requireCallback(scope, writer.authority(), null, 2L, issued.digest()));
    assertThrows(SecurityException.class, () ->
        dispatch.requireCallback(scope, issued.writers().get(0).authority(), null, 1L, issued.digest()));
    assertThrows(SecurityException.class, () ->
        dispatch.requireCallback(scope, writer.authority(), null, 1L, request.fingerprint()));
    grants.set(new PowerDispatch.Approval[0]);
    assertThrows(io.gewu.platform.control.domain.RunStartException.class, () -> dispatch.current(scope, policy));
  }
}
