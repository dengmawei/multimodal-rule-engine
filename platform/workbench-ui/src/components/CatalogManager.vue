<script setup>
import {ref,shallowRef,watch,computed} from 'vue';
import {CatalogManagement} from '../catalog/catalog-management.js';
import {LatestRead} from '../catalog/latest-read.js';
import {restriction,selectionLabels,versionActions} from '../catalog/package-reference.js';
const props=defineProps(['api','space','item','catalogCurrent','access']);const emit=defineEmits(['changed']);
const model=new CatalogManagement(props.api,props.space),operation=shallowRef(null),reason=ref(''),confirmed=ref(false),busy=ref(false),error=ref('');
const resources=ref(null),history=ref([]),next=ref(null),report=ref(null),reportAttempt=ref(''),lookupKind=ref('remove'),lookupId=ref('');
const historyRead=new LatestRead(),reportRead=new LatestRead();
const labels={disable:'禁用',revalidate:'重验启用',remove:'移除'};
const decisions={LIST:'审核并上架',RECOMMEND:'设为推荐版本',RESTRICT:'禁止新引用'};
const statusLabels={DRAINING:'移除处理中：等待引用与验证资源释放',DELETING:'移除处理中：核验原包材料删除',REMOVED:'材料已清理；移除墓碑保留',SUCCEEDED:'操作已完成'};
const removalAccepted=computed(()=>operation.value?.kind==='remove'&&operation.value?.receipt?.packageDigest===props.item?.packageDigest);
const canManage=computed(()=>props.access?.manage===true&&props.item&&props.catalogCurrent&&!busy.value
  &&!removalAccepted.value&&confirmed.value&&reason.value.trim().length>0&&operation.value?.phase!=='UNKNOWN');
const currentAttempt=computed(()=>resources.value?.attemptId&&resources.value.catalogGeneration===props.item?.catalogGeneration);
function mayRun(kind){
  if(!canManage.value)return false;
  const state=props.item.state;
  if(kind==='disable')return state==='AVAILABLE';
  if(kind==='remove')return ['AVAILABLE','DISABLED','REJECTED'].includes(state);
  if(kind==='revalidate')return currentAttempt.value&&resources.value.resourcesReleased&&['DISABLED','REJECTED'].includes(state);
  return currentAttempt.value&&versionActions(props.item).includes(kind);
}
function sync(){operation.value=model.current?{...model.current}:null;}
async function refreshHistory(append=false){const item=props.item;if(!item)return;const cursor=append?next.value:null;
  await historyRead.run(()=>Promise.all([model.resources(item.operationId),model.history(item.operationId,cursor)]),([r,h])=>{
    resources.value=r;history.value=append?[...history.value,...h.items]:h.items;next.value=h.nextAfter;
  },e=>{error.value=e.code??e.message;});}
watch(()=>props.item,()=>{historyRead.invalidate();reportRead.invalidate();resources.value=null;history.value=[];next.value=null;report.value=null;reportAttempt.value='';confirmed.value=false;reason.value='';error.value='';void refreshHistory();},{immediate:true});
async function run(kind){
  if(!mayRun(kind))return;
  busy.value=true;error.value='';
  try{
    // 固定当前展示的目录代次；不会自动用较新代次重试管理员的旧意图。
    const version=Object.hasOwn(decisions,kind);
    const promise=version
      ?model.decide(kind,props.item,reason.value,props.access.actorId,resources.value.attemptId)
      :model.submit(kind,props.item,reason.value,resources.value?.attemptId);
    sync();await promise;sync();
    if(!version){lookupKind.value=kind;lookupId.value=model.current.requestId;}
    confirmed.value=false;emit('changed');
  }catch(e){error.value=e.code??e.message;}finally{busy.value=false;}}
async function retryDecision(){
  if(busy.value||!props.access?.manage)return;
  busy.value=true;error.value='';
  try{
    const pending=model.retryDecision();sync();await pending;sync();emit('changed');
  }catch(e){error.value=e.code??e.message;}finally{busy.value=false;}
}
async function query(restore=false){if(busy.value)return;busy.value=true;error.value='';
  try{const promise=restore?model.restore(lookupKind.value,lookupId.value):model.query();sync();await promise;sync();await refreshHistory();emit('changed');}
  catch(e){error.value=e.code??e.message;}finally{busy.value=false;}}
async function showReport(attempt){const item=props.item;report.value=null;reportAttempt.value=attempt;
  await reportRead.run(()=>model.report(item.operationId,attempt),value=>{report.value=value;},e=>{error.value=e.code??e.message;});}
