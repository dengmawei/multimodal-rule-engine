<script setup>
import {computed,onBeforeUnmount,ref,shallowRef} from 'vue';
import {useWorkspace} from './workspace.js';
import {GraphApi} from '../api/graph-api.js';
import {LatestRead} from '../catalog/latest-read.js';
import {draftKey} from '../home/visits.js';
import {readFailure} from '../shared/interaction.js';
import SignalIcon from '../components/SignalIcon.vue';

const props=defineProps({visits:{type:Object,required:true},editor:Object,hasRuns:Boolean});
const emit=defineEmits(['denied']);
const {access,client,space,signal,navigate}=useWorkspace();
const {recent,pins,temporary,pinned,toggle,limit,search,favorites}=props.visits;
const api=new GraphApi(client,space);
const latest=new LatestRead();
const reading=ref(false),message=ref('');
const summaries=shallowRef(new Map());
const steps=[
  ['ingress','查看数据接入','核对来源、数据流和采集点。'],
  ['assets','查看业务资产','确认机组成员和测点绑定。'],
  ['graph',access.graphWrite?'编排规则':'查看规则',access.graphWrite?'连接算子，预览并保存草稿。':'按名称查找已保存的规则与节点。']
];
function refresh(){
  const ids=new Set([...recent.value,...pins.value].map(row=>row.graph));
  reading.value=true;
  message.value='';
  // 同一规则的多个收藏只核对一次。未获服务确认的本地引用不参与展示和搜索。
  void latest.run(()=>Promise.all([...ids].map(async graph=>{
    try{
      const saved=await api.get(graph);
      return {graph,title:saved.title,revision:saved.revision,nodes:saved.graph.nodes.map(n=>n.nodeId)};
    }catch(error){
      return {graph,denied:readFailure(error)==='DENIED'||error.status===404};
    }
  })),results=>{
    if(signal.aborted)return;
    const verified=new Map();
    for(const result of results){
      if(result.denied){
        search.value='';
        emit('denied',result.graph);
        message.value='部分规则已移除或无权访问，已清除相关记录。';
      }else if(result.revision)verified.set(result.graph,result);
      else message.value='部分规则暂时无法核对，当前状态未知。请重试。';
    }
    summaries.value=verified;
    reading.value=false;
  },()=>{summaries.value=new Map();reading.value=false;message.value='暂时无法读取访问记录，当前状态未知。请重试。';});
}
refresh();
onBeforeUnmount(()=>latest.invalidate());
const rows=computed(()=>{
  const term=search.value.trim().toLowerCase();
  return (favorites.value?pins.value:recent.value).flatMap(target=>{
    const saved=summaries.value.get(target.graph);
    if(!saved||![saved.title,target.graph,target.node].some(s=>s?.toLowerCase().includes(term)))return [];
    const cached=props.editor?.currentGraph===target.graph&&props.editor?.currentRevision===target.revision;
    const missing=target.node&&!(cached?props.editor.referenceTarget(target.node):saved.nodes.includes(target.node));
    const changed=saved.revision!==target.revision;
    return [{target,saved,cached,missing,changed}];
  });
});
const hasVisits=computed(()=>summaries.value.size>0);
</script>
<template>
  <main class="entry-page">
    <div class="home-heading">
      <h1>工作台首页</h1>
      <div class="home-tools">
        <slot name="tools"/>
        <button class="text-button" @click="navigate('catalog')"><SignalIcon name="box"/>查看可用算子</button>
      </div>
    </div>
    <slot name="impact"/>
    <slot v-if="hasRuns&&!hasVisits"/>
    <section v-if="!hasVisits&&!reading&&!message" class="guide">
      <h2>先核对数据来源与资产</h2>
      <p v-if="!access.graphWrite">规则只读。数据接入和业务资产按各自授权操作。</p>
      <ol>
        <li v-for="[view,title,description] in steps" :key="view">
          <button @click="navigate(view,{})"><SignalIcon :name="view"/>
            <span><strong>{{title}}</strong><small>{{description}}</small></span>
            <SignalIcon name="arrow"/>
          </button>
        </li>
      </ol>
    </section>
    <section class="drafts" aria-label="草稿访问记录">
      <div class="home-heading">
        <h2>{{access.graphWrite?'继续编辑':'浏览草稿'}}</h2>
        <button class="text-button" @click="navigate('graph')">进入画布 <SignalIcon name="arrow"/></button>
      </div>
      <div class="filters">
        <button :aria-pressed="!favorites" @click="favorites=false">最近访问</button>
        <button :aria-pressed="favorites" @click="favorites=true">我的收藏</button>
        <input v-if="hasVisits" type="search" aria-label="查询访问记录" v-model="search" placeholder="规则名称、ID 或节点">
      </div>
      <p v-if="temporary" role="status">本地存储不可用，记录仅在本次会话中保留。</p>
      <p v-if="message" role="alert">{{message}} <button class="text-button" @click="refresh">重新核对</button></p>
      <p v-if="reading" role="status">正在核对规则权限与修订…</p>
      <p v-else-if="!rows.length&&!message" class="empty">{{search.trim()?'没有匹配的规则或节点。':favorites?'在最近访问中收藏规则，即可保留该修订和节点。':'还没有访问记录。打开规则后，可从这里回到上次查看的节点。'}}</p>
      <div v-for="{target,saved,cached,missing,changed} in rows" :key="draftKey(target)" class="draft">
        <div>
          <strong>{{saved.title}}</strong>
          <small>{{target.graph}} · 草稿修订 {{target.revision}} <template v-if="target.node">· 节点 {{target.node}}</template></small>
          <p v-if="changed" class="warning">服务端已更新至修订 {{saved.revision}}。{{cached?'请先比较差异，本地修改会保留。':'原修订已失效，请核对后打开最新修订。'}}</p>
          <p v-else-if="missing" class="warning">原节点已失效，请重新选择。</p>
        </div>
        <div class="actions">
          <button class="text-button" :aria-pressed="pinned(target)" :disabled="!pinned(target)&&pins.length>=limit"
            @click="toggle(target)">{{pinned(target)?'取消收藏':'收藏'}}</button>
          <button v-if="(changed&&!cached)||missing" @click="navigate('graph',{graph:target.graph,revision:saved.revision})">打开修订 {{saved.revision}}</button>
          <button v-else class="primary" @click="navigate('graph',target)">{{changed?'比较修订':target.node?'定位节点':'打开草稿'}}</button>
        </div>
      </div>
      <small v-if="pins.length>=limit">已收藏 {{limit}} 项，取消一项后可继续收藏。</small>
    </section>
    <slot v-if="!hasRuns||hasVisits"/>
  </main>
