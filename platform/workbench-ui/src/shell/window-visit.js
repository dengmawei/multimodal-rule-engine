import {computed,inject,nextTick,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {evidenceView} from './routes.js';
import {subscribe,windowAlertsKey,windowHistoryKey} from './workspace.js';
import {readFailure} from '../shared/interaction.js';
import {frameKey,readImpact,readObservation,readWindow} from '../shared/window-evidence.js';

// 路由只能定位。会话独占一个固定事件，旧历史项没有重新绑定新事件的资格。
export function useWindowVisit(props,navigate){
  const {signal,space,client}=props.session;
  const historyReader=inject(windowHistoryKey,null);
  const alerts=inject(windowAlertsKey,null);
  const impact=shallowRef(null),snapshot=shallowRef(null),error=ref(''),loading=ref(false);
  const control='/api/control/spaces/'+space+'/runs';
  const pages=new WeakMap();
  const active=computed(()=>evidenceView(props.route.view));
  let pin,opening,controller,sequence=0;

  function stop(){
    ++sequence;
    controller?.abort();
    loading.value=false;
    impact.value=snapshot.value=null;
    error.value='';
  }
  function clear(){
    stop();
    pin=opening=null;
  }
  function deny(){
    clear();
    error.value='无权访问原事件，已清除固定内容。请重新申请权限。';
  }
  function open(){
    const context=impact.value.context;
    props.page.filters.set('impactScroll',window.scrollY);
    pin={id:Symbol(),context,scroll:0,step:null,tab:'canvas',expanded:false};
    go('window');
  }
  function go(view){
    const {graph,nodeId}=pin.context;
    opening=pin.id;
    navigate(view,{graph:graph.graphId,revision:graph.graphRevision,node:nodeId});
  }

  async function load(requested=false){
    stop();
    if(signal.aborted)return;
    const {route,page}=props;
    const home=route.view==='home';
    if(!home&&!active.value)return;
    // 旧宿主未注册窗口扩展，不能让每次进入首页都探测尚未提供的接口。
    if(home){
      if(requested)page.filters.set('readImpact',true);
      if(!historyReader&&!page.filters.has('readImpact'))return;
    }
    if(opening){
      pages.set(page,opening);
      opening=null;
    }
    if(!home&&(!pin||pages.get(page)!==pin.id)){
      error.value='原事件已失效，请回首页重新定位。';
      return;
    }
    const ticket=sequence;
    loading.value=true;
    controller=new AbortController();
    const current=controller.signal;
    const get=path=>client.call(path,'GET',null,current);
    try{
      if(home){
        const alert=readImpact(await get(control+'/alerts'),space);
        if(ticket!==sequence)return;
        impact.value=alert;
      }else{
        const context=pin.context;
        const {graph,nodeId,runId,eventId,startMillis}=context;
        if(graph.graphId!==route.graph||graph.graphRevision!==route.revision||nodeId!==route.node)
          throw new Error('STALE');
        // 草稿与受限观测分别重新授权。二者均匹配才整体显示，禁止回退到当前可写版本。
        const draftPath=`/api/workbench/spaces/${space}/graphs/${route.graph}/revisions/${route.revision}`;
        const eventPath=`${control}/${runId}/events/${eventId}/windows/${startMillis}/COMPLETE`;
        // 旧宿主只有唯一事件入口。同一窗口存在多次观察时，只能追加原时刻消歧。
        const original=get(eventPath).catch(cause=>{
          if(cause.status!==409)throw cause;
          return get(eventPath+'/at/'+context.observedAtMillis);
        });
        const [draftMessage,observation]=await Promise.all([get(draftPath),original]);
        if(ticket!==sequence)return;
        const draft=readWindow(draftMessage,context);
        const diagnostic=readObservation(observation,context);
        if(diagnostic.branch!=='COMPLETE')throw new Error('STALE');
        const history=historyReader&&route.view==='window'?await historyReader(context,current):[observation];
        if(ticket!==sequence)return;
        const frames=history.map(message=>readObservation(message,context,true));
        if(route.view==='window'){
          const keys=new Set(frames.map(frameKey));
          pin.step??=frameKey(diagnostic);
          if(keys.size!==frames.length||!keys.has(pin.step)){
            error.value='找不到原观察时刻，请回首页重新定位。';
            return;
          }
        }
        snapshot.value={draft,diagnostic,frames,pin,signal:current};
      }
      await nextTick();
      if(ticket!==sequence)return;
      if(home&&page.filters.has('impactScroll'))window.scrollTo(0,page.filters.get('impactScroll'));
      if(route.view==='window')window.scrollTo(0,pin.scroll);
    }catch(cause){
      if(ticket!==sequence)return;
      if(readFailure(cause)==='DENIED')return deny();
      error.value=home?'无法读取窗口异常，状态未知。请核对服务版本与连接。':
        '无法核实原修订、节点或事件。请检查版本与连接，未切换到最新草稿。';
    }finally{
      if(ticket===sequence)loading.value=false;
    }
  }
  watch(()=>props.route,(_,previous)=>{
    if(previous?.view==='window'&&pin&&snapshot.value)pin.scroll=window.scrollY;
    void load();
  },{immediate:true});
  // 推送仅更新首页。固定的观察位置和原请求身份不能跟随“最新事件”漂移。
  if(alerts){
    const unsubscribe=subscribe(signal,receive=>alerts(space,receive),message=>{
      try{
        const next=readImpact(message,space);
        if(props.route.view!=='home')return;
        stop();
        impact.value=next;
      }catch(cause){
        if(readFailure(cause)==='DENIED')deny();
      }
    });
    onBeforeUnmount(unsubscribe);
  }
  signal.addEventListener('abort',clear,{once:true});
  onBeforeUnmount(()=>{signal.removeEventListener('abort',clear);clear();});
  return {impact,snapshot,error,active,loading,open,go,deny,load};
}
