package io.gewu.platform.worker.client;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.AlarmDeliveryCall;
import io.gewu.platform.servicehttp.*;
import io.gewu.platform.worker.commit.RuntimeAccess;
import io.gewu.platform.worker.commit.SamplingCost;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/** 内网控制回调。绑定进程身份和原请求字节，传输失败不得切换实例重投或推断意向未登记。 */
public final class RuntimeControlClient implements RuntimeAccess.Control {
  public record Owner(Boundary head, long ownerEpoch, Identity permitId, Map<String, Long> nextPositions,
                      CodecRef stateFormat) {
    static Owner of(Authority owner) {
      if (owner.permitId() == null || owner.unresolved() != null) throw new SecurityException("FENCED_WRITER");
      var positions = new TreeMap<String, Long>();
      owner.nextPositions().forEach((id, next) -> positions.put(id.value(), next));
      return new Owner(owner.head(), owner.ownerEpoch(), owner.permitId(), positions, owner.stateFormat());
    }
  }
  public record Call(IdentityProof host, Receipt receipt, Owner owner, RuntimeCommit frame, Lookup proof,
                     Boundary candidate, Long epoch, PackageDigest bindings) {}
  public record Reply(PackageDigest requestDigest, Attempt attempt) {}

  private final IdentityProof host;
  private final Supplier<URI> service;
  private final Map<String, String> headers;
  private final Duration timeout;
  private final FeignJsonTransport transport;

  public RuntimeControlClient(IdentityProof host, Supplier<URI> service, String token, Duration timeout) {
    this.host = host;
    this.service = service;
    this.timeout = timeout;
    if (!token.matches("[A-Za-z0-9_-]{32,256}") || timeout.toMillis() < 100 || timeout.toMillis() > 60_000)
      throw new IllegalArgumentException("WORKER_CONTROL_CONFIGURATION_REQUIRED");
    headers = Map.of("Content-Type", "application/json", "Accept", "application/json",
        "X-Gewu-Worker-Control-Authorization", "Bearer " + token);
    transport = new FeignJsonTransport(timeout);
  }

  private Optional<Attempt> send(String operation, Receipt receipt, Authority owner, RuntimeCommit frame,
                                 Lookup proof, Boundary candidate, Long epoch, PackageDigest bindings) {
    if (!host.workerId().equals(receipt.workerId()) || !host.sessionId().equals(receipt.sessionId())
        || !Receipt.OPERATORS_PREPARED.equals(receipt.state()))
      throw new SecurityException("WORKER_SESSION_CHANGED");
    var call = new Call(host, receipt, Owner.of(owner), frame, proof, candidate, epoch, bindings);
    long started = System.nanoTime();
    try {
      return send(operation, WorkerPreparationCodec.write(call));
    } finally {
      SamplingCost.callback(operation, System.nanoTime() - started);
    }
  }

  @Override public void segment(io.gewu.platform.plan.SamplingChannel.Start start) {
    if (!host.equals(start.host())) throw new SecurityException("WORKER_SESSION_CHANGED");
    send("segment", WorkerPreparationCodec.write(start));
  }

  @Override public void event(io.gewu.platform.plan.EventChannel.Start start) {
    if (!host.equals(start.host())) throw new SecurityException("WORKER_SESSION_CHANGED");
    send("event", WorkerPreparationCodec.write(start));
  }

  @Override public void power(io.gewu.platform.plan.PowerChannel.Start start) {
    if (!host.equals(start.host())) throw new SecurityException("WORKER_SESSION_CHANGED");
    send("power", WorkerPreparationCodec.write(start));
  }

  @Override public void alarm(io.gewu.platform.plan.AlarmChannel.Start start) {
    if (!host.equals(start.host())) throw new SecurityException("WORKER_SESSION_CHANGED");
    send("alarm", WorkerPreparationCodec.write(start));
  }

  @Override public void meter(io.gewu.platform.plan.MeterChannel.Start start) {
    if (!host.equals(start.host())) throw new SecurityException("WORKER_SESSION_CHANGED");
    send("meter", WorkerPreparationCodec.write(start));
  }

  @Override public AlarmDeliveryCall.Reply alarmDelivery(AlarmDeliveryCall call) {
    if (!host.equals(call.host())) throw new SecurityException("WORKER_SESSION_CHANGED");
    var body = WorkerPreparationCodec.write(call);
    var bytes = exchange(call.operation(), body);
    var reply = WorkerPreparationCodec.read(bytes, AlarmDeliveryCall.Reply.class);
    if (reply == null || !Arrays.equals(bytes, WorkerPreparationCodec.write(reply).getBytes(UTF_8)))
      throw new IllegalStateException("ALARM_REPLY_MISMATCH");
    reply.require(call);
    return reply;
  }

  private Optional<Attempt> send(String operation, String body) {
    var reply = WorkerPreparationCodec.read(exchange(operation, body), Reply.class);
    if (reply == null || !PackageDigest.ofBytes(body.getBytes(UTF_8)).equals(reply.requestDigest())
        || reply.attempt() != null && !operation.equals("latest") && !operation.equals("original"))
      throw new IllegalStateException("RUNTIME_CONTROL_REPLY_MISMATCH");
    return Optional.ofNullable(reply.attempt());
  }

  private byte[] exchange(String operation, String body) {
    var bytes = body.getBytes(UTF_8);
    if (bytes.length > WorkerPreparationCodec.MAX_BYTES) throw new IllegalArgumentException("WORKER_REQUEST_LIMIT");

    var uri = ServiceEndpoint.checkedOrigin(service.get()).resolve("/internal/control/runtime/" + operation);
    FeignJsonTransport.Reply response;
    try {
      response = transport.send("POST", uri, headers, body, timeout, WorkerPreparationCodec.MAX_BYTES);
    } catch (IOException | InterruptedException failure) {
      if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new IllegalStateException("RUNTIME_CONTROL_RESULT_UNKNOWN", failure);
    }

    if (response.statusCode() == 403 || response.statusCode() == 401 || response.statusCode() == 409)
      throw new SecurityException("FENCED_WRITER");
    if (response.statusCode() != 200 || !response.headers().firstValue("Content-Type").orElse("")
        .split(";", 2)[0].trim().equalsIgnoreCase("application/json"))
      throw new IllegalStateException("RUNTIME_CONTROL_RESULT_UNKNOWN");
    return response.body();
  }

  @Override public void check(Receipt receipt, Authority owner) {
    send("check", receipt, owner, null, null, null, null, null);
  }
  @Override public void register(Receipt receipt, Authority owner, RuntimeCommit frame) {
    send("register", receipt, owner, frame, null, null, null, null);
  }
  @Override public void settle(Receipt receipt, Authority owner, Lookup proof) {
    send("settle", receipt, owner, null, proof, null, null, null);
  }
  @Override public Optional<Attempt> latest(Receipt receipt, Authority owner) {
    return send("latest", receipt, owner, null, null, null, null, null);
  }
  @Override public Optional<Attempt> original(Receipt receipt, Authority owner, Boundary candidate) {
    return send("original", receipt, owner, null, null, candidate, null, null);
  }
  /** 对应 PartitionAuthority.checkDelivery。runs.reserve 持运行行锁先查当前计算写权，再查交付租约。 */
  @Override public boolean deliveryChecksCurrent() { return true; }

  @Override public void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings) {
    send("delivery", receipt, owner, null, null, null, epoch, bindings);
  }
}