</script>
<template>
  <section class="catalog-manager" aria-label="算子包管理">
    <h2>算子包管理</h2><p class="muted">管理操作需要当前空间的管理权限，由服务端验证。请求接纳、验证完成和资源释放是不同事实。</p>
    <template v-if="item"><h3>{{ item.displayName||item.packageId }} · v{{item.packageVersion}}</h3><p class="small mono">{{ item.packageDigest }} · 目录代次 {{ item.catalogGeneration }}</p>
      <p v-if="restriction(item)" class="notice">{{restriction(item)}}，无法新建引用。请核对版本、验证记录与报告。</p>
      <p v-else-if="item.selection">{{selectionLabels[item.selection]}}。推荐版本仅用于选包提示，禁止新引用会保留现有节点。</p>
      <p v-if="!catalogCurrent" role="status">当前目录代次待确认。可刷新目录或查询原请求。</p>
      <p v-if="!access?.manage" class="notice">你可以查看验证历史。禁用、重验和移除需要本空间的包管理权限。</p>
      <template v-else>
      <label>操作原因 <input v-model="reason" aria-label="操作原因" maxlength="512" :disabled="busy"></label>
      <label class="management-confirm"><input v-model="confirmed" type="checkbox" :disabled="busy">我确认操作当前空间的此包；移除后同一摘要不能直接重新安装，历史证据与墓碑保留。</label>
      <div class="management-actions">
        <button v-for="action in versionActions(item)" :key="action" :disabled="!mayRun(action)" @click="run(action)">{{decisions[action]}}</button>
        <button :disabled="!mayRun('disable')" @click="run('disable')">禁用算子包</button>
        <button :disabled="!mayRun('revalidate')" @click="run('revalidate')">重验并启用</button>
        <button :disabled="!mayRun('remove')" @click="run('remove')">移除算子包</button>
      </div>
      </template>
      <p v-if="resources" data-testid="validation-resources">当前验证 {{ resources.attemptId||'尚未分配' }} · {{ resources.phase }} · {{ resources.resourcesReleased?'验证资源已释放':'验证资源尚未确认释放' }}</p>
      <button :disabled="busy" @click="refreshHistory()">刷新验证历史</button>
      <ul><li v-for="row in history" :key="row.attemptId"><span class="mono">{{ row.attemptId }}</span> · {{ row.outcome||row.phase }} · {{ row.resourcesReleased?'已释放':'未确认释放' }} <button @click="showReport(row.attemptId)">查看本次报告</button></li></ul>
      <button v-if="next" @click="refreshHistory(true)">更多验证历史</button>
      <details v-if="report" open><summary>验证报告 {{ reportAttempt }}（不代表当前目录可用）</summary><pre>{{ JSON.stringify(report,null,2) }}</pre></details>
    </template>
    <p v-else>选择目录中的“管理”查看包与验证代次；已移除包可凭原请求查询。</p>
    <div v-if="operation" class="notice" data-testid="management-operation"><strong>{{ decisions[operation.action]||labels[operation.kind] }} · {{ operation.phase==='UNKNOWN'?'结果未知，请核对原请求':operation.phase==='REJECTED'?'请求未完成':operation.phase==='CONFIRMED'?'服务端已确认接纳':'处理中' }}</strong>
      <p>原请求：<code data-testid="management-request">{{ operation.requestId }}</code></p>
      <p class="small mono">作用对象：{{ operation.receipt?.packageDigest||operation.item?.packageDigest||operation.receipt?.operationId||'等待原请求确认' }}</p>
      <p v-if="operation.kind==='version'">验证尝试 {{operation.attempt}} · 目录代次 {{operation.item.catalogGeneration}} · {{operation.body.reason}}</p>
      <p v-else-if="operation.receipt">最近一次确认：{{ statusLabels[operation.receipt.status]||'重验请求已接纳，请查询验证历史及当前目录状态' }}</p>
      <p v-if="operation.receipt?.pendingCode">等待原因：{{ operation.receipt.pendingCode }}</p><p v-if="operation.error" role="alert">{{ operation.error }}；权限或代次冲突请核对后再操作，结果未知不能视为失败。</p>
      <button v-if="operation.kind!=='version'" :disabled="busy" @click="query()">查询管理原操作</button>
      <button v-else-if="operation.phase==='UNKNOWN'&&access?.manage" :disabled="busy" @click="retryDecision">按原请求重试版本操作</button>
    </div>
    <div class="management-lookup"><label>原操作类型 <select v-model="lookupKind" :disabled="busy"><option value="disable">禁用</option><option value="revalidate">重验启用</option><option value="remove">移除</option></select></label>
      <label>原请求 ID <input v-model="lookupId" aria-label="原请求 ID" :disabled="busy" maxlength="128"></label><button :disabled="busy||!lookupId" @click="query(true)">按原请求查询</button>
      <p class="small muted">请保留原请求 ID。工作台重载后重新登录查询；不会自动重发修改请求。</p></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>
<style scoped>
.catalog-manager{grid-column:1/-1;background:var(--surface);padding:24px;border:1px solid var(--line);border-radius:12px;margin-top:16px;min-width:0}.catalog-manager pre{max-height:280px;overflow:auto;white-space:pre-wrap}.management-actions,.management-lookup{display:flex;flex-wrap:wrap;gap:12px;align-items:center;margin:16px 0}.management-confirm{display:flex;gap:8px;align-items:center;margin:12px 0}.management-confirm input{width:auto}.catalog-manager li{margin:8px 0}.catalog-manager code,.mono{overflow-wrap:anywhere}.catalog-manager button{padding:8px 12px}
</style>
