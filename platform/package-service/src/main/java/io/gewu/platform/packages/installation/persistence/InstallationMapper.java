package io.gewu.platform.packages.installation.persistence;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.CancellationReceipt;
import io.gewu.platform.packages.installation.domain.Installation;
import io.gewu.platform.packages.installation.domain.InstallationAttempt;
import io.gewu.platform.packages.installation.domain.RevalidationReceipt;
import io.gewu.platform.packages.installation.domain.VersionDecision;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 算子包安装持久化接口。SQL 按业务表分文件，同一安装事务可协调多张表。 */
public interface InstallationMapper {
  record Listing(String digest, long catalogGeneration, String operatorType, int restricted, long recommended) {}
  record Recommendation(String operatorType, long decisionId) {}

  int recordDecision(@Param("s") Scope scope, @Param("d") VersionDecision decision);
  VersionDecision decision(@Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);
  String lockListing(@Param("s") Scope scope, @Param("row") Installation row);
  List<Listing> listings(@Param("s") Scope scope, @Param("digests") List<String> digests);
  List<Recommendation> recommendations(@Param("s") Scope scope);

  List<io.gewu.platform.packages.installation.domain.InstallationStore.CatalogRow> catalogEntries(
      @Param("s") Scope scope, @Param("after") String after, @Param("limit") int limit);

  List<io.gewu.platform.packages.installation.domain.InstallationStore.AttemptSummary> attempts(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("after") String after,
      @Param("limit") int limit);

  record CandidateKey(String tenantId, String orgId, String spaceId, String operationId, String reference) {}
  record CandidateMaterial(String tenantId, String orgId, String spaceId, String operationId, String state,
      String attemptId, String materialUseId, String profileDigest, String sdkDigest, String trustPolicyDigest) {
    CandidateKey attemptKey() { return new CandidateKey(tenantId, orgId, spaceId, operationId, attemptId); }
    CandidateKey cancellationKey() { return new CandidateKey(tenantId, orgId, spaceId, operationId, materialUseId); }
  }
  record CandidateAttempt(String operationId, String attemptId, String tenantId, String orgId, String spaceId, String phase) {
    CandidateKey key() { return new CandidateKey(tenantId, orgId, spaceId, operationId, attemptId); }
  }
  record CandidateWorkspace(String operationId, String attemptId, String tenantId, String orgId, String spaceId, String fingerprint) {
    CandidateKey key() { return new CandidateKey(tenantId, orgId, spaceId, operationId, attemptId); }
  }
  record CandidateCancellation(String operationId, String materialUseId, String tenantId, String orgId, String spaceId) {
    CandidateKey key() { return new CandidateKey(tenantId, orgId, spaceId, operationId, materialUseId); }
  }

  List<CandidateMaterial> candidatePage(@Param("host") String host, @Param("after") String after, @Param("limit") int limit);
  List<CandidateAttempt> candidateAttempts(@Param("rows") List<CandidateMaterial> rows);
  List<CandidateWorkspace> candidateWorkspaces(@Param("rows") List<CandidateMaterial> rows);
  List<CandidateCancellation> candidateCancellations(@Param("rows") List<CandidateMaterial> rows);

  String workspaceFingerprint(
      @Param("s") Scope scope, @Param("id") String operation, @Param("attempt") String attempt);

  int bindWorkspace(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("attempt") String attempt,
      @Param("host") String host,
      @Param("workspace") String workspace,
      @Param("fingerprint") String fingerprint);

  CancellationReceipt cancellation(
      @Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);

  CancellationReceipt lockCancellation(
      @Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);

  CancellationReceipt currentCancellation(
      @Param("s") Scope scope, @Param("id") String operation, @Param("use") String use);

  int insertCancellation(@Param("s") Scope scope, @Param("r") CancellationReceipt receipt);

  int entryPhase(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("attempt") String attempt,
      @Param("host") String host,
      @Param("prior") String prior,
      @Param("next") String next);

