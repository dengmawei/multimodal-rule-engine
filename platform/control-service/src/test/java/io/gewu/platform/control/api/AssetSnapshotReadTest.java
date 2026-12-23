package io.gewu.platform.control.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import java.nio.file.*;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class AssetSnapshotReadTest {
  @Test void authorizedRoleSnapshotKeepsItsExactReferenceAndCannotCrossSpaces() throws Exception {
    var codec = new AssetBindingSnapshotJsonCodec();
    var ref = new SnapshotRef(new Identity("plant-a"), new Identity("G1"), new Revision("3"),
        new PackageDigest("sha256:8809b12ec6ae20dea0cd784b8dd4cfe8ebd3ecb0501a13481882e03143267597"));
    var scope = new ReadScope(ref.spaceId(), Set.of(ref.groupId()));
    var body = Files.readString(Path.of("../contract-json/src/test/resources/asset-snapshot/v2/snapshot-3.json"));
    var snapshot = codec.readAny(body, ref, scope);
    var assets = mock(AssetManagement.class);
    var authority = mock(HttpRunPreparationAuthority.class);
    var endpoint = new AssetController("plant-a", authority, assets);
    var access = new AssetManagement.Access(ref.spaceId(), false, Long.MAX_VALUE);
    var request = new MockHttpServletRequest();
    var bearer = "Bearer " + "a".repeat(32);
    request.addHeader("Authorization", bearer);
    when(authority.authorizeAssets(bearer, "plant-a")).thenReturn(access);
    when(assets.readAny(access, ref)).thenReturn(snapshot);

    assertThrows(SecurityException.class,
        () -> endpoint.snapshot("outside", "G1", "3", ref.contentDigest().value(), request));
    verifyNoInteractions(assets);
    var response = endpoint.snapshot("plant-a", "G1", "3", ref.contentDigest().value(), request);
    assertEquals(200, response.getStatusCode().value());
    assertEquals("no-store", response.getHeaders().getCacheControl());
    assertEquals(snapshot, codec.readAny(response.getBody().toString(), ref, scope));
    verify(assets).readAny(access, ref);
  }
}
