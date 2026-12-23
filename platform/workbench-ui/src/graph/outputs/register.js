import OutputPanel from './OutputPanel.vue';
import {operatorType,reviewOutputs} from './output-model.js';

// 由画布宿主注入节点注册回调，不在模块加载时更改共享画布或覆盖旧均温输出。
export function registerResultOutput(registerNode) {
  return registerNode(operatorType, {component:OutputPanel, review:reviewOutputs});
}
