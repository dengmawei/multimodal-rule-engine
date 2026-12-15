package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.sdk.StateDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 受控 VALUE 适配保持状态契约、业务键与权威前驱分开。 */
public final class SampleState {
  private SampleState() {}
  private static final PublicValueJsonCodec CODEC=new PublicValueJsonCodec();
  public static final Identity CODEC_ID=new Identity("public-value-json");

  public record Image(String keyDomain,String keyDigest,int previousPosition,long unitSequence,Map<String,String> values) {
    public Image {
      new Identity(keyDomain);
      new PackageDigest(keyDigest);
      values=Collections.unmodifiableMap(new TreeMap<>(values));
      if (previousPosition<0 || previousPosition>=256 || unitSequence<1 || unitSequence>256 || values.size()>16
          || values.values().stream().mapToLong(value -> value.getBytes(StandardCharsets.UTF_8).length).sum()>16384)
        throw new IllegalArgumentException("SAMPLE_STATE_IMAGE_LIMIT");
      values.keySet().forEach(Identity::new);
    }

    public String digest() {
      var parts=new ArrayList<>(List.of("sample-state-image-v1",keyDomain,keyDigest,Integer.toString(previousPosition),
          Long.toString(unitSequence)));
      values.forEach((name,value) -> parts.add(name+":"+SampleRound.hash(value)));
      return SampleRound.hash(String.join("\n",parts));
    }

    public boolean sameBasis(Image other) {
      return other!=null && keyDomain.equals(other.keyDomain) && keyDigest.equals(other.keyDigest)
          && previousPosition==other.previousPosition && unitSequence==other.unitSequence;
    }

    public Image withValues(Map<String,String> updated) { return new Image(keyDomain,keyDigest,previousPosition,unitSequence,updated); }
  }

  public static String key(String domain,PublicValue entityKey) {
    new Identity(domain);
    if (!(entityKey instanceof PublicValue.TextValue text) || text.value().isBlank()
        || text.value().getBytes(StandardCharsets.UTF_8).length>512) throw new IllegalArgumentException("SAMPLE_DEVICE_KEY_INVALID");
    return SampleRound.hash(String.join("\n","sample-text-key-v1",domain,SampleRound.hash(text.value())));
  }

  public static void requireDescriptor(StateDescriptor descriptor) {
    if (descriptor.kind()!=StateDescriptor.Kind.VALUE || descriptor.namespaceSchema()!=null
        || descriptor.cleanupPolicy().expiry()!=StateDescriptor.Expiry.NONE || !CODEC_ID.equals(descriptor.codecId())
        || !"1".equals(descriptor.stateFormatVersion().value()))
      throw new IllegalArgumentException("SAMPLE_STATE_DESCRIPTOR_UNSUPPORTED");
  }

  public static String encode(StateDescriptor descriptor,PublicValue value) {
    requireDescriptor(descriptor);
    String encoded=CODEC.encode(value,descriptor.valueSchema());
    if (encoded.getBytes(StandardCharsets.UTF_8).length>Math.min(16384L,descriptor.resourceLimit().maximumBytes()))
      throw new IllegalArgumentException("SAMPLE_STATE_VALUE_LIMIT");
    return encoded;
  }

  public static PublicValue decode(StateDescriptor descriptor,String encoded) {
    requireDescriptor(descriptor);
    var value=CODEC.decode(encoded,descriptor.valueSchema());
    if (!encode(descriptor,value).equals(encoded)) throw new IllegalArgumentException("SAMPLE_STATE_VALUE_NOT_CANONICAL");
    return value;
  }

  public static void requireValues(Map<String,StateDescriptor> declarations,Image image) {
    image.values().forEach((name,encoded) -> {
      var descriptor=declarations.get(name);
      if (descriptor==null) throw new IllegalArgumentException("SAMPLE_STATE_UNDECLARED");
      decode(descriptor,encoded);
    });
  }
}
