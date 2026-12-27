import {createApp,h,shallowRef} from 'vue';
import WindowPanel from '../../src/graph/window/WindowPanel.vue';
import '../../src/style.css';

// 只在测试入口模拟插槽归属和应用后的重新解析。无正式保存、发布或运行入口。
const state=shallowRef(null);
window.showPanel=props=>{state.value=props;};
window.changes=[];
function apply(change){
  const panel=structuredClone(state.value);
  window.changes.push(change);
  panel.node.configJson=JSON.stringify({...JSON.parse(panel.node.configJson),...change});
  panel.proof.normalizedConfigJson=panel.node.configJson;
  panel.base.localRevision++;
  panel.binding.base.localRevision++;
  state.value=panel;
}
function locate(target){window.located=target;}
createApp({render:()=>state.value?h(WindowPanel,{...state.value,apply,locate}):null}).mount('#app');
window.showPanel(await (await fetch('/fixture.json')).json());
