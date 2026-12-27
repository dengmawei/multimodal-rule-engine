package io.gewu.platform.control.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.asset.MeteringDirectory;
import io.gewu.platform.asset.MeteringResources.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.json.WireException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MeteringHttpTest {
  private final String token = "Bearer " + "a".repeat(40);
  private final String base = "/api/control/spaces/plant/assets/metering/ASSET/A";
  private final Identity space = new Identity("plant");
  private final Location target = new Location(LocationKind.ASSET, new Identity("A"));
  private final AssetManagement.Access writer = new AssetManagement.Access(space, true, Long.MAX_VALUE);
  private final AssetManagement.Access reader = new AssetManagement.Access(space, false, Long.MAX_VALUE);
  private final HttpRunPreparationAuthority auth = mock(HttpRunPreparationAuthority.class);
  private final AssetManagement assets = mock(AssetManagement.class);
  private final MeteringDirectory service = mock(MeteringDirectory.class);
  private final MockMvc mvc;

  MeteringHttpTest() {
    when(assets.metering()).thenReturn(service);
    var controller = new AssetController("plant", auth, assets);
    controller.expiryWarning("P7D");
    mvc = MockMvcBuilders.standaloneSetup(controller).build();
  }

  @Test void accessIsCheckedForEveryActionBeforeParsing() throws Exception {
    when(auth.authorizeAssets(token, "plant")).thenReturn(reader,
        new AssetManagement.Access(space, true, 0), new AssetManagement.Access(new Identity("other"), true, Long.MAX_VALUE));
    mvc.perform(get(base)).andExpect(status().isUnauthorized())
        .andExpect(content().string("{\"code\":\"ACCESS_DENIED\"}"));
    for (String path : List.of("/publish", "/default", "/default")) {
      mvc.perform(post(base + path).header("Authorization", token).contentType("application/json").content("!"))
          .andExpect(status().isForbidden()).andExpect(content().string("{\"code\":\"ACCESS_DENIED\"}"))
          .andExpect(header().string("Cache-Control", "no-store"));
    }
    verify(auth, times(3)).authorizeAssets(token, "plant");
    verifyNoInteractions(service);
  }

  @Test void noClientAuthorityOrGuessedVersion() throws Exception {
    when(auth.authorizeAssets(token, "plant")).thenReturn(writer);
    String ref = """
        {"spaceId":"plant","resourceId":"line","publishedVersion":"3","origin":"ASSET_INHERITED"}
        """.strip();
    for (var invalid : List.of(ref.replace("ASSET_INHERITED", "RULE_SPECIFIED"),
        ref.replace("\"3\"", "3"), ref.replace("\"3\"", "\"03\""),
        ref.replace("}", ",\"sourceId\":\"lineA\"}"), "null,\"canSetDefault\":true", "null,\"calendar\":null")) {
      mvc.perform(post(base + "/default").header("Authorization", token).contentType("application/json")
          .content("{\"expectedRevision\":\"7\",\"calendar\":" + invalid + "}"))
          .andExpect(status().isBadRequest()).andExpect(content().string("{\"code\":\"INVALID_REQUEST\"}"));
    }
    mvc.perform(post(base + "/publish").header("Authorization", token).contentType("application/json")
        .content("{\"name\":\"x\",\"resource\":{},\"grant\":{}}")).andExpect(status().isBadRequest());
    mvc.perform(get(base + "/PRODUCTION_CALENDAR/line/03").header("Authorization", token))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }

  @Test void resultUnknownDoesNotReplayAndReadErrorsHideLocations() throws Exception {
    when(auth.authorizeAssets(token, "plant")).thenReturn(writer, reader);
    when(service.setDefault(writer, target, "7", Optional.empty())).thenThrow(new IllegalStateException("sensitive"));
    mvc.perform(post(base + "/default").header("Authorization", token).contentType("application/json")
        .content("{\"expectedRevision\":\"7\",\"calendar\":null}")).andExpect(status().isServiceUnavailable())
        .andExpect(content().string("{\"code\":\"RESULT_UNKNOWN\"}"));
    verify(service).setDefault(writer, target, "7", Optional.empty());

    var ref = MeteringHttp.ref("plant", "PRODUCTION_CALENDAR", "line", "3");
    when(service.read(reader, target, ref)).thenThrow(new WireException("/secret", "CALENDAR_VERSION_MISSING", "private"));
    mvc.perform(get(base + "/PRODUCTION_CALENDAR/line/3").header("Authorization", token))
        .andExpect(status().isNotFound()).andExpect(content().string("{\"code\":\"CALENDAR_VERSION_MISSING\"}"));
    verify(service).read(reader, target, ref);
    verifyNoMoreInteractions(service);
  }

  @Test void fullResponseIsRequired() {
    assertEquals(413, MeteringHttp.respond(() -> "文".repeat(350_000)).getStatusCode().value());
  }
}
