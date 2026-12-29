package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.api.PreparationController;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class PowerSessionIT {
  private final String token = UUID.randomUUID().toString();
  private static final String PATH = "/internal/worker/power/";

  private <T> T send(MockMvc mvc, String action, Object request, Class<T> type) throws Exception {
    var response = mvc.perform(post(PATH + action).contentType("application/json")
        .header("X-Gewu-Worker-Control-Authorization", "Bearer " + token)
        .content(EventStateCodec.bytes(request))).andReturn().getResponse();
    assertEquals(200, response.getStatus());
    return WorkerPreparationCodec.read(response.getContentAsByteArray(), type);
  }

  @Test void authenticatedReservationAndReadback(@TempDir Path root) throws Exception {
    try (var fixture = new PowerGraphFixture(root, true, PowerSource.Evidence.MEASURED_GOOD)) {
      var request = fixture.request;
      var key = new EventChannel.Key(request.host(), request.command());
      var events = fixture.runtime.events();
      var local = new Local(root, request.host().sdkDigest(), token);
      var mvc = MockMvcBuilders.standaloneSetup(new PreparationController(fixture.ledger, null, local,
          new MockEnvironment(), Optional.empty(), Optional.of(fixture.runtime), Optional.empty())).build();
      assertEquals(403, mvc.perform(post(PATH + "reserve").contentType("application/json")
          .content(EventStateCodec.bytes(request))).andReturn().getResponse().getStatus());
      assertThrows(SecurityException.class, () -> events.meterFormat(key));
      assertEquals(request.format(), send(mvc, "format", key, request.format().getClass()));
      assertThrows(IllegalArgumentException.class, () -> changed(request, new Identity("V2"), request.proofs()));
      var swapped = Map.of("integral", request.proofs().get("source"), "source", request.proofs().get("integral"));
      assertThrows(IllegalArgumentException.class, () -> events.reserve(changed(request, request.version(), swapped)));
      assertThrows(IllegalStateException.class, () -> events.powerOrigins(key));

      var prepared = send(mvc, "reserve", request, EventChannel.Prepared.class);
      assertEquals(2, prepared.origins().size());
      assertEquals(request.fingerprint(), prepared.reservation().fingerprint());
      assertEquals(Set.copyOf(PowerPlan.IDS), prepared.reservation().packages().keySet());
      assertEquals(prepared, send(mvc, "reserve", request, EventChannel.Prepared.class));
      assertEquals(prepared, send(mvc, "origins", key, EventChannel.Prepared.class));
      assertThrows(SecurityException.class, () -> events.releaseMeter(key));

      // 供控制端定向回归重读本次真实编译和预留回执，未保存授权头、取材地址或文件路径。
      Files.write(Path.of("target/power-reserve.json"), EventStateCodec.bytes(request));
      Files.write(Path.of("target/power-prepared.json"), EventStateCodec.bytes(prepared));
      try (var files = Files.walk(root)) {
        var seed = files.filter(file -> file.toString().endsWith(".seed")).findFirst().orElseThrow();
        Files.write(seed, new byte[]{1});
      }
      assertThrows(java.io.IOException.class, () -> events.powerOrigins(key));
      assertEquals(prepared.receipt(), send(mvc, "release", key, WorkerPreparation.Receipt.class));
      assertThrows(IllegalStateException.class, () -> events.powerOrigins(key));
      assertThrows(IllegalStateException.class, () -> events.reserve(request));
    }
  }

  private PowerChannel.Reserve changed(PowerChannel.Reserve request, Identity version,
                                       Map<String, SamplingAdmission.Receipt> proofs) {
    return new PowerChannel.Reserve(request.host(), request.command(), version, request.format(),
        request.fingerprint(), request.partitionDigest(), request.partitionPayload(), proofs,
        request.ref(), request.snapshot(), request.target(), request.capacity());
  }
}
