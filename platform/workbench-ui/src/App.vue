<script setup>
import {computed,nextTick,onBeforeUnmount,ref,shallowRef} from 'vue';
import {forgetLocal} from './graph/local-draft.js';
import {WorkbenchApi} from './api/workbench-api.js';
import {identity} from './preview/wire-values.js';
import {entries,locationTarget,primary,readRoute,routeSearch} from './shell/routes.js';
import WorkspacePages from './WorkspacePages.vue';
import SignalIcon from './components/SignalIcon.vue';

const session=shallowRef(null),route=shallowRef(null),space=ref(''),credential=ref('');
const busy=ref(false),error=ref(''),destination=ref(''),switchDialog=ref(null),preferences=ref(null);
const current=computed(()=>primary(route.value?.view));
const collapsed=ref(false);
const base=new URL('./',location.href).pathname;
// 返回时由目标页面定位节点，避免浏览器用上次的局部滚动位置覆盖定位。
history.scrollRestoration='manual';
const positions=new Map();
const pages=[],page=shallowRef(null);
const targetLabels=computed(()=>route.value?locationTarget(route.value):[]);
let generation=0,controller,token='',poll,checking=false;
const themes={mixed:'浅色管理区与深色画布',light:'全浅',dark:'全深'};
const densities={standard:'标准',compact:'紧凑'};
function preference(key,options,fallback) {
  try {
    const value=localStorage.getItem('gewu.'+key);
    if(value&&Object.hasOwn(options,value))return value;
  } catch { /* 拒绝本地存储时只在本页使用偏好。 */ }
  return fallback;
}
const theme=ref(preference('theme',themes,'mixed'));
const density=ref(preference('density',densities,'standard'));
function applyAppearance(save=false){
  document.documentElement.dataset.theme=theme.value;
  document.documentElement.dataset.density=density.value;
  if(save)try {
    localStorage.setItem('gewu.theme',theme.value);
    localStorage.setItem('gewu.density',density.value);
  } catch { /* 本地偏好不可写不影响授权和页面操作。 */ }
}
applyAppearance();

function targetFromAddress(){
  try {return readRoute(location.search);}
  catch {error.value='定位地址无效，请核对空间、规则和节点。';return null;}
}
const initial=targetFromAddress();
space.value=initial?.space??'';

function display(target,entry){
  const previous=route.value?.view;
  page.value=entry;
  route.value=target;
  positions.set(target.view,{target,entry});
  document.title=primary(target.view).title+' · 格物工作台';
  if(previous!==target.view)void nextTick(()=>{
    document.getElementById('workspace-content')?.focus({preventScroll:true});
    window.scrollTo(0,0);
  });
}
function navigate(view,fields=positions.get(view)?.target,replace=false){
  if(!session.value)return;
  const search=routeSearch(session.value.space,view,fields);
  const sameVisit=history.state?.visit===session.value.visit;
  if(sameVisit&&search===location.search&&route.value)return;
  const depth=sameVisit?history.state.depth+(replace?0:1):0;
  // 浏览器只持有访问标识和深度。新页复制筛选值，原位选中对象复用本页，后退分叉丢弃前进栈。
  if(!replace)pages.length=depth;
  if(!sameVisit || !replace)pages[depth]={view,filters:new Map(positions.get(view)?.entry.filters)};
  history[replace?'replaceState':'pushState']({visit:session.value.visit,depth},'',location.pathname+search);
  display(readRoute(search),pages[depth]);
}
function restore(){
  const target=targetFromAddress();
  // 历史项没有授权效力。退出或换空间后，旧访问标识不能重新激活任何页面。
  if(!session.value||history.state?.visit!==session.value.visit||target?.space!==session.value.space){
    if(session.value)navigate(route.value.view,route.value,true);
    else {
      endSession();
      history.replaceState(null,'',location.pathname);
    }
    return;
  }
  display(target,pages[history.state.depth]);
}
function back(){
  if(history.state?.depth>0)history.back();
  else navigate('home');
}
function endSession(reason=''){
  generation++;
  clearInterval(poll);
  controller?.abort();
  checking=false;
  switchDialog.value?.close();
  preferences.value?.close();
  token='';credential.value='';space.value='';destination.value='';
  session.value=null;route.value=null;positions.clear();pages.length=0;page.value=null;
  busy.value=false;error.value=reason;
  document.title='格物 · 数据处理工作台';
}
function logout(reason='',keepDraft=false){
  const current=session.value;
  if(current&&!keepDraft)
    forgetLocal(current.client.base,current.space,current.access.actorId);
  endSession(reason);
  history.replaceState(null,'',location.pathname);
  void nextTick(()=>document.getElementById('space')?.focus());
}

