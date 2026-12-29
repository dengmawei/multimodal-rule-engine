package io.gewu.platform.worker.commit;

import static io.gewu.platform.contracts.RuntimeCommit.Decision.RESTORE_COMMITTED;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 独占回环 Redis。计算帧和交付日志由夹具提供，可信基点和工作集从独立临时目录回读。 */
class RuntimeProjectionLeaseIT {
  @Test void aLostMirrorCannotBeRebuiltByThePriorDeliveryOwner(@TempDir Path root) throws Exception {
    var archive = new RuntimeArchive(root, 4096);
    var source = new RecoverySamples.Leased() {
      boolean substitute;

      @Override public byte[] state(Boundary ref) {
        return archive.read(substitute ? input.stateDigest() : committed(ref).stateDigest());
      }
    };
    var log = new RecoverySamples.Prefix();
    try (var redis = new ProjectionRedis();
         var old = new DeliveryJournal(source.start, 1, source, log)) {
      redis.start();
      var client = redis.client;
      var projection = new RedisRuntimeProjection(client);
      var key = RedisRuntimeProjection.key(source.head.partition());
      var guard = key + ":fence";
      var proof = source.base(old).retain(root);
      var base = RuntimeCheckpoint.load(root, proof);
      archive.retain(source.input.stateDigest(), source.inputState);
      archive.retain(source.timer.stateDigest(), source.timerState);

      var prior = replay(base, old, source);
      projection.publish(prior);
      assertEquals(prior.checkpoint(), projection.read(prior.checkpoint().proof()));

      // 计算代和旧会话的本地锚点保持不变。新交付代已追平空输出批，Redis 正文和标记同时丢失。
      source.lease = 2;
      try (var current = new DeliveryJournal(source.start, 2, source, log, base.delivery())) {
        assertEquals(RESTORE_COMMITTED, current.scan(source.codec.reference(source.input)));
        assertEquals(RESTORE_COMMITTED, current.scan(source.head));
        assertEquals(2L, client.del(key, guard));
        assertEquals(prior.checkpoint().delivery(), old.anchor());
        assertEquals("DELIVERY_LEASE_DENIED", assertThrows(SecurityException.class,
            () -> projection.publish(prior)).getMessage());
        assertEquals(0L, client.exists(key, guard));

        // 缺件或拿 43 号正文冒充 44 号，均不能借缓存或空状态补齐。
        var frozen = current.anchor();
        var state = root.resolve(source.timer.stateDigest().value().substring(7));
        Files.delete(state);
        var missing = assertThrows(UncheckedIOException.class, () -> replay(base, current, source));
        assertInstanceOf(NoSuchFileException.class, missing.getCause());
        archive.retain(source.timer.stateDigest(), source.timerState);
        source.substitute = true;
        assertEquals("RECOVERY_STATE_MISMATCH", assertThrows(IllegalStateException.class,
            () -> replay(base, current, source)).getMessage());
        source.substitute = false;
        assertEquals(frozen, current.anchor());
        assertEquals(0L, client.exists(key, guard));

        var recovered = replay(base, current, source);
        projection.publish(recovered);
        var restored = projection.read(recovered.checkpoint().proof());
        assertEquals(source.head, restored.at());
        assertEquals(source.live.nextPositions(), restored.nextPositions());
        assertArrayEquals(source.timerState, restored.stateBytes());
        assertEquals(source.timer.pendingActions(), restored.pendingActions());
        restored.requireManaged(List.of(source.managed(source.timer.pendingActions())));
        assertEquals(frozen, restored.delivery());
        assertEquals(source.head, restored.delivery().scanned());
        assertEquals(source.start, restored.delivery().releaseThrough());
        assertEquals(List.of(new DeliveryJournal.Attempt(source.a, null)), current.item(source.a.effectId()).attempts());
        assertEquals(List.of(new DeliveryJournal.Attempt(source.b, null)), current.item(source.b.effectId()).attempts());
        assertEquals("QUERY_ORIGINAL_ATTEMPT", assertThrows(IllegalStateException.class,
            () -> current.reserve(source.b.effectId(), source.payload)).getMessage());
        assertEquals(base, RuntimeCheckpoint.load(root, proof));
      }
    }
  }

  private static RuntimeRecovery replay(RuntimeCheckpoint base, DeliveryJournal delivery, RecoverySamples source) {
    return RuntimeRecovery.recover(base, delivery, source, reader -> {
      reader.accept(source.input);
      reader.accept(source.timer);
    });
  }
}
