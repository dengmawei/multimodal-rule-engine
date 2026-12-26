import {inject} from 'vue';

export const workspaceKey = Symbol('workspace');
// 历史观察由授权的观测适配器提供。未装配时只显示本次快照。
export const windowHistoryKey = Symbol('windowHistory');
export const windowAlertsKey = Symbol('windowAlerts');

// 业务模块自行持有数据。空间代次结束时同步解绑推送，已排队的事件也必须检查同一代次。
export function subscribe(signal, start, receive) {
  if (signal.aborted) return () => {};
  let live = true;
  const stop = start(value => {
    if (live && !signal.aborted) receive(value);
  });
  function dispose() {
    if (!live) return;
    live = false;
    signal.removeEventListener('abort',dispose);
    stop();
  }
  if (signal.aborted) dispose();
  else signal.addEventListener('abort',dispose,{once:true});
  return dispose;
}

export function useWorkspace() {
  const workspace = inject(workspaceKey);
  if (!workspace) throw new Error('WORKSPACE_REQUIRED');
  return workspace;
}
