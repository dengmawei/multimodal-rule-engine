<script setup>
import {computed,onBeforeUnmount,ref,watch} from 'vue';

const props=defineProps({api:Object,draft:Object,preview:Object,fingerprint:String});
const dialog=ref(null),selected=ref(''),report=ref(null),error=ref(''),busy=ref(false);
const source=ref(`{"deviceId":"D1","timestamp":1767225600000,"properties":{"de":10,"nde":41}}
{"deviceId":"D2","timestamp":1767225600000,"properties":{"de":40,"nde":42}}
{"deviceId":"D1","timestamp":1767225605000,"properties":{"de":20,"nde":43}}
{"deviceId":"D1","timestamp":1767225609000,"properties":{"de":30,"nde":44}}`);
const messages=computed(()=>source.value.split(/\r?\n/).filter(line=>line.trim()));
const stage=computed(()=>props.preview.rows.findIndex(row=>row.node.nodeId===selected.value));
const showMean=computed(()=>stage.value!==0&&stage.value!==1);
const showOutput=computed(()=>stage.value===-1||stage.value===3);
const failures={
  TRIAL_INPUT_LIMIT:'请输入 1 至 32 条报文，每条最多 4096 字节。',
  TRIAL_MESSAGE_INVALID:'请检查设备标识、毫秒时间戳及流声明的全部属性。',
  EVENT_TIME_REGRESSION:'采样时间发生倒退，请按事件时间排序。',
  GRAPH_REVISION_CONFLICT:'规则已有新修订，请重新打开。',
  GRAPH_PLAN_CHANGED:'计划或授权已变化，请重新核对快照和算子版本。',
  FORBIDDEN:'请确认具备调试和样本读取权限。'
};
let pending;
function reset(){
  pending?.abort();
  pending=null;
  busy.value=false;
  report.value=null;
  error.value='';
}
watch([selected,source],reset);
onBeforeUnmount(reset);

async function run(){
  reset();
  if(!messages.value.length||messages.value.length>32){error.value=failures.TRIAL_INPUT_LIMIT;return;}
  const controller=new AbortController();
  pending=controller;
  busy.value=true;
  try{
    const result=await props.api.pointTrial(props.draft.graphId,{
      graphRevision:props.draft.revision,planFingerprint:props.fingerprint,
      selectedNodeId:selected.value||null,messages:messages.value
    },controller.signal);
    if(pending!==controller)return;
    const {group,input}=props.preview;
    if(result.snapshotDigest!==input.snapshot.contentDigest||result.groupId!==group.groupId
      ||result.steps.some(step=>{
        const members=step.members.map(item=>item.assetId);
        const expected=stage.value===0||!step.reading?[]:group.members;
        return members.length!==expected.length||expected.some(id=>!members.includes(id))
          ||step.complete!==(members.length>0&&step.members.every(item=>item.status==='VALID'))
          ||(step.meanC!==null)!==(showMean.value&&step.complete)
          ||(step.output!==null)!==(showOutput.value&&step.complete);
      }))throw new Error('RESPONSE_INVALID');
    report.value=result;
  }catch(e){
    if(pending===controller)error.value=failures[e.code]||'试算未完成，请核对权限与计划后重试。';
  }finally{
    if(pending===controller)busy.value=false;
  }
}
</script>