  RevalidationReceipt revalidation(
      @Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);

  RevalidationReceipt lockRevalidation(
      @Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);

  int insertRevalidation(@Param("s") Scope scope, @Param("r") RevalidationReceipt receipt);

  int reopen(
      @Param("s") Scope scope,
      @Param("r") RevalidationReceipt receipt,
      @Param("revision") long revision);

  int insertAttempt(
      @Param("a") Installation row,
      @Param("workspace") String workspace,
      @Param("directory") String directory);

  InstallationAttempt attempt(
      @Param("s") Scope scope, @Param("id") String operation, @Param("attempt") String attempt);

  int finishAttempt(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("attempt") String attempt,
      @Param("outcome") String outcome,
      @Param("report") String report,
      @Param("manifest") String manifest,
      @Param("inventory") String inventory,
      @Param("error") String error);

  int cleanAttempt(
      @Param("s") Scope scope, @Param("id") String operation, @Param("attempt") String attempt);

  record IndexHeader(
      String digest,
      String profileId,
      String profileDescription,
      String inventoryDigest,
      int entryCount) {}

  record ResourceRow(
      int ordinalNumber, String pathName, String pathDigest, long byteSize, String digest) {}

  int insertIndex(
      @Param("s") Scope scope, @Param("id") String operation, @Param("h") IndexHeader header);

  int insertResources(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("rows") List<ResourceRow> rows);

  IndexHeader index(@Param("s") Scope scope, @Param("id") String operation);

  int insertAttemptIndex(@Param("s") Scope scope, @Param("id") String operation,
      @Param("attempt") String attempt, @Param("h") IndexHeader header);

  IndexHeader attemptIndex(@Param("s") Scope scope, @Param("id") String operation,
      @Param("attempt") String attempt);

  boolean publishedAttemptExists(@Param("s") Scope scope, @Param("id") String operation,
      @Param("actor") String actor, @Param("h") IndexHeader header);

  default boolean catalogOwnerEvidence(Scope scope, String operation, String actor) {
    var header = index(scope, operation);
    return header != null && publishedAttemptExists(scope, operation, actor, header);
  }

  List<ResourceRow> resources(@Param("s") Scope scope, @Param("id") String operation);

  int bindPackage(
      @Param("s") Scope scope,
      @Param("packageId") String packageId,
      @Param("version") String version,
      @Param("digest") String digest,
      @Param("operation") String operation);

  PackageBinding packageBinding(
      @Param("s") Scope scope,
      @Param("packageId") String packageId,
      @Param("version") String version);

  record PackageBinding(String digest, String operationId) {}

  int insertCatalog(@Param("a") Installation row);

  Installation find(@Param("s") Scope scope, @Param("id") String operation);

  Installation lock(@Param("s") Scope scope, @Param("id") String operation);

  Installation catalog(@Param("s") Scope scope, @Param("digest") String digest);

  Installation lockCatalog(@Param("s") Scope scope, @Param("digest") String digest);

  int alias(
      @Param("s") Scope scope,
      @Param("actor") String actor,
      @Param("request") String request,
      @Param("source") String source,
      @Param("digest") String digest,
      @Param("operation") String operation);

  Alias findAlias(
      @Param("s") Scope scope, @Param("actor") String actor, @Param("request") String request);

  int claim(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("revision") long revision,
      @Param("host") String host,
      @Param("attempt") String attempt);

  int publish(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("revision") long revision,
      @Param("host") String host,
      @Param("attempt") String attempt,
      @Param("catalogUse") String catalogUse,
      @Param("report") String report,
      @Param("manifest") String manifest);

  record Alias(String sourceOperationId, String digest, String operationId) {}

  int reject(
      @Param("s") Scope scope,
      @Param("id") String operation,
      @Param("revision") long revision,
      @Param("host") String host,
      @Param("attempt") String attempt,
      @Param("report") String report,
      @Param("error") String error);
}
