<script setup>
import {onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {identity} from '../preview/wire-values.js';
import {currentManaged,lookupManaged,operations} from './managed-runs.js';

const props=defineProps({api:Object});
const rule=ref(''),run=ref(''),request=ref('');
const busy=ref(false),current=shallowRef(null),decision=shallowRef(null);
const error=ref(''),pending=ref('');
let task;
function clear(){
  task?.abort();
  task=null;
  busy.value=false;
  decision.value=current.value=null;
  error.value=pending.value='';
}
watch([rule,run,request,()=>props.api],clear,{flush:'sync'});
onBeforeUnmount(clear);
function toggle(event){
  if(!event.currentTarget.open)clear();
}
function denied(e){
  return e.status===401||e.status===403;
}
async function query(original){
  clear();
  const api=props.api,r=rule.value,id=run.value,key=request.value;
  try{
    identity(r);
    identity(id);
    if(original)identity(key);
  }catch{
    error.value='请核对规则、运行和原请求标识，仅支持字母、数字及 . _ : -。';
    return;
  }
  const {signal}=task=new AbortController();
  busy.value=true;
  try{
    // 历史决定与当前状态分别取证。查不到原意向或查询失败，不能从当前运行倒推原命令结果。
    if(original){
      try{
        const result=await lookupManaged(api,r,id,key,signal);
        if(signal.aborted)return;
        decision.value=result;
      }catch(e){
        if(signal.aborted)return;
        if(denied(e))throw e;
        pending.value=e.status===404&&e.code==='COMMAND_NOT_OBSERVED'
          ?'尚未观察到原命令，结果未知。请保留原请求号，不要重发。'
          :'原命令结果未知，请稍后用同一请求号查证。';
      }
    }
    const result=await currentManaged(api,r,id,signal);
    if(!signal.aborted)current.value=result;
  }catch(e){
    if(signal.aborted)return;
    if(denied(e)){
      clear();
      error.value='无权访问，已清除本次受管运行信息。';
    }else error.value=e.status===404&&e.code==='MANAGED_RUN_NOT_FOUND'
      ?'未找到受管运行，不能据此判断原命令结果。':'当前运行状态无法核对，请稍后重查。';
  }finally{
    if(!signal.aborted)busy.value=false;
  }
}
</script>

<template>
  <details class="managed-query" @toggle="toggle">
    <summary>受管运行与原命令查证</summary>
    <section aria-label="受管运行查证">
      <div class="fields">
        <label>规则标识<input v-model="rule" maxlength="128" autocomplete="off"></label>
        <label>运行标识<input v-model="run" maxlength="128" autocomplete="off"></label>
        <button :disabled="busy||!rule||!run" @click="query(false)">查询受管状态</button>
        <label>原请求号<input v-model="request" maxlength="128" autocomplete="off"></label>
        <button class="secondary" :disabled="busy||!rule||!run||!request" @click="query(true)">查证原意向</button>
      </div>
      <div role="status" aria-live="polite">
        <p v-if="busy">正在核对…</p>
        <p v-if="pending" class="obs-warning">{{pending}}</p>
        <p v-if="decision">
          原请求 {{decision.requestId}} · {{operations[decision.operation]}} · {{decision.accepted?'已确认':'已拒绝'}}
          <span v-if="decision.requestedVersion"> · 目标 {{decision.requestedVersion}}</span>
          · 申请修订 {{decision.requestedRevision}} · 决定时版本 {{decision.atDecision.activeVersion??'无'}}
          · 决定时修订 {{decision.atDecision.revision}}
        </p>
        <p v-if="error" class="obs-warning">{{error}}</p>
        <template v-if="current">
          <p>规则 {{rule}} · 运行 {{run}}</p>
          <p><strong>当前版本 {{current.activeVersion??'无'}} · 控制修订 {{current.revision}}</strong>
            <span v-if="current.interrupted" class="obs-warning"> · 计算已中断，原责任仍保留</span>
          </p>
          <p>授权范围 {{current.allowedOperations.map(op=>operations[op]).join('、')||'无操作'}}。接管原点不代表实时进度。</p>
          <article v-for="p in current.origins" :key="JSON.stringify([p.stage,p.partition])">
            <strong>{{p.stage}} / {{p.partition}}</strong> · 代次 {{p.epoch}} · 继承提交序号 {{p.inheritedSequence}}
            <span v-if="p.activeAlarms.length"> · 未恢复告警 {{p.activeAlarms.join('、')}}</span>
            <span v-if="p.openWindows.length"> · 未定稿窗口 {{p.openWindows.join('、')}}</span>
            <span v-if="p.pendingDelivery"> · 交付未结，缺少原尝试标识</span>
            <span v-if="p.pendingHandoff"> · 交接未结</span>
          </article>
        </template>
      </div>
      <p class="muted"><button disabled>确认受管命令</button> 未取得受信宿主准备的原意向，仅可查询。</p>
    </section>
  </details>
</template>

<style scoped>
.managed-query{margin:.65rem 0;padding:.7rem 1rem;border:1px solid var(--line);border-radius:.5rem;overflow-wrap:anywhere}
summary{cursor:pointer;color:var(--cyan);font-weight:600}
.fields{display:flex;flex-wrap:wrap;align-items:end;gap:.7rem;margin-top:1rem}
label{display:grid;gap:.3rem;max-width:100%}
input{width:13rem;max-width:100%;min-width:0}
article{border-top:1px solid var(--line);padding:.5rem 0}
p{margin:.6rem 0}
</style>
