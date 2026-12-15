package io.gewu.platform.control.persistence;

import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.file.Files;
import java.nio.file.Path;

public final class TimeFrameRecoveryProcess {
  public static void main(String[] args) throws Exception {
    try (var source = ControlPersistence.dataSource(TimeInputExternalIT.configuration(Path.of(args[0])))) {
      var store = TimeExecutionExternalIT.runtime(source).store(false);
      var actor = TimeInputExternalIT.actor(args[1]);
      var run = store.find(actor, args[2]);
      var binding = WorkerPreparationCodec.read(Files.readAllBytes(Path.of(args[3])), Binding.class);
      var recovered = store.recoverTimeUnit(actor, run, binding);
      var frames = recovered.frames();
      System.out.printf("TIME_EXECUTION_RECOVERED frames=%d confirmed=%d head=%s%n", frames.size(),
          recovered.confirmed().stateSeq(), frames.get(frames.size() - 1).reference().digest().value());
    }
  }
}
