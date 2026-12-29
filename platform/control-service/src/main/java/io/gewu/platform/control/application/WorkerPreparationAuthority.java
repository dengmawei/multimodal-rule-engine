package io.gewu.platform.control.application;

import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.plan.SamplingTransfer;
import io.gewu.platform.plan.EventChannel;
import io.gewu.platform.plan.AlarmChannel;
import io.gewu.platform.plan.MeterChannel;
import io.gewu.platform.plan.PowerChannel;
import io.gewu.platform.plan.RunDiagnostics;
import io.gewu.platform.plan.PointAdmission;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.StrictAsyncWork.*;

public interface WorkerPreparationAuthority {
  default PowerChannel.Result advance(PowerChannel.Start start) {
    throw new UnsupportedOperationException("POWER_RUNTIME_DISABLED");
  }
  default PowerChannel.Result original(PowerChannel.Start start) {
    throw new UnsupportedOperationException("POWER_RUNTIME_DISABLED");
  }
  default EventChannel.Prepared reserve(PowerChannel.Reserve request) {
    throw new UnsupportedOperationException("POWER_RUNTIME_DISABLED");
  }
  default EventChannel.Prepared reserve(MeterChannel.Reserve request) {
    throw new UnsupportedOperationException("METER_RUNTIME_DISABLED");
  }
  default MeterChannel.Result advance(MeterChannel.Start start) {
    throw new UnsupportedOperationException("METER_RUNTIME_DISABLED");
  }

  default EventChannel.Prepared reserve(AlarmChannel.Reserve request) {
    throw new UnsupportedOperationException("ALARM_RUNTIME_DISABLED");
  }
  default AlarmChannel.Result advance(AlarmChannel.Start start) {
    throw new UnsupportedOperationException("ALARM_RUNTIME_DISABLED");
  }
  default io.gewu.platform.contracts.CodecRef format(EventChannel.Key key) {
    throw new UnsupportedOperationException("EVENT_RUNTIME_DISABLED");
  }
  default EventChannel.Prepared reserve(EventChannel.Reserve request) {
    throw new UnsupportedOperationException("EVENT_RUNTIME_DISABLED");
  }
  default EventChannel.Prepared origins(EventChannel.Key key) {
    throw new UnsupportedOperationException("EVENT_RUNTIME_DISABLED");
  }
  default Receipt release(EventChannel.Key key) {
    throw new UnsupportedOperationException("EVENT_RUNTIME_DISABLED");
  }
  default EventChannel.Result advance(EventChannel.Start start) {
    throw new UnsupportedOperationException("EVENT_RUNTIME_DISABLED");
  }
  default SamplingChannel.ResidentReceipt resident(SamplingChannel.Start start, SamplingChannel.Action action) {
    throw new UnsupportedOperationException("SAMPLING_CHANNEL_DISABLED");
  }

  default io.gewu.platform.plan.SamplingChannel.Result completed(io.gewu.platform.plan.SamplingChannel.Start start) {
    throw new UnsupportedOperationException("SAMPLING_CHANNEL_DISABLED");
  }
  default io.gewu.platform.plan.SamplingChannel.Snapshot observe(io.gewu.platform.plan.SamplingChannel.Start start) {
    throw new UnsupportedOperationException("SAMPLING_CHANNEL_DISABLED");
  }
  default io.gewu.platform.plan.SamplingChannel.Result advance(io.gewu.platform.plan.SamplingChannel.Start start) {
    throw new UnsupportedOperationException("SAMPLING_CHANNEL_DISABLED");
  }
  default io.gewu.platform.contracts.CodecRef format(SamplingRuntimeWire.Key key) {
    throw new UnsupportedOperationException("WORKER_RUNTIME_DISABLED");
  }
  default SamplingRuntimeWire.Prepared reserve(SamplingRuntimeWire.Reserve request) {
    throw new UnsupportedOperationException("WORKER_RUNTIME_DISABLED");
  }
  default SamplingRuntimeWire.Prepared origins(SamplingRuntimeWire.Key key) {
    throw new UnsupportedOperationException("WORKER_RUNTIME_DISABLED");
  }
  default Receipt release(SamplingRuntimeWire.Key key) {
    throw new UnsupportedOperationException("WORKER_RUNTIME_DISABLED");
  }
  IdentityProof identity();
  default PointAdmission.Host pointHost() {
    throw new io.gewu.platform.control.domain.RunStartException("WORKER_EVIDENCE_UNAVAILABLE", 503);
  }
  default io.gewu.platform.plan.SamplingActivation.Ack activate(io.gewu.platform.plan.SamplingActivation request) {
    throw new io.gewu.platform.control.domain.RunStartException("ACTIVATION_UNAVAILABLE", 503);
  }
  default SamplingTransfer.Report boundaries(SamplingTransfer.Query query) {
    throw new io.gewu.platform.control.domain.RunStartException("WORKER_EVIDENCE_UNAVAILABLE", 503);
  }
  default RunDiagnostics.Report diagnostics(RunDiagnostics.Query query) {
    throw new io.gewu.platform.control.domain.RunStartException("WORKER_EVIDENCE_UNAVAILABLE", 503);
  }
  Receipt query(Command command);
  Receipt prepare(Command command);
  InitialUnitPreparation.Ready prepareUnits(Command command);
  SampleRound.Result execute(SampleRound.Work work);
  default StartFrame startStrict(Start work) { throw new UnsupportedOperationException("STRICT_ASYNC_RUNTIME_DISABLED"); }
  default Outcome executeStrict(Attempt work) { throw new UnsupportedOperationException("STRICT_ASYNC_RUNTIME_DISABLED"); }
  default EndFrame completeStrict(Complete work) { throw new UnsupportedOperationException("STRICT_ASYNC_RUNTIME_DISABLED"); }
  default TimerFrame fireStrict(TimerWork work) { throw new UnsupportedOperationException("STRICT_ASYNC_RUNTIME_DISABLED"); }
  default io.gewu.platform.plan.ExecutionFrame executeTime(io.gewu.platform.plan.TimeExecutionWork.Dispatch work) {
    throw new io.gewu.platform.control.domain.RunStartException("WORKER_TIME_EXECUTION_UNAVAILABLE", 409);
  }
  default TimeDataBatch.Result executeTimeBatch(TimeDataBatch batch) {
    throw new io.gewu.platform.control.domain.RunStartException("WORKER_TIME_BATCH_UNAVAILABLE", 404);
  }
  default TimeUnitPreparation.Ready installTimeUnit(TimeUnitPreparation.Dispatch request) {
    throw new io.gewu.platform.control.domain.RunStartException("WORKER_TIME_COPY_UNAVAILABLE", 409);
  }
  Receipt close(Command command);
}
