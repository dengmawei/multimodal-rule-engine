package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.PublicValueCodec;
import java.io.*;
import java.util.Arrays;

/** 宿主维护完整分区快照的规范字节。包内各业务状态仍由原包逐项校验。 */
public final class SamplingFrameCodec implements PublicValueCodec {
  private static final String SCHEMA = "sampling-frame-v2.schema.json";

  static CodecRef format(String sdk) throws IOException {
    try (var file = SamplingFrameCodec.class.getResourceAsStream("/" + SCHEMA)) {
      if (file == null) throw new IOException("GRAPH_SCHEMA_REQUIRED");
      return new CodecRef(new PackageDigest(sdk), new Manifest.Codec("sampling-frame", "PUBLIC_VALUE_CODEC_V1",
          SamplingFrameCodec.class.getName(), "2", new PackagePath(SCHEMA)), PackageDigest.ofBytes(file.readAllBytes()));
    }
  }

  static byte[] write(SamplingFrame.Snapshot snapshot) {
    return WorkerPreparationCodec.write(snapshot).getBytes(UTF_8);
  }

  static SamplingFrame.Snapshot read(byte[] bytes) {
    var image = WorkerPreparationCodec.read(bytes, SamplingFrame.Snapshot.class);
    if (image == null || !Arrays.equals(bytes, write(image))) throw new IllegalArgumentException("GRAPH_STATE_CONFLICT");
    return image;
  }

  @Override public byte[] encode(PublicValue value) {
    if (!(value instanceof PublicValue.BytesValue bytes)) throw new IllegalArgumentException("GRAPH_STATE_REQUIRED");
    return write(read(bytes.value()));
  }

  @Override public PublicValue decode(byte[] encoded) { return new PublicValue.BytesValue(write(read(encoded))); }
}
