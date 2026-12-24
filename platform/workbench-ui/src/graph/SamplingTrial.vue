<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {configForPage} from './configuration-wire.js';
import {verdictLabel} from './trial-report.js';
import {observedValues} from './sampling-trial.js';

const props=defineProps({api:Object,draft:Object,fingerprint:String});
const {graphId,revision,graph}=props.draft;
const base={graphRevision:revision,planFingerprint:props.fingerprint};
const dialog=ref(null),error=ref(''),pending=shallowRef(null),result=shallowRef(null);
const input=ref(JSON.stringify({
  base,candidate:null,selectedNodeId:null,startMillis:0,endMillis:10000,captureLimit:512,
  rows:[{sourceNodeId:graph.nodes.find(n=>n.operatorType==='asset.input').nodeId,assetId:'',atMillis:1000,values:{}}],
  simulatedPoints:[],preview:null,expectations:[]
},null,2));
const comparisons={SAME:'窗口内观察一致',DIFFERENT:'窗口内观察有差异',INCONCLUSIVE:'对比证据不足'};
const reports=computed(()=>result.value?[result.value.base,result.value.candidate].filter(Boolean):[]);

// 输入变化和离开当前已保存计划都撤销展示权。隔离样本不作为模板审阅记录。
function reset(){
  pending.value?.abort();
  pending.value=null;
  result.value=null;
  error.value='';
}
watch(input,reset,{flush:'sync'});
onBeforeUnmount(reset);
async function run(){
  reset();
  let request;
  try{request=configForPage(input.value);}
  catch{error.value='请检查 JSON 格式、重复字段和数值精度，样本最多 64 KiB。';return;}
  if(request.base?.graphRevision!==revision||request.base.planFingerprint!==base.planFingerprint){
    error.value='基准修订或计划指纹与当前规则不符。';return;
  }
  const task=new AbortController();
  pending.value=task;
  try{
    const reply=await props.api.samplingTrial(graphId,request,task.signal);
    if(pending.value===task)result.value=reply;
  }catch(e){
    if(pending.value===task)error.value=e.code==='RESPONSE_INVALID'?'无法核对本次样本和报告。':
      '试算未完成，请检查输入、修订、取样权限和服务状态。'+(e.code??'');
  }finally{
    if(pending.value===task)pending.value=null;
  }
}
</script>

<template>
  <button class="secondary" @click="dialog.showModal()">采样隔离试算</button>
  <Teleport to="body">
    <dialog ref="dialog" aria-label="采样隔离试算" @close="reset">
      <header><h2>采样隔离试算 · R{{revision}}</h2><button class="secondary" @click="dialog.close()">关闭</button></header>
      <p>从空状态运行，不写正式测点或发送到目标。报告只覆盖本次窗口。</p>
      <details :open="!result">
        <summary>样本与预期</summary>
        <p>在 rows 填写资产和角色值，或清空 rows 并在 preview 指定授权取样范围。expectations 留空时只观察。</p>
        <p>整图最多 60 秒、128 条。指定 selectedNodeId 只执行到该节点。对比时在 candidate 填写另一修订和指纹，最多 15 秒、32 条。</p>
        <label>试算请求 JSON<textarea v-model="input" rows="10" spellcheck="false" maxlength="65536"></textarea></label>
      </details>
      <button class="primary" :disabled="!!pending" @click="run">{{pending?'正在试算…':'开始试算'}}</button>
      <p v-if="error" role="alert">{{error}}</p>
      <section v-if="result" aria-label="隔离报告">
        <p role="status"><strong>{{comparisons[result.comparison]??verdictLabel[result.base.status]}}</strong>
          · {{result.fixture.rows.length}} 条输入 · ({{result.fixture.startMillis}}, {{result.fixture.endMillis}}] ms
          · {{result.base.evidence.selectedNodeId?'仅到 '+result.base.evidence.selectedNodeId:'整图'}}</p>
        <article v-for="report in reports" :key="report.evidence.runScope">
          <h3>R{{report.version.graphRevision}} · {{verdictLabel[report.status]}}</h3>
          <p>{{report.evidence.nodes.length}} 个节点 · 捕获 {{report.evidence.observations.length}} / {{report.evidence.total}} 条
            <strong v-if="!report.complete">{{report.evidence.truncated?'明细已截断':'观察覆盖不足'}}</strong></p>
          <div class="scroll" v-if="report.assertions.length">
            <table>
              <thead><tr><th>节点 / 对象</th><th>端口字段</th><th>预期次数</th><th>实测次数</th><th>断言</th></tr></thead>
              <tbody><tr v-for="({expectation:e,observedOccurrences,status},i) in report.assertions" :key="i">
                <td>{{e.nodeId}} / {{e.objectId}}</td><td>{{e.port}}.{{e.field}}</td>
                <td>{{e.expectedOccurrences}}<small v-if="e.expectedValues">{{e.expectedValues.join(' · ')}}</small></td>
                <td><span>{{observedOccurrences}}</span><small v-if="e.expectedValues">{{observedValues(
                  report.evidence.observations,result.fixture.startMillis,e).join(' · ')}}</small></td>
                <td>{{verdictLabel[status]}}</td>
              </tr></tbody>
            </table>
          </div>
          <details><summary>查看隔离身份、观察范围与逐条结果</summary><pre>{{JSON.stringify(report,null,2)}}</pre></details>
        </article>
      </section>
    </dialog>
  </Teleport>
</template>

<style scoped>
dialog{width:min(880px,96vw);max-height:90dvh;padding:clamp(16px,3vw,28px);background:var(--surface);color:var(--ink);border:1px solid var(--line);border-radius:12px}
dialog::backdrop{background:#06162b88}
header{display:flex;align-items:center;justify-content:space-between;gap:12px}
h2,h3{margin:0}
article{border-top:1px solid var(--line);padding:16px 0}
summary{cursor:pointer;color:var(--cyan);margin:12px 0}
textarea,pre{display:block;width:100%;font:13px/1.5 Consolas,monospace;overflow:auto;max-height:40vh}
textarea{resize:vertical;margin:8px 0 16px}
.scroll{overflow:auto}
table{width:100%;border-collapse:collapse;text-align:left;font-variant-numeric:tabular-nums;white-space:nowrap}
th{color:var(--muted);background:var(--raised)}
td small{display:block;white-space:normal;color:var(--muted);max-width:190px}
td,th{border-bottom:1px solid var(--line);padding:8px}
[role=alert]{color:var(--red)}
article strong{color:var(--amber)}
</style>
