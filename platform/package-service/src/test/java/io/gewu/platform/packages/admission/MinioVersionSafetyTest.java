package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.packages.admission.storage.MinioObjectStore;
import io.minio.*;
import io.minio.messages.VersioningConfiguration;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/** 空版本不能在版本桶中被解释为“最新对象”；删除标记不证明受保护原版本已删除。 */
class MinioVersionSafetyTest {
  private final String key="space-"+"a".repeat(64)+"/00000000-0000-0000-0000-000000000001/00000000-0000-0000-0000-000000000002.zip";
  @Test void unknownOriginalVersionCannotDeleteOrReadLatestInVersionedBucket() throws Exception {
    for(var status:java.util.List.of(VersioningConfiguration.Status.ENABLED,VersioningConfiguration.Status.SUSPENDED)){
      var client=mock(MinioClient.class);
      when(client.getBucketVersioning(any(GetBucketVersioningArgs.class))).thenReturn(new VersioningConfiguration(status,null,null,null));
      var store=new MinioObjectStore(client,"gewu-it-packages","wp01-t02/");
      assertThrows(IOException.class,()->store.delete(key,null));assertThrows(IOException.class,()->store.open(key,null));
      verify(client,never()).removeObject(any(RemoveObjectArgs.class));verify(client,never()).statObject(any(StatObjectArgs.class));
    }
  }
  @Test void explicitVersionIsDeletedExactlyWithoutBucketPolicyGuessing() throws Exception {
    var client=mock(MinioClient.class);var store=new MinioObjectStore(client,"gewu-it-packages","wp01-t02/");
    store.delete(key,"known-version");var args=org.mockito.ArgumentCaptor.forClass(RemoveObjectArgs.class);verify(client).removeObject(args.capture());
    assertEquals("known-version",args.getValue().versionId());verify(client,never()).getBucketVersioning(any(GetBucketVersioningArgs.class));
  }
  @Test void unversionedPolicyAllowsExactHostOwnedKeyDeletionButPolicyFailureDoesNot() throws Exception {
    var client=mock(MinioClient.class);when(client.getBucketVersioning(any(GetBucketVersioningArgs.class))).thenReturn(new VersioningConfiguration());
    var store=new MinioObjectStore(client,"gewu-it-packages","wp01-t02/");store.delete(key,null);verify(client).removeObject(any(RemoveObjectArgs.class));
    reset(client);when(client.getBucketVersioning(any(GetBucketVersioningArgs.class))).thenThrow(new IllegalStateException("private details"));
    var error=assertThrows(IOException.class,()->store.delete(key,null));assertFalse(error.getMessage().contains("private"));verify(client,never()).removeObject(any(RemoveObjectArgs.class));
  }
}
