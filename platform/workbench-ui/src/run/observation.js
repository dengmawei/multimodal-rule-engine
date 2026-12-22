import {shallowReactive,watch,onBeforeUnmount} from 'vue';
import {checkProjection,RunApi} from './diagnostics.js';
import {readFailure} from '../shared/interaction.js';

// 首页与监控页共享一次空间读取。历史模式持有整份快照，停止轮询，不向规则下发任何命令。
export function useObservation(session,section) {
  const api=new RunApi(session.client,session.space);
  const state=shallowReactive({data:null,phase:'LOADING',loading:false,threshold:'',api,
    refresh,freeze,resume,query:'',filter:''});
  let active=false,timer,controller,generation=0;

  function stop() {
    ++generation;
    clearTimeout(timer);
    controller?.abort();
    state.loading=false;
  }
  async function refresh() {
    if (!active || session.signal.aborted || state.phase==='FROZEN') return;
    stop();
    const ticket=generation;
    controller=new AbortController();
    state.loading=true;
    try {
      const data=await api.snapshot(controller.signal);
      if (ticket!==generation) return;
      const next=checkProjection(session.space,data,state.data);
      state.data=next;
      state.phase=next.fresh===true ? 'LIVE' : 'STALE';
    } catch (error) {
      if (ticket!==generation) return;
      if (readFailure(error)==='DENIED') {
        state.data=null;
        state.phase='DENIED';
        return;
      }
      state.phase='STALE';
    } finally {
      if (ticket===generation) {
        state.loading=false;
        if (state.phase!=='DENIED') timer=setTimeout(refresh,5000);
      }
    }
  }
  function freeze() {
    if (!state.data) return;
    stop();
    state.phase='FROZEN';
  }
  function resume() {
    state.phase='LOADING';
    void refresh();
  }
  function offline() {
    if (!active || state.phase==='FROZEN' || state.phase==='DENIED') return;
    stop();
    state.phase='STALE';
  }
  function online() {
    if (active && state.phase==='STALE') resume();
  }
  watch(section,view=>{
    active=view==='home'||view==='run';
    if (!active) {
      stop();
      state.phase='LOADING';
    } else if (state.loading || state.phase==='FROZEN' || state.phase==='LOADING') {
      // 仅复用已完成的空间快照，换页时在途读取必须按新页意图重发。
      resume();
    }
  },{immediate:true});
  function dispose() {
    stop();
    window.removeEventListener('offline',offline);
    window.removeEventListener('online',online);
  }
  window.addEventListener('offline',offline);
  window.addEventListener('online',online);
  session.signal.addEventListener('abort',dispose,{once:true});
  onBeforeUnmount(dispose);
  return state;
}
