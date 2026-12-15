package io.gewu.platform.packages.preview.api;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.admission.AdmissionException;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.web.bind.annotation.ExceptionHandler;

abstract class PreviewHttpBoundary {
  static void headers(HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Referrer-Policy", "no-referrer");
    response.setHeader("X-Content-Type-Options", "nosniff");
  }
  static Map<String,String> body(HttpServletRequest request, String... fields) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(65537);
    if (bytes.length > 65536) throw new AdmissionException("REQUEST_LIMIT", 413);
    var declared = new LinkedHashMap<String,ValueType.FieldSpec>();
    for (String field : fields) declared.put(field, new ValueType.FieldSpec(ValueType.Primitive.STRING, true));
    String json;
    try {json=StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();}
    catch(java.nio.charset.CharacterCodingException invalid){throw new AdmissionException("INVALID_REQUEST",400);}
    var object = (PublicValue.ObjectValue) new PublicValueJsonCodec().decode(json, new ValueType.ObjectType(declared));
    var values = new LinkedHashMap<String,String>();
    object.values().forEach((key,value) -> values.put(key, ((PublicValue.TextValue)value).value()));
    return values;
  }
  @ExceptionHandler(Exception.class)
  public void failure(Exception error, HttpServletResponse response) throws IOException {
    if (response.isCommitted()) throw new IOException("RESPONSE_INTERRUPTED");
    int status = 503; String code = "PREVIEW_RESULT_UNKNOWN";
    if (error instanceof AdmissionException rejected) { status = rejected.status(); code = rejected.code(); }
    else if (error instanceof io.gewu.platform.packages.validation.ValidationFailure failed && failed.diagnostic().code().startsWith("CONFIG_")) {
      code=failed.diagnostic().code();status=code.equals("CONFIG_SIZE_LIMIT")?413:code.equals("CONFIG_JSON_INVALID")?400:503;
    }
    else if (error instanceof IllegalArgumentException || error instanceof WireException) { status = 400; code = "INVALID_REQUEST"; }
    headers(response); response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
    response.getWriter().write(new TransportJsonCodec().write(new Diagnostic(code, Diagnostic.Severity.ERROR,
        Diagnostic.Phase.CONTRACT, new Diagnostic.Location(null,null,null),
        "Preview request not completed; query original responsibility when outcome is unknown", null, status == 503, null)));
  }
}
