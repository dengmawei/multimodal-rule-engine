package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.control.application.AcquisitionService;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class AcquisitionServiceTest {
  private final AssetCatalog catalog = mock(AssetCatalog.class);
  private final KafkaAcquisitionSource kafka = mock(KafkaAcquisitionSource.class);
  private final Identity space = new Identity("space-a");
  private final Origin source = new Origin("temperatures", "cluster", "original", List.of(1));
  private final AcquisitionService service = new AcquisitionService(space,
      (token, requested, write) -> new Actor("tenant", "org", requested, "user", "control",
          token.equals("expired") ? 1 : Long.MAX_VALUE), kafka, catalog);
  private final DataStreamContract stream = new DataStreamContract(1,
      new StreamRef(space, new Identity(source.sourceInstanceId()), new Identity("stream"),
          new Revision("1"), new Revision("3")),
      List.of(field("de"), field("nde")));

  private static PointField field(String code) {
    return new PointField("properties." + code, new Identity(code), ValueType.Primitive.FLOAT64, "℃");
  }

  @Test
  void expiredCrossSpaceAndReadOnlyRequestsCannotReachSourceOrStorage() {
    assertThrows(SecurityException.class, () -> service.access("user", "space-b", true));
    assertThrows(SecurityException.class, () -> service.access("expired", space.value(), true));
    var reader = service.access("user", space.value(), false);
    assertThrows(SecurityException.class, () -> service.register(reader, source.topic(), stream, Map.of()));
    verifyNoInteractions(catalog, kafka);
  }

  @Test
  void recreatedTopicCannotReusePreviewToWriteCatalog() {
    var writer = service.access("user", space.value(), true);
    when(kafka.inspect(source.topic())).thenReturn(new Origin(source.topic(), source.clusterId(),
        "replacement", source.partitions()));
    var batch = Map.of(new Identity("D1"), Map.of("properties.de", new Identity("cp1de"),
        "properties.nde", new Identity("cp1nde")));

    var failure = assertThrows(RunStartException.class, () -> service.register(writer, source.topic(), stream, batch));
    assertEquals("SOURCE_INSTANCE_CHANGED", failure.code());
    verifyNoInteractions(catalog);
  }

  @Test
  void failedSecondFieldCannotEmitFirstReadingAndOffsetsStayExact() {
    var reader = service.access("user", space.value(), false);
    var raw = """
        {"deviceId":"D1","timestamp":1767225600000,"properties":{"de":10,"nde":41}}
        """;
    when(kafka.sample(source.topic(), source.sourceInstanceId(), 1, 0, 2)).thenReturn(List.of(
        new Sample(1, "9007199254740993", raw),
        new Sample(1, "9007199254740997", raw.replace("41", "null"))));

    var rows = service.preview(reader, source.topic(), stream, 1, 0, 2);
    assertEquals(2, rows.get(0).readings().size());
    assertEquals(9007199254740993L, rows.get(0).readings().get(1).source().position());
    assertEquals("/properties/nde", rows.get(1).pointer());
    assertTrue(rows.get(1).readings().isEmpty());
    verify(catalog).checkPreview(reader, stream);
    verifyNoMoreInteractions(catalog);
  }
}