async function checkAccess(){
  const active=session.value;
  if(!active||checking)return;
  checking=true;
  try{
    const latest=await active.client.access(active.space);
    if(active!==session.value)return;
    if(['actorId','graphWrite','upload','manage'].some(key=>latest[key]!==active.access[key])){
      logout('空间权限已变更，请重新连接。');
    }
  } catch {
    if(active===session.value)logout('暂时无法确认空间权限，请重新连接。',true);
  } finally {
    if(active===session.value)checking=false;
  }
}
function denied(status,path){
  if(!session.value)return;
  // 单项操作被拒绝不代表全部读取权限已撤回，交由空间授权接口复核。
  if(status===401)logout('凭据无效或已过期，请重新连接。');
  else if(path.endsWith('/operator-access'))logout('当前账户已无权访问这个空间。');
  else void checkAccess();
}

async function connect(bearer=credential.value){
  if(busy.value)return;
  const ticket=++generation;
  const requested=space.value.trim();
  const target=targetFromAddress();
  const pending=new AbortController();
  controller=pending;
  busy.value=true;error.value='';
  try{
    identity(requested);
    const response=await fetch(base+'workbench-runtime.json',{
      cache:'no-store',credentials:'omit',redirect:'error',
      signal:AbortSignal.any([pending.signal,AbortSignal.timeout(15000)])
    });
    if(!response.ok)throw new Error('PLUGIN_ORIGIN_NOT_CONFIGURED');
    const runtime=await response.json(),origin=new URL(runtime.pluginOrigin);
    if(!['http:','https:'].includes(origin.protocol)||origin.origin!==runtime.pluginOrigin||origin.hostname===location.hostname)
      throw new Error('PLUGIN_ORIGIN_INVALID');

    const client=new WorkbenchApi({origin:location.origin,base,bearer,
      scope:pending.signal,onDenied:denied});
    const access=await client.access(requested);
    if(ticket!==generation)return;

    token=bearer;credential.value='';
    session.value={client,space:requested,access:Object.freeze(access),generation:ticket,signal:pending.signal,
      pluginOrigin:origin.origin,visit:crypto.randomUUID()};
    history.replaceState(null,'',location.pathname);
    const match=target?.space===requested?target:null;
    navigate(match?.view??'home',match??{},true);
    poll=setInterval(checkAccess,15000);
  } catch(cause){
    if(ticket!==generation)return;
    if(session.value)endSession();
    pending.abort();
    const code=cause.status===401?'UNAUTHENTICATED':cause.status===403?'FORBIDDEN':cause.code??cause.message;
    const message={
      UNAUTHENTICATED:'凭据无效或已过期，请重新输入。',
      FORBIDDEN:'账户未获此空间授权，请核对空间 ID。 (FORBIDDEN)',
      BRIDGE_IDENTITY_INVALID:'请输入有效的空间 ID。',
      TEST_CREDENTIAL_REQUIRED:'请使用完整的测试访问凭据。'
    }[code]??(cause.code||'服务暂不可用，请稍后重试。');
    error.value='连接未完成：'+message;
  } finally {
    if(ticket===generation)busy.value=false;
  }
}
function switchSpace(){
  const next=destination.value.trim();
  if(!next||next===session.value.space)return;
  const bearer=token;
  logout();
  space.value=next;
  void connect(bearer);
}
function pageHidden(){endSession();}
window.addEventListener('popstate',restore);
window.addEventListener('pagehide',pageHidden);
window.addEventListener('focus',checkAccess);
onBeforeUnmount(()=>{
  window.removeEventListener('popstate',restore);
  window.removeEventListener('pagehide',pageHidden);
  window.removeEventListener('focus',checkAccess);
  endSession();
});
</script>
<template>
  <header class="topbar">
    <div class="brand">
      <svg width="40" height="42" viewBox="0 0 40 42" fill="none" aria-hidden="true">
        <path d="M20 2 37 12 20 22 3 12Z" fill="#44e5f4"/><path d="M3 16 18 25 18 40 3 31Z" fill="#169cdd"/>
        <path d="M37 16 22 25 22 40 37 31Z" fill="#7d91ff"/><path d="m13 12 7-4 7 4-7 4Z" fill="#092134"/>
      </svg>
      <strong>格物</strong><span class="brand-sub">工业数据工作台</span>
    </div>
    <button v-if="session" class="space-switch" aria-label="切换空间" :title="session.space"
      @click="destination='';switchDialog.showModal()">
      <SignalIcon name="space"/><span>{{session.space}}</span><span aria-hidden="true">⌄</span>
    </button>
    <div class="environment"><i/>隔离测试环境<span v-if="session">{{session.access.actorId}}</span></div>
    <button class="shell-tool" aria-label="外观设置" title="外观设置" @click="preferences.showModal()"><SignalIcon name="tune"/><span>外观</span></button>
    <button v-if="session" class="shell-tool" aria-label="退出工作台" title="退出工作台" @click="logout()"><SignalIcon name="logout"/><span>退出</span></button>
  </header>
  <main v-if="!session" class="connect-layout">
    <section class="connect-intro">
      <h1>工业时序数据<br>规则编排工作台</h1>
      <p>连接设备数据，组合处理算子，验证每一步的计算结果。</p>
      <svg viewBox="0 0 480 116" class="scope" fill="none" aria-hidden="true">
        <g stroke="#286181" stroke-dasharray="3 5"><path d="M2 24H480M2 58H480M2 92H480M100 0V116M240 0V116M380 0V116"/></g>
        <path stroke="#3ce5fc" stroke-width="2" d="M0 68h28l8-18 10 30 12-64 14 80 10-28h52l12-14h50m88 0h52v24h40V35h42v19h62"/>
        <g stroke="#5ddbf1" fill="#112a42"><rect x="196" y="26" width="88" height="56" rx="6"/><circle cx="196" cy="54" r="4"/><circle cx="284" cy="54" r="4"/></g>
        <path stroke="#a598ff" stroke-width="3" d="M220 64h12V44h16v20h12"/>
      </svg></section>
    <form class="connect-card" @submit.prevent="connect()"><h2>连接工作台</h2><p class="muted">当前使用受控测试账户。凭据仅在本次页面内使用。</p>
      <label for="space">空间 ID</label><input id="space" :disabled="busy" maxlength="128" v-model="space" required autocomplete="off" placeholder="输入已授权的空间 ID">
      <label for="credential">测试访问凭据</label><input id="credential" :disabled="busy" v-model="credential" required type="password" autocomplete="off" placeholder="输入测试凭据">
      <p v-if="error" class="error" role="alert">{{ error }}</p><button class="primary" type="submit" :disabled="busy">{{ busy?'连接中…':'连接工作台' }}</button>
      <p class="small muted">仅能访问账户已获授权的空间与算子。</p>
    </form>
  </main>
  <div v-else class="workspace-shell" :class="{collapsed}">
    <nav class="workbench-nav" aria-label="工作台功能">
      <button v-for="entry in entries" :key="entry.id" :title="entry.title" :aria-label="entry.title"
        :aria-current="current.id===entry.id?'page':undefined" @click="navigate(entry.id)">
        <SignalIcon :name="entry.icon"/><span>{{entry.title}}</span>
      </button>
      <button class="collapse" :aria-label="collapsed?'展开导航':'收起导航'" @click="collapsed=!collapsed">
        <SignalIcon name="menu"/><span>收起导航</span>
      </button>
    </nav>
    <div id="workspace-content" tabindex="-1" :data-layout="current.layout">
      <div class="location-bar">
        <button v-if="route.view!=='home'" class="text-button" aria-label="返回" @click="back"><SignalIcon name="back"/>返回</button>
        <span>{{current.title}}</span>
        <template v-if="current.id==='graph'">
          <span aria-hidden="true">/</span>
          <button class="text-button" :aria-pressed="route.view==='graph'" @click="navigate('graph')">编排画布</button>
          <button class="text-button" :aria-pressed="route.view==='scenarios'" @click="navigate('scenarios')">场景模板</button>
          <button class="text-button" :aria-pressed="route.view==='debug'" @click="navigate('debug')"><SignalIcon name="debug"/>隔离调试</button>
        </template>
        <span v-if="targetLabels.length" class="location-target" :title="targetLabels.join(' · ')">
          <span>定位</span><strong>{{targetLabels[0]}}</strong><span>{{targetLabels.slice(1).join(' · ')}}</span>
        </span>
      </div>
      <WorkspacePages :key="session.generation" :session="session" :route="route" :page="page"
        @navigate="navigate" @locate="navigate(route.view,$event,true)"/>
    </div>
  </div>
  <dialog ref="preferences" aria-labelledby="appearance-title">
    <form method="dialog">
      <h2 id="appearance-title">外观设置</h2>
      <fieldset><legend>主题</legend>
        <label v-for="(title,id) in themes" :key="id"><input type="radio" name="theme" v-model="theme" :value="id" @change="applyAppearance(true)">
          <i :class="['theme-sample',id]"/>{{title}}</label>
      </fieldset>
      <fieldset><legend>信息密度</legend>
        <label v-for="(title,id) in densities" :key="id"><input type="radio" name="density" v-model="density" :value="id" @change="applyAppearance(true)">{{title}}</label>
      </fieldset>
      <button class="primary">完成</button>
    </form>
  </dialog>
  <dialog v-if="session" ref="switchDialog" aria-labelledby="switch-title">
    <form @submit.prevent="switchSpace">
      <h2 id="switch-title">切换空间</h2>
      <p>切换后会关闭当前预览并清空未保存的修改。请先保存草稿，记下待查的请求 ID。</p>
      <label>目标空间 ID<input v-model="destination" required autofocus maxlength="128" autocomplete="off"></label>
      <div class="actions">
        <button type="button" @click="switchDialog.close()">取消</button>
        <button class="primary" :disabled="!destination.trim()||destination.trim()===session?.space">确认切换</button>
      </div>
    </form>
  </dialog>
</template>
