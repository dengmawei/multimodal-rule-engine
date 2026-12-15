package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.io.*;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 已登记只读维表服务。来源、鉴权与请求约束归宿主管理，算子只持有设备和修订参数。 */
public final class DeviceAreaProvider {
  private final String base;
  private final String credential;

  public DeviceAreaProvider(String origin, String credential) {
    var uri = URI.create(origin);
    String host = uri.getHost();
    if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
        || !Set.of("","/").contains(uri.getRawPath()) || !("https".equals(uri.getScheme())
            || ("http".equals(uri.getScheme()) && Set.of("localhost","127.0.0.1","[::1]").contains(host))))
      throw new IllegalArgumentException("ASYNC_PROVIDER_ORIGIN_INVALID");
    this.base = uri.getScheme() + "://" + uri.getRawAuthority();
    if (credential != null && !credential.matches("[A-Za-z0-9_./+=-]{1,2048}"))
      throw new IllegalArgumentException("ASYNC_PROVIDER_CREDENTIAL_INVALID");
    this.credential = credential;
  }

  PublicValue read(ResourceSnapshot binding, PublicValue parameters, Instant deadline, BooleanSupplier cancelled)
      throws IOException, InterruptedException {
    if (binding == null || !binding.resourceId().equals(StrictAsyncPlan.PROVIDER)
        || !(parameters instanceof PublicValue.ObjectValue values)
        || !Set.of("deviceId","dimensionRevision").equals(values.values().keySet())
        || !(values.values().get("deviceId") instanceof PublicValue.TextValue device)
        || !(values.values().get("dimensionRevision") instanceof PublicValue.TextValue revision)
        || !revision.equals(binding.description().values().get("dimensionRevision"))
        || !device.value().matches("[A-Za-z0-9_-]{1,96}") || !revision.value().matches("[A-Za-z0-9_-]{1,96}"))
      throw new IllegalArgumentException("ASYNC_RESOURCE_BINDING_MISMATCH");

    var connection = (HttpURLConnection) URI.create(base + "/areas/" + revision.value() + "/" + device.value())
        .toURL().openConnection(Proxy.NO_PROXY);
    try {
      int timeout = remaining(deadline,cancelled);
      connection.setConnectTimeout(timeout);
      connection.setReadTimeout(timeout);
      connection.setInstanceFollowRedirects(false);
      connection.setUseCaches(false);
      connection.setRequestProperty("Accept","application/json");
      if (credential != null) connection.setRequestProperty("Authorization","Bearer " + credential);
      if (connection.getResponseCode() != 200 || connection.getContentType() == null
          || !"application/json".equalsIgnoreCase(connection.getContentType().split(";",2)[0].trim())
          || connection.getContentLengthLong() > 8192)
        throw new IOException("ASYNC_PROVIDER_RESPONSE_INVALID");
      try (var in = connection.getInputStream(); var out = new ByteArrayOutputStream()) {
        var buffer = new byte[1024];
        while (true) {
          connection.setReadTimeout(remaining(deadline,cancelled));
          int count = in.read(buffer);
          if (count == -1) break;
          if (out.size() + count > 8192) throw new IOException("ASYNC_PROVIDER_RESPONSE_LIMIT");
          out.write(buffer,0,count);
        }
        remaining(deadline,cancelled);
        var row = WorkerPreparationCodec.read(out.toByteArray(),tools.jackson.databind.JsonNode.class);
        if (row == null || !row.isObject() || !Set.of("area").equals(row.propertyNames())
            || !row.get("area").isString() || row.get("area").stringValue().isBlank() || row.get("area").stringValue().length() > 256)
          throw new IOException("ASYNC_PROVIDER_RESPONSE_INVALID");
        return new PublicValue.ObjectValue(Map.of("area",new PublicValue.TextValue(row.get("area").stringValue())));
      }
    } finally { connection.disconnect(); }
  }

  private static int remaining(Instant deadline, BooleanSupplier cancelled) throws IOException, InterruptedException {
    if (cancelled.getAsBoolean()) throw new InterruptedException("ASYNC_ATTEMPT_CANCELLED");
    long millis = deadline.toEpochMilli() - System.currentTimeMillis();
    if (millis <= 0) throw new SocketTimeoutException("ASYNC_PROVIDER_TIMEOUT");
    return (int)Math.min(30_000,millis);
  }
}
