package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.*;
import java.util.*;

/** 目标目录只授权声明的输出对象。组标识用于选目录，不能当作额外成员或实际点写权。 */
public final class OutputObjects {
  private OutputObjects() {}

  public static Set<Identity> allowed(ResourceSnapshot target) {
    var fields = target.description().values();
    var object = new Identity(((TextValue) fields.get("objectId")).value());
    if (!fields.containsKey("memberIds")) return Set.of(object);

    var values = ((ListValue) fields.get("memberIds")).values();
    if (values.isEmpty() || values.size() > 1000) throw new IllegalArgumentException("OUTPUT_MEMBERS_INVALID");
    var result = new LinkedHashSet<Identity>();
    for (var value : values) {
      if (!(value instanceof TextValue text) || !result.add(new Identity(text.value())))
        throw new IllegalArgumentException("OUTPUT_MEMBERS_INVALID");
    }
    return Collections.unmodifiableSet(result);
  }
}