</template>
<style scoped>
.entry-page{max-width:1320px;padding:var(--gap);margin:auto;overflow-wrap:anywhere}
.home-heading,.filters,.draft,.guide button{display:flex;align-items:center;gap:10px}
.home-heading,.draft{justify-content:space-between}
.home-heading{margin-bottom:var(--row)}
.home-heading h1{flex:none}
.home-tools{display:flex;align-items:center;flex-wrap:wrap;justify-content:flex-end;gap:4px}
.home-tools button{white-space:nowrap}
h1,h2,p{margin:0}
h1{font-size:22px}
p,small{color:var(--muted)}
small{display:block;font-size:13px;margin-top:3px}
.guide,.drafts{background:var(--surface);border:1px solid var(--line);border-radius:8px;padding:var(--gap);margin-bottom:var(--gap)}
.guide{background:var(--tint);border-color:transparent}
.guide h2{margin-bottom:6px}
ol{list-style:none;margin:var(--gap) 0 0;padding:0;display:flex}
li{flex:1;min-width:0;position:relative}
li+li{padding-left:var(--gap)}
li+li:before{content:"";position:absolute;top:50%;left:0;width:var(--gap);border-top:2px solid var(--cyan)}
.guide button{width:100%;height:100%;text-align:left;background:var(--surface);padding:16px;justify-content:flex-start}
.guide svg{flex:none;color:var(--cyan)}
.guide svg:last-child{margin-left:auto}
.filters{flex-wrap:wrap;gap:4px;margin-bottom:var(--row)}
.filters button{background:transparent;border:0;padding:6px 12px}
.filters [aria-pressed=true]{background:var(--tint);font-weight:700;color:var(--cyan)}
.filters input{margin-left:auto;width:260px}
.draft,.empty{border-top:1px solid var(--line);padding-top:var(--row)}
.draft+.draft{margin-top:var(--row)}
.actions{flex-shrink:0}
.warning{margin-top:6px;color:var(--amber)}
@media(max-width:880px){
  ol,.draft{flex-direction:column;align-items:stretch}
  li+li{padding:12px 0 0}
  li+li:before{top:0;left:28px;height:12px;width:0;border-left:2px solid var(--cyan)}
  .guide button{padding:9px 16px}
  .filters input{width:100%;margin-top:6px}
  .actions{justify-content:flex-end}
}
</style>
