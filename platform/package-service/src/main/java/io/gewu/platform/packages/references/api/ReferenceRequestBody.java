package io.gewu.platform.packages.references.api;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.packages.admission.AdmissionException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

final class ReferenceRequestBody {
  private ReferenceRequestBody() {}

  static Map<String,String> strings(HttpServletRequest request,String... names) throws IOException {
    byte[] bytes=request.getInputStream().readNBytes(65_537);
    if (bytes.length>65_536) throw new AdmissionException("REQUEST_LIMIT",413);
    var fields=new LinkedHashMap<String,ValueType.FieldSpec>();
    for (String name : names) fields.put(name,new ValueType.FieldSpec(ValueType.Primitive.STRING,true));
    String json;
    try { json=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
    catch (CharacterCodingException invalid) { throw new AdmissionException("INVALID_REQUEST",400); }
    var value=(PublicValue.ObjectValue)new PublicValueJsonCodec().decode(json,new ValueType.ObjectType(fields));
    var result=new LinkedHashMap<String,String>();
    value.values().forEach((key,item) -> result.put(key,((PublicValue.TextValue)item).value()));
    return result;
  }
}
