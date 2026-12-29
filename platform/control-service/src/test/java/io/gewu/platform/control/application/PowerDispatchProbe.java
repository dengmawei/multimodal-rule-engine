package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 显式运行 PowerKafkaIT 后复核其原始只读结果。另行验证目录授权和派发条件，不把历史回执当作新写权。 */
class PowerDispatchProbe {
  private static <T> T read(String type, Class<T> target) throws Exception {
    return WorkerPreparationCodec.read(Files.readAllBytes(
        Path.of("../worker-service/target/power-kafka-" + type + ".json")), target);
  }

  @Test void originalResultAndScopedApproval() throws Exception {
    var start = read("start", Start.class);
    var result = read("result", Result.class);
    var request = read("request", Reserve.class);
    var prepared = SamplingRuntimeWire.Prepared.event(read("origins", EventChannel.Prepared.class));
    assertEquals(prepared.receipt(), start.receipt());
    assertEquals(start.digest(), result.request());
    start.requireSource(request.command(), request.assets());
    var fields = SampleResultPolicy.parse("entityKey,eventTime,payload.confirmed,payload.full");
    var summary = PowerDispatch.summary(start, result, fields);
    assertEquals("COMMITTED", summary.calculation());
    assertEquals("NOT_DELIVERED", summary.delivery());
    assertEquals(start.requestId(), summary.requestId());
    assertEquals(4, summary.values().size());
    for (var value : summary.values()) {
      assertTrue(value.contains("confirmed"));
      assertFalse(value.contains("sampleId"));
    }
    assertThrows(Refused.class, () -> PowerDispatch.summary(start, new Result(result.request(),
        result.nextOffset(), result.stages(), List.of(result.lanes().get(0)), result.values(), result.late()), fields));

    var route = start.route();
    var scope = new Scope(new Identity(route.spaceId()), PowerPlan.RULE, new Identity(route.operationId()));
    var policy = new ManagedRunHost.Policy("tenant", "org", "plant", "service", "actor",
        scope.rules().value(), scope.run().value(), Long.MAX_VALUE, Set.of(Operation.START));
    var issuers = Map.of("D101", "issuer-1", "D102", "issuer-2");
    var approval = new PowerDispatch.Approval("tenant", "org", "service", "actor",
        route, issuers, start.marks(), Long.MAX_VALUE);
    assertThrows(Refused.class, () -> new PowerDispatch.Approval("tenant", "org", "service", "actor",
        route, Map.of("D101", "issuer-2"), start.marks(), Long.MAX_VALUE));
    var grants = new AtomicReference<>(new PowerDispatch.Approval[]{approval});
    var other = new AtomicReference<>(new SamplingChannel.Storage[0]);
    var dispatch = new PowerDispatch(grants::get, other::get);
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
      assertEquals(writer.origin(), image.head());
      origins.add(new Grant(new Slot(partition.stageId(), partition.partitionId()), start.host(),
          writer.epoch(), writer.permit(), image));
    }
    var state = new State(1, plan, null, origins, false);
    var id = new Identity(start.requestId());
    var receipt = prepared.receipt();
    assertEquals("CHANNEL_NOT_OBSERVED", assertThrows(RunStartException.class, () ->
        dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, false)).code());
    assertEquals(403, assertThrows(RunStartException.class, () -> dispatch.dispatch(scope, policy, id, ready,
        receipt, state, Long.MAX_VALUE, SampleResultPolicy.parse("payload.other"), true)).status());
    grants.set(new PowerDispatch.Approval[]{new PowerDispatch.Approval("tenant", "org", "service", "other",
        route, issuers, start.marks(), Long.MAX_VALUE)});
    assertThrows(SecurityException.class, () ->
        dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, true));
    grants.set(new PowerDispatch.Approval[]{approval});
    other.set(new SamplingChannel.Storage[]{new SamplingChannel.Storage(route.spaceId(), "other", route.planFingerprint(),
        route.clusterId(), route.sourceTopic(), 0, 0, route.journalTopic(), route.journalId(), 15000, null, 32, 16777216)});
    assertEquals("JOURNAL_BINDING_CONFLICT", assertThrows(Refused.class, () ->
        dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, true)).getMessage());
    other.set(new SamplingChannel.Storage[0]);
    var issued = dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, true);
    assertEquals(start.route(), issued.route());
    assertEquals(start.writers(), issued.writers());
    assertEquals(start.marks(), issued.marks());
    assertEquals(issued, dispatch.dispatch(scope, policy, id, ready, receipt, state, Long.MAX_VALUE, fields, false));
    assertThrows(Refused.class, () -> dispatch.dispatch(scope, policy, new Identity("another"), ready, receipt,
        state, Long.MAX_VALUE, fields, true));
    grants.set(new PowerDispatch.Approval[0]);
    assertEquals("POWER_CHANNEL_UNAVAILABLE", assertThrows(RunStartException.class,
        () -> dispatch.current(scope, policy)).code());
  }
}