<template>
  <button class="secondary" @click="dialog.showModal()">隔离试算</button>
  <Teleport to="body">
    <dialog ref="dialog" aria-labelledby="trial-title" @close="reset">
      <header>
        <h2 id="trial-title">{{preview.group.groupId}} 均温试算</h2>
        <button class="secondary" @click="dialog.close()">关闭</button>
      </header>
      <p>规则 R{{draft.revision}} · 快照 R{{preview.input.snapshot.revision}} · 每次从空状态开始，不消费正式数据，不外发。</p>
      <details>
        <summary>编辑输入报文（{{messages.length}} 条）</summary>
        <label>每行一条 JSON，按采样时间排列。默认使用 D1、D2 示例。
          <textarea v-model="source" rows="5" :spellcheck="false" :disabled="busy"></textarea>
        </label>
      </details>
      <div class="controls">
        <label>执行范围
          <select v-model="selected" :disabled="busy">
            <option value="">整图</option>
            <option v-for="row in preview.rows" :key="row.node.nodeId" :value="row.node.nodeId">执行到{{row.label}}</option>
          </select>
        </label>
        <button class="primary" :disabled="busy" @click="run">{{busy?'正在试算…':'开始试算'}}</button>
      </div>
      <p v-if="error" role="alert">{{error}}</p>
      <section v-if="report" data-testid="trial-report">
        <p role="status">{{report.steps.length}} 条报文
          <template v-if="stage!==0"> · {{report.steps.filter(s=>s.complete).length}} 个完整集合</template>
          <template v-if="showOutput"> · 拟输出 {{report.steps.filter(s=>s.output).length}} 次</template>
        </p>
        <div class="scroll" tabindex="0" aria-label="逐条采样明细">
          <table>
            <thead><tr>
              <th>位置 / 原始采样</th>
              <template v-if="stage!==0">
                <th v-for="asset in preview.group.members" :key="asset">{{asset}} · 采样时间（ms）</th>
                <th>关联集合</th>
              </template>
              <th v-if="showMean">均温</th>
              <th v-if="showOutput">拟输出</th>
            </tr></thead>
            <tbody>
              <tr v-for="step in report.steps" :key="step.position">
                <td>
                  <details>
                    <summary>#{{step.position}} <template v-if="step.reading">{{step.reading.deviceId}}.{{step.reading.pointCode}} {{step.reading.temperature}} ℃</template><template v-else>设备不在快照内</template></summary>
                    <template v-if="step.reading">{{step.reading.businessPointId}} · {{step.reading.sampleTime}} ms</template>
                    <pre>{{step.raw}}</pre>
                  </details>
                </td>
                <td v-if="!step.reading&&stage!==0" :colspan="preview.group.members.length+1">未参与关联</td>
                <template v-if="step.reading&&stage!==0">
                  <td v-for="asset in preview.group.members" :key="asset">
                    <template v-for="m in step.members.filter(item=>item.assetId===asset)" :key="m.assetId">
                      <span v-if="!m.sample" class="waiting">尚未采样</span>
                      <template v-else>
                        <strong :class="{fresh:m.sample.position===step.position}">{{m.sample.temperature}} ℃</strong>
                        <span class="muted"> #{{m.sample.position}}</span>
                        <span v-if="m.status==='EXPIRED'" class="waiting"> 已过期</span>
                        <small>{{m.sample.sampleTime}}</small>
                      </template>
                    </template>
                  </td>
                  <td>{{step.complete?'全员有效':'等待补齐'}}</td>
                </template>
                <td v-if="showMean"><strong v-if="step.meanC!==null">{{step.meanC}} ℃</strong><span v-else>—</span></td>
                <td v-if="showOutput">
                  <template v-if="step.output">
                    <span v-for="target in step.output.targets" :key="target.id">{{target.id}} R{{target.bindingRevision}} · {{step.output.meanC}} ℃</span>
                  </template>
                  <span v-else>—</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="muted"># 为本次试算的输入位置。展开首列可核对原始报文。</p>
      </section>
    </dialog>
  </Teleport>
</template>

<style scoped>
dialog{width:min(980px,96vw);max-height:90dvh;padding:clamp(14px,3vw,28px);background:var(--surface);color:var(--ink);border:1px solid var(--line);border-radius:12px}
dialog::backdrop{background:#06162b88}
header,.controls{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
header{justify-content:space-between}
h2{margin:0;font-size:1.35rem}
.controls{margin:16px 0 0}
select{margin-left:8px}
summary{cursor:pointer;color:var(--cyan)}
textarea,pre{font:13px/1.6 Consolas,monospace;white-space:pre-wrap;overflow-wrap:anywhere}
textarea{width:100%;resize:vertical}
pre{max-width:220px}
.scroll{overflow:auto}
table{width:100%;border-collapse:collapse;text-align:left;font-variant-numeric:tabular-nums;white-space:nowrap}
th{background:var(--raised);color:var(--muted);font-size:.9rem}
td,th{border-bottom:1px solid var(--line);padding:12px 10px}
td small,td:last-child>span{display:block}
small{color:var(--muted);font-size:.9rem}
.fresh{color:var(--cyan)}
.waiting{color:var(--amber)}
[role=alert]{color:var(--red)}
</style>
