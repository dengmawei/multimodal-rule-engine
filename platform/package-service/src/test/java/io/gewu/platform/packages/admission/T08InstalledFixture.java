package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.verifier.ProcessSupervisor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.*;

/** Uses actual admission, static validation and separate trusted entry JVM; never inserts AVAILABLE. */
final class T08InstalledFixture {
  static Installation install(ExternalEnvironment env,InstallationStore catalog,Scope scope,AuditActor actor,Path temp) throws Exception {
    return install(env,catalog,scope,actor,temp,PackageState.AVAILABLE);
  }
  static Installation install(ExternalEnvironment env,InstallationStore catalog,Scope scope,AuditActor actor,Path temp,PackageState expected) throws Exception {
    return install(env,catalog,scope,actor,temp,expected,T05PackageFixture.valid(UUID.randomUUID().toString()));
  }
  static Installation install(ExternalEnvironment env,InstallationStore catalog,Scope scope,AuditActor actor,Path temp,PackageState expected,byte[] bytes) throws Exception {
    var output=new ByteArrayOutputStream();
    try(var zip=new ZipOutputStream(output);var input=new ZipInputStream(new ByteArrayInputStream(bytes))){
      for(var entry=input.getNextEntry();entry!=null;entry=input.getNextEntry()){
        byte[] content=input.readAllBytes();
        if(entry.getName().equals("manifest.json"))content=new String(content,StandardCharsets.UTF_8)
            .replace("\"mode\":\"iframe\"","\"mode\":\"iframe\",\"previewContextProfile\":\"PACKAGE_PREVIEW_V1\"").getBytes(StandardCharsets.UTF_8);
        zip.putNextEntry(new ZipEntry(entry.getName()));zip.write(content);zip.closeEntry();
      }
    }
    return installArchive(env, catalog, scope, actor, temp, expected, output.toByteArray());
  }

  /** ???????????????????? manifest ?????? */
  static Installation installArchive(ExternalEnvironment env, InstallationStore catalog, Scope scope,
      AuditActor actor, Path temp, PackageState expected, byte[] archive) throws Exception {
    var auth=new TestIdentityRealm.Authentication(new TestIdentityRealm.Account(actor.actorId(),false,
        TestIdentityRealm.hash("t08-isolated-test"),Instant.now().plusSeconds(3600),Map.of(scope,Set.of(Permission.UPLOAD,Permission.READ,Permission.MANAGE))),null);
    var admission=new AdmissionService(env.store,env.objects,temp,Clock.systemUTC());
    var accepted=admission.begin(auth,new UploadRequest(new RequestIdentity(new Identity(scope.spaceId()),new Identity(actor.actorId()),"PACKAGE_UPLOAD",new Identity(UUID.randomUUID().toString())),null,null));
    admission.receive(auth,scope.spaceId(),accepted.operationId().value(),new ByteArrayInputStream(archive));
    var source=env.store.get(scope,accepted.operationId().value());
    var host=new HostWorkspace(Files.createDirectory(temp.resolve(UUID.randomUUID().toString())),"t08-test-host","t08-test-workspace");
    try(var coordinator=new InstallationCoordinator(catalog,env.store,env.objects,host,ValidationProfile.defaults(),
        (scope.spaceId()+" "+source.digest()).getBytes(StandardCharsets.UTF_8),new ProcessSupervisor(),"t08-test-service",Duration.ofSeconds(10),2)){
      var row=catalog.accept(scope,AuditActor.user(actor.actorId()),UUID.randomUUID().toString(),source.operationId(),new PackageDigest(source.digest()),coordinator.binding());
      long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
      while(System.nanoTime()<deadline){var progress=coordinator.advance(scope,row.operationId());if(progress.resourcesReleased()){
        assertEquals(expected,progress.row().state(),progress.row().reportJson());return progress.row();}Thread.sleep(25);}
      throw new AssertionError("actual T08 fixture installation did not finish");
    }
  }
}
