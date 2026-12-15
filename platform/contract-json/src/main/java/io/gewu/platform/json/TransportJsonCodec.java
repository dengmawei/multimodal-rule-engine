package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import java.util.Set;

/** Strict DTO transport adapter. Not an HTTP handler and does not authenticate identities. */
public final class TransportJsonCodec {
  private static final Set<Class<?>> ROOTS =
      Set.of(
          InstallContracts.UploadRequest.class,
          InstallContracts.UploadAccepted.class,
          InstallContracts.OperationQuery.class,
          InstallContracts.OperationSnapshot.class,
          InstallContracts.InstallReport.class,
          PackageReference.class,
          PreviewContext.class,
          Diagnostic.class);

  public String write(Object dto) {
    if (dto == null || !ROOTS.contains(dto.getClass()))
      throw new WireException("", "unsupported transport root");
    return JsonSupport.write(RecordWire.write(dto));
  }

  public <T> T read(String json, Class<T> type) {
    if (!ROOTS.contains(type)) throw new WireException("", "unsupported transport root");
    var node = JsonSupport.parse(json);
    if (!node.isObject()) throw new WireException("", "object required");
    return type.cast(RecordWire.read(node, type, ""));
  }
}
