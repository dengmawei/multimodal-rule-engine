package io.gewu.platform.control.api;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.asset.AssetDirectory.Inherited;
import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.asset.PointProduction;
import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.AssetModel.*;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AssetModelControllerTest {
  private final HttpRunPreparationAuthority authority = mock(HttpRunPreparationAuthority.class);
  private final AssetManagement service = mock(AssetManagement.class);
  private final String token = "Bearer " + "a".repeat(36);
  private final String base = "/api/control/spaces/plant/assets/";
  private final Access reader = new Access(new Identity("plant"), false, Long.MAX_VALUE);
  private final Access writer = new Access(new Identity("plant"), true, Long.MAX_VALUE);

  @Test void pointPreviewRequiresWriteAndNeverReserves() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(new AssetController("plant", authority, service)).build();
    var points = mock(PointProduction.class);
    when(service.production()).thenReturn(points);
    when(authority.authorizeAssets(token, "plant")).thenReturn(reader, writer, reader);
    when(points.preview(eq(writer), any())).thenReturn(new PointProduction.Check("8", List.of("UNBOUND_INPUT"),
        List.of(), List.of()));
    var body = """
        {"graphId":"dp","graphRevision":"3","directoryRevision":"8","writes":[{
          "point":{"assetId":"P1","businessPointId":"dp"},"pointCode":"dp","type":"FLOAT64","unit":"MPa",
          "create":true,"nodeId":"result","field":"value","bindingRevision":"1",
          "inputs":[{"point":{"assetId":"P1","businessPointId":"in"},"kind":"TRIGGER","role":"inlet"}]}]}
        """;
    mvc.perform(post(base + "point-preflight").header("Authorization", token)
        .contentType("application/json").content(body)).andExpect(status().isForbidden());
    mvc.perform(post(base + "point-preflight").header("Authorization", token)
        .contentType("application/json").content(body)).andExpect(status().isOk())
        .andExpect(jsonPath("$.issues[0]").value("UNBOUND_INPUT")).andExpect(header().string("Cache-Control","no-store"));
    var key = new PointProduction.Key("P1", "dp");
    when(points.detail(reader, key)).thenReturn(new PointProduction.Detail("plant", key, "8", "BOUND",
        List.of(), List.of(), true, "1", null));
    mvc.perform(get(base + "instances/P1/points/dp/dependencies").header("Authorization", token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.restricted").value(true));
    when(authority.authorizeAssets(token, "plant")).thenReturn(writer);
    when(points.previewChange(eq(writer), any())).thenReturn(new PointProduction.Check("8",
        List.of("POINT_PRODUCER_CONFLICT"), List.of(), List.of()));
    mvc.perform(post(base + "point-preflight").queryParam("previousRequest", "old")
        .header("Authorization", token).contentType("application/json").content(body))
        .andExpect(status().isOk()).andExpect(jsonPath("$.issues[0]").value("POINT_PRODUCER_CONFLICT"));
    verify(points).previewChange(eq(writer), argThat(change -> change.previousRequest().equals("old")));
    verify(points).preview(eq(writer), any());
    verify(points).detail(reader, key);
    verifyNoMoreInteractions(points);
  }

  @Test void mixedPointIntentOnlyReachesPreview() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(new AssetController("plant", authority, service)).build();
    var points = mock(PointProduction.class);
    when(service.production()).thenReturn(points);
    when(authority.authorizeAssets(token, "plant")).thenReturn(writer);
    when(points.preview(eq(writer), any())).thenReturn(new PointProduction.Check("12", List.of(), List.of(), List.of()));
    try (var sample = getClass().getResourceAsStream("/point-binding/preflight.json")) {
      mvc.perform(post(base + "point-preflight").header("Authorization", token)
          .contentType("application/json").content(sample.readAllBytes()))
          .andExpect(status().isOk()).andExpect(jsonPath("$.issues").isEmpty());
    }
    verify(points).preview(eq(writer), argThat(plan -> plan.writes().size() == 2
        && !plan.writes().get(0).create() && plan.writes().get(0).unit().equals("个")
        && plan.writes().get(1).create() && plan.writes().get(1).point().businessPointId().equals("P002.dp")));
    verifyNoMoreInteractions(points);
  }

  @Test void canvasCannotSubmitAPublicationDecision() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(new AssetController("plant", authority, service)).build();
    when(authority.authorizeAssets(token, "plant")).thenReturn(writer);
    mvc.perform(post(base + "point-preflight").header("Authorization", token)
        .contentType("application/json").content("""
            {"graphId":"dp","graphRevision":"3","directoryRevision":"8","writes":[],
             "requestId":"publish-7","decision":"COMMITTED"}
            """)).andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }

  @Test
  void previewAndApplyAuthorizeSeparatelyAndPreserveStringRevisions() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(new AssetController("plant", authority, service)).build();
    var request = new Upgrade("P061", "3", "2", List.of(new Inherited("pump.speed", "P061.speed")));
    var result = new UpgradeResult("P061", "4", "1", "2", List.of("P061.speed"),
        List.of("P061.inlet"), List.of("ratedPower"), List.of("U01"));
    when(authority.authorizeAssets(token, "plant")).thenReturn(reader, reader, writer);
    when(service.upgrade(reader, request, false)).thenReturn(result);
    when(service.upgrade(writer, request, true)).thenThrow(new IllegalArgumentException("ASSET_REVISION_CONFLICT"));
    var body = """
        {"id":"P061","expectedRevision":"3","templateRevision":"2",
         "points":[{"templatePointId":"pump.speed","businessPointId":"P061.speed"}]}
        """;

    mvc.perform(post(base + "upgrades/preview").header("Authorization", token)
        .contentType("application/json").content(body)).andExpect(status().isOk())
        .andExpect(jsonPath("$.revision").value("4")).andExpect(jsonPath("$.retainedBindings[0]").value("P061.inlet"))
        .andExpect(header().string("Cache-Control", "no-store"));
    mvc.perform(post(base + "upgrades/apply").header("Authorization", token)
        .contentType("application/json").content(body)).andExpect(status().isForbidden());
    mvc.perform(post(base + "upgrades/apply").header("Authorization", token)
        .contentType("application/json").content(body)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("ASSET_REVISION_CONFLICT"));
    verify(service, never()).upgrade(reader, request, true);
  }

  @Test
  void invalidShapesAndCrossSpaceRequestsCannotReachTheDirectory() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(new AssetController("plant", authority, service)).build();
    when(authority.authorizeAssets(token, "plant")).thenReturn(writer);
    mvc.perform(get("/api/control/spaces/other/assets/instances/P061/parts")
        .header("Authorization", token)).andExpect(status().isForbidden());
    mvc.perform(post(base + "relations/apply").header("Authorization", token)
        .contentType("application/json").content("""
            {"expectedRevision":"4","kind":"PART","parent":"P061","role":"motor","target":"M1","active":"true"}
            """)).andExpect(status().isBadRequest());
    mvc.perform(post(base + "attributes").header("Authorization", token)
        .contentType("application/json").content("""
            {"id":"P061","expectedRevision":"4","attributes":{"ratedPower":75}}
            """)).andExpect(status().isBadRequest());
    mvc.perform(post(base + "bindings/preflight").header("Authorization", token)
        .contentType("application/json").content("""
            {"rows":[{"deviceId":"D061","fieldPath":"forged"}]}
            """)).andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }
}
