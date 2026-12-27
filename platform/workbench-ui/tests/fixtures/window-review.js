import {createApp,nextTick} from 'vue';
import App from '../../src/App.vue';
import {windowAlertsKey,windowHistoryKey} from '../../src/shell/workspace.js';
import '../../src/style.css';
import '../../src/graph/graph-workspace.css';
import '../../src/shell/shell.css';

const target=location.hash;
const app=createApp(App);
app.provide(windowAlertsKey,(_,receive)=>{
  const next=event=>receive(event.detail);
  window.addEventListener('review-alert',next);
  return ()=>window.removeEventListener('review-alert',next);
});
app.provide(windowHistoryKey,async(_,signal)=>{
  const response=await fetch('/review-history.json',{signal,cache:'no-store'});
  if(!response.ok)throw new Error('HISTORY_UNAVAILABLE');
  return response.json();
});
app.mount('#app');
await nextTick();
// 本入口只自动执行页面已有的登录与定位操作，仍走真实会话、路由和重新鉴权。
for(const [id,value] of [['space','demo'],['credential','R'.repeat(40)]]){
  const input=document.getElementById(id);
  input.value=value;
  input.dispatchEvent(new Event('input'));
}
document.querySelector('.connect-card').requestSubmit();
function follow(selector,then){
  const observer=new MutationObserver(()=>{
    const action=document.querySelector(selector);
    if(!action)return;
    observer.disconnect();
    action.click();
    then?.();
  });
  observer.observe(document.body,{childList:true,subtree:true});
}
if(['#window','#diagnostic'].includes(target))follow('.window-impact button',()=>{
  if(target==='#diagnostic')follow('.window-evidence .primary');
});
