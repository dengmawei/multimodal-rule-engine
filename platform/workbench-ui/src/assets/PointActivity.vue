<script setup>
import {computed,ref,shallowRef,watch} from 'vue';
import {identity} from '../preview/wire-values.js';
import {readFailure} from '../shared/interaction.js';
import {pointDetail,sources,modes,states} from './point-activity.js';
import ImpactPath from '../graph/outputs/ImpactPath.vue';
const props=defineProps({api:Object,asset:Object,point:Object,directoryRevision:String});
defineEmits(['close']);
const data=shallowRef(null),error=ref(''),refresh=ref(0);
const activity=computed(()=>data.value?.activity);
const paused=s=>['GAP','RETENTION'].includes(s.state);
watch(()=>[props.asset,props.point,props.directoryRevision,refresh.value],async(_,previous,onCleanup)=>{
  const task=new AbortController();
  onCleanup(()=>task.abort());
  data.value=null;
  error.value='';
  const {api,directoryRevision}=props;
  const key={assetId:identity(props.asset.assetId),businessPointId:identity(props.point.businessPointId)};
  try{
    const path=api.base+'/instances/'+key.assetId+'/points/'+key.businessPointId+'/dependencies';
    const row=await api.client.checked(api.client.call(path,'GET',null,task.signal),
      value=>pointDetail(value,api.space,key,directoryRevision));
    if(!task.signal.aborted)data.value=row;
  }catch(cause){
    if(!task.signal.aborted)error.value=readFailure(cause)==='DENIED'?'无权访问测点详情。':
      '状态未知。请刷新资产目录，核对当前修订与观测服务。';
  }
},{immediate:true});
</script>
<template>
  <section class="activity" aria-label="测点影响与订阅">
    <header>
      <div><small>{{asset.name}} / {{asset.assetId}} · 目录 R{{directoryRevision}}</small>
        <h2>{{point.name}} · {{point.businessPointId}}</h2></div>
      <button :disabled="!data&&!error" @click="refresh++">重查测点</button>
      <button @click="$emit('close')">关闭</button>
    </header>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-else-if="!data" role="status">正在核对来源与订阅进度…</p>
    <template v-else>
      <p>{{sources[data.source]}} <span v-if="data.bindingRevision">· 绑定 R{{data.bindingRevision}}</span></p>
      <p v-if="data.restricted">当前权限不显示影响路径和订阅明细。</p>
      <template v-else>
        <template v-if="activity">
          <p v-if="activity.invalidReason" class="invalid" role="alert">已失效 · {{activity.invalidReason}}
            <span v-if="activity.cause"> · 来自 {{activity.cause.assetId}} / {{activity.cause.businessPointId}}</span>
            · 最近值已撤销</p>
          <strong v-else>最近有效值　{{activity.value}} {{point.unit}}</strong>
          <p>原时间 {{activity.sampleTime}} · 事件 {{activity.eventId}} · 位置 {{activity.position}}</p>
          <small>观测时间 {{activity.observedAt}} · 持有代次 {{activity.epoch}} · 序号 {{activity.sequence}}</small>
        </template>
        <p v-else class="unknown">运行状态未知 · 暂无该绑定修订的提交证据，订阅次数未知。</p>
        <div v-for="(title,key) in {upstream:'上游来源',downstream:'下游影响'}" :key="key">
          <h3>{{title}} · {{data[key].length}}</h3>
          <ImpactPath v-if="data[key].length" :edges="data[key]"/>
        </div>
        <template v-if="activity">
          <h3>订阅进度</h3>
          <p v-if="!activity.subscriptions.length">暂无订阅确认记录。</p>
          <div v-for="s in activity.subscriptions" :key="s.id" class="reader" :class="{unknown:paused(s)}">
            <b>{{modes[s.mode]}} · {{s.id}}</b>
            <span>起点 {{s.startAfter}} → 已确认 {{s.confirmed}}</span>
            <strong>有效 {{s.count}} 次 · 失效 {{s.invalidations}} 次</strong>
            <span>{{states[s.state]}}<template v-if="s.mode==='RESTORED'"> · 补读 {{s.recovered}} 次</template></span>
            <span v-if="paused(s)" class="gap">仅核对至 {{s.verifiedThrough}}，请补齐后从原进度接续。</span>
          </div>
          <small>按当前观测窗口内连续确认的位置计数。首次初始化不触发，恢复补读不重发目标。</small>
        </template>
      </template>
    </template>
  </section>
</template>
<style scoped>
.activity{overflow-wrap:anywhere;container-type:inline-size}
header{display:flex;align-items:center;flex-wrap:wrap;gap:8px;border-bottom:1px solid var(--line);padding-bottom:12px}
header div{flex:1 1 260px}
h2,h3{margin:6px 0;font-size:18px}
h3{font-size:15px;margin-top:16px}
small{color:var(--muted)}
.reader{display:grid;grid-template-columns:1fr 1.35fr 1.2fr 1fr;gap:8px;padding:10px 6px;border-top:1px solid var(--line)}
.gap{grid-column:1/-1}
.unknown{color:var(--amber);background:var(--warning);padding:10px}
.invalid{color:var(--red);background:var(--critical);padding:10px}
@container(max-width:660px){.reader{grid-template-columns:1fr 1fr}}
@container(max-width:420px){
  .reader{grid-template-columns:1fr 1.3fr;gap:3px;padding:6px 0;font-size:13px}
  header div{flex-basis:100%}
  h2{font-size:16px}
  p{margin:6px 0}
}
</style>
