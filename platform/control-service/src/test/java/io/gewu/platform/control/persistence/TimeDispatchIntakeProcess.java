package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InputProgress.Partition;
import io.gewu.platform.control.domain.InputProgress.RegistrationRequest;
import io.gewu.platform.control.domain.RunStart.Command;
import io.gewu.platform.control.domain.RunStart.Spec;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionRound.Kind;
import java.nio.file.Path;
import java.util.List;

public final class TimeDispatchIntakeProcess {
  public static void main(String[] args) throws Exception {
    try (var source = ControlPersistence.dataSource(TimeInputExternalIT.configuration(Path.of(args[0])))) {
      var runtime = TimeExecutionExternalIT.runtime(source);
      var store = runtime.store(false);
      var actor = TimeInputExternalIT.actor(args[1]);
      var plan = TimeExecutionExternalIT.plan();
      var start = new Command("start", "task", "graph", "1", plan.planFingerprint().value());
      var run = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
      var registration = new RegistrationRequest(new Revision("1"), List.of(new Partition("p0", 1)));
      var lane = store.registerTimeInput(actor, run, registration).lanes().get(0).dependency();
      store.admitTimeInput(actor, run, TimeInputExternalIT.data(lane, 1, "first"));
      store.admitTimeInput(actor, run, InputProgressTest.input(lane, 2, Kind.WATERMARK, 60));
      runtime.openFixture(actor, run);
      System.out.println("TIME_DISPATCH_ADMITTED " + run.runScope());
      System.out.flush();
      Runtime.getRuntime().halt(72);
    }
  }
}
