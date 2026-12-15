package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.plan.DebugRun;

/** 控制面的会话投影。工作台以原命令身份重试；执行授权及捕获事实由控制面解释。 */
public interface DebugControl {
  DebugRun.Status command(String bearer, DebugRun.Command command, boolean cancel);
  DebugRun.Status status(String bearer, DebugRun.Binding binding);
  DebugRun.Observation report(String bearer, DebugRun.Binding binding);
  DebugRun.Status reconcile(DebugRun.Binding binding);
}
