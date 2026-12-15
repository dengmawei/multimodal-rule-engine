package io.gewu.platform.control.client;

import io.gewu.platform.control.application.RunAuditProjector.Event;
import io.gewu.platform.control.application.RunAuditProjector.Target;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 已准入的索引以持久确认回执应答。同一身份的重复 PUT 由索引在原责任上结算。 */
public final class HttpRunAuditTarget implements Target {
  private static final String EVENT_HEADER="X-Gewu-Audit-Event-Id";
  private final URI origin;
  private final String bearer;
  private final Duration timeout;
  private final HttpClient client;

  public HttpRunAuditTarget(String origin, String token, Duration timeout) {
    try { this.origin=URI.create(origin); }
    catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("AUDIT_PROJECTION_ORIGIN_REQUIRED"); }
    boolean allowedTransport="https".equals(this.origin.getScheme())
        || "http".equals(this.origin.getScheme()) && "127.0.0.1".equals(this.origin.getHost());
    if (!allowedTransport || this.origin.getHost()==null || this.origin.getRawUserInfo()!=null
        || this.origin.getRawQuery()!=null || this.origin.getRawFragment()!=null
        || !Set.of("","/").contains(this.origin.getRawPath()))
      throw new IllegalArgumentException("AUDIT_PROJECTION_ORIGIN_REQUIRED");
    if (token==null || !token.matches("[A-Za-z0-9_-]{32,256}"))
      throw new IllegalArgumentException("AUDIT_PROJECTION_CREDENTIAL_REQUIRED");
    if (timeout.toMillis()<100 || timeout.toMillis()>10_000)
      throw new IllegalArgumentException("AUDIT_PROJECTION_TIMEOUT_RANGE");
    this.bearer="Bearer "+token;
    this.timeout=timeout;
    this.client=HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  @Override public boolean confirmDelivery(Event event) {
    String id=event.eventId();
    if (!id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) return false;
    var request=HttpRequest.newBuilder(origin.resolve("/audit-events/"+id)).timeout(timeout)
        .header("Authorization",bearer).header("Content-Type","application/json")
        .PUT(HttpRequest.BodyPublishers.ofString(ControlJson.write(event))).build();
    var response=client.sendAsync(request,ignored -> new BoundedBody(2048));
    try {
      var reply=response.get(timeout.toMillis(),TimeUnit.MILLISECONDS);
      return reply.statusCode()==204 && reply.body().length==0 && reply.headers().allValues(EVENT_HEADER).equals(List.of(id));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (ExecutionException | TimeoutException unavailable) {
      return false;
    } finally {
      if (!response.isDone()) response.cancel(true);
    }
  }
}
