package io.gewu.platform.workbench.preview.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.workbench.preview.domain.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Management request snapshot only; revisions are echoed, not authoritative saved graph revisions. */
public record PreviewConfigCheck(String requestId,String pageInstanceId,String nodeId,String packageDigest,
    String editRevision,String contextRevision,String configJson) {
  public PreviewConfigCheck {
    new Identity(requestId);new Identity(pageInstanceId);new Identity(nodeId);new PackageDigest(packageDigest);
    new Revision(editRevision);new Revision(contextRevision);
    if(configJson==null||configJson.length()>65536||configJson.getBytes(StandardCharsets.UTF_8).length>65536)
      throw new PreviewException("CONFIG_SIZE_LIMIT",413);
  }
  public void requireBinding(PreviewSession session) {
    if(!pageInstanceId.equals(session.pageInstanceId())||!nodeId.equals(session.nodeId())||!packageDigest.equals(session.digest()))
      throw new PreviewException("PREVIEW_BINDING_MISMATCH",409);
  }
  public Map<String,String> packageRequest(PreviewSession session) {
    requireBinding(session);
    return Map.of("requestId",requestId,"sessionId",session.sessionId(),"pageInstanceId",pageInstanceId,
        "packageDigest",packageDigest,"editRevision",editRevision,"contextRevision",contextRevision,"configJson",configJson);
  }
  public String configDigest(){return PackageDigest.ofBytes(configJson.getBytes(StandardCharsets.UTF_8)).value();}
  @Override public String toString(){return "ConfigurationCheck[requestId="+requestId+"]";}
}
