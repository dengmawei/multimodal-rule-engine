package io.gewu.platform.packages.preview.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.security.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;

/** Pure bounded Schema query. Config is never persisted and no plugin entry is called. */
public final class PreviewConfigurationService {
  public record Request(String requestId, String sessionId, String pageInstanceId, String packageDigest,
      String editRevision, String contextRevision, String configJson) {
    public Request {
      new Identity(requestId);new Identity(sessionId);new Identity(pageInstanceId);new PackageDigest(packageDigest);
      new Revision(editRevision);new Revision(contextRevision);
      if(configJson==null||configJson.length()>65536||configJson.getBytes(StandardCharsets.UTF_8).length>65536)
        throw new AdmissionException("CONFIG_SIZE_LIMIT",413);
    }
    @Override public String toString(){return "ConfigurationCheck[requestId="+requestId+"]";}
  }
  public record Result(String requestId,String sessionId,String pageInstanceId,String packageDigest,
      String editRevision,String contextRevision,String configDigest,String profile,String status,
      String keyword,String instancePointer,String schemaPointer) {}
  private final PreviewGrantService grants;
  private final PreviewResourceReader reader;
  private final Clock clock;
  public PreviewConfigurationService(PreviewGrantService grants,PreviewResourceReader reader,Clock clock) {
    this.grants=Objects.requireNonNull(grants);this.reader=Objects.requireNonNull(reader);this.clock=Objects.requireNonNull(clock);
  }
  public Map<String,String> schema(TestIdentityRealm.Authentication auth, String space, String grantId) throws IOException {
    var grant = grants.queryGrant(auth, space, new Identity(grantId).value());
    if (!grant.resourceAccess().equals("READY")) throw new AdmissionException("PREVIEW_NOT_READY", 409);

    var scope = auth.require(space, Permission.READ, clock.instant());
    var json = reader.configurationSchema(scope, grantId,
        PreviewCredentials.hash(grant.resourceCredential()), clock.millis());
    return Map.of("sessionId", grant.sessionId(), "pageInstanceId", grant.pageInstanceId(),
        "packageDigest", grant.packageDigest(), "schemaJson", json);
  }

  public Result validate(TestIdentityRealm.Authentication auth,String space,String grantId,Request request) throws IOException {
    new Identity(grantId);
    var grant=grants.queryGrant(auth,space,grantId); // Rechecks both actors, scope and exact holder.
    if(!grant.sessionId().equals(request.sessionId())||!grant.pageInstanceId().equals(request.pageInstanceId())
        ||!grant.packageDigest().equals(request.packageDigest())) throw new AdmissionException("PREVIEW_BINDING_MISMATCH",409);
    if(!grant.resourceAccess().equals("READY")) throw new AdmissionException("PREVIEW_NOT_READY",409);
    var scope=auth.require(space,Permission.READ,clock.instant());
    var checked=reader.validateConfiguration(scope,grantId,PreviewCredentials.hash(grant.resourceCredential()),request.configJson(),clock.millis());
    var issue=checked.issues().isEmpty()?null:checked.issues().get(0);
    return new Result(request.requestId(),request.sessionId(),request.pageInstanceId(),request.packageDigest(),
        request.editRevision(),request.contextRevision(),PackageDigest.ofBytes(request.configJson().getBytes(StandardCharsets.UTF_8)).value(),
        checked.profile(),checked.status(),issue==null?"":issue.keyword(),issue==null?"":issue.instancePointer(),issue==null?"":issue.schemaPointer());
  }
}
