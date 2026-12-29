<script setup>
import {computed,ref,watch} from 'vue';
import CommandConfirmation from '../shared/CommandConfirmation.vue';
import {seconds} from '../shared/window-evidence.js';
import {inspectScript} from './isolated-trial.js';

const props=defineProps({session:{type:Object,required:true}});
defineEmits(['locate']);
const view=computed(()=>props.session.state);
const plan=computed(()=>view.value.candidate);
const actions={sample:'接管读数',clock:'推进时钟',progress:'推进来源进度',cutoff:'按已收截止',restart:'模拟重启'};
const kind=ref('sample'),at=ref(0),sampled=ref(0),point=ref(''),reading=ref(''),missing=ref(false);
const source=ref(''),through=ref(0);
const lanes=computed(()=>kind.value==='cutoff'?plan.value?.cutoffs:plan.value?.trusted);
watch(lanes,list=>source.value=list?.[0]??'');
const cursor=computed(()=>inspectScript(view.value.steps.slice(0,view.value.position),plan.value));
const frozen=computed(()=>!view.value.allowed||view.value.loading
  ||['SUBMITTING','VERIFYING','UNCONFIRMED'].includes(view.value.command?.state.phase));
const sourceKey=input=>input?.sourceId??input?.businessPointId;
const unit=id=>plan.value.inputs.find(input=>sourceKey(input)===id)?.unit;

watch(plan,current=>{
  point.value=sourceKey(current?.inputs[0])??'';
  source.value=current?.trusted[0]??'';
  kind.value='sample';
  reading.value='';
  missing.value=false;
},{immediate:true});
watch(()=>view.value.steps,steps=>{
  at.value=sampled.value=(steps.at(-1)?.at??0)/1000;
},{immediate:true});

function append(){
  const next={kind:kind.value,at:Math.round(at.value*1000)};
  if(kind.value==='sample')Object.assign(next,{
    sampled:Math.round(sampled.value*1000),point:point.value,value:missing.value?null:reading.value
  });
  if(['progress','cutoff'].includes(kind.value))Object.assign(next,{source:source.value,through:Math.round(through.value*1000)});
  if(props.session.replace([...view.value.steps,next]))reading.value='';
}

function actionText(step){
  if(step.kind==='sample')return step.point+'　'+(step.value===null?'缺测':step.value+' '+unit(step.point));
  if(step.kind==='progress')return step.source+' → '+seconds(step.through);
  if(step.kind==='cutoff')return step.source+' 截止 '+seconds(step.through);
  return actions[step.kind];
}

const states={FINAL:'定稿',WAIT:'等待',START:'开始计时',CANCEL:'计时中断',FAILED:'失败',PARTIAL:'部分'};
function result(row){
  if(!row)return '无记录';
  const status=states[row.state]??row.state;
  if(row.unit==='power-integral'){
    const [member,start,end,quality,covered,missing,confirmed,full,reason]=row.value.split('|');
    const causes={NO_BASELINE:'无起始读数',CONFLICT:'同刻冲突',BAD_SAMPLE:'样本质量不合格',EXPIRED:'有效期届满'};
    const total=full==='UNAVAILABLE'?'完整量不可用 · '+causes[reason]:'完整量 '+full+' kWh';
    return member+' ['+start+', '+end+') 毫秒 · '+quality+' · 覆盖 '+covered+' 毫秒 · 缺测 '+missing
      +' 毫秒 · 确认量 '+confirmed+' kWh · '+total;
  }
  if(row.unit==='meter-report'){
    const [view,point,start,end,state,known,total]=row.value.split('|');
    const amount=value=>value==='UNAVAILABLE'?'不可用':value+' kWh';
    return (view==='SHIFT'?'班次':'自然日')+' · '+point+' ['+start+', '+end+') 毫秒 · '
      +({COMPLETE:'完整',PARTIAL:'部分覆盖',UNAVAILABLE:'未覆盖'})[state]
      +' · 已知量 '+amount(known)+' · 总量 '+amount(total);
  }
  if(['event','alarm-count'].includes(row.unit)&&['trigger','recover','TRIGGERED','RECOVERED'].includes(row.value))
    return (['trigger','TRIGGERED'].includes(row.value)?'触发':'恢复')+' · '+status;
  if(row.unit==='alarm-count'){
    const names={groups:'去重对象',triggers:'触发',recoveries:'恢复',transitions:'转换'};
    const reasons={MISSING_OBJECT:'缺少对象标识',UNKNOWN_CONDITION:'条件未知',IDENTITY_CONFLICT:'身份冲突'};
    return row.value.split(',').map(item=>{
      const [field,value,reason]=item.split(/[=/]/);
      const amount=value==='UNAVAILABLE'?'不可用':value;
      return (Object.hasOwn(names,field)?names[field]:field)+' '+amount+(reasons[reason]?'（'+reasons[reason]+'）':'');
    }).join('，')+' · '+status;
  }
  if(row.value==='UNAVAILABLE')return '不可用';
  return row.value===null?status:row.value+' '+row.unit+' · '+status;
}
const matched=computed(()=>view.value.rows.every(row=>row.match));
const waiting=computed(()=>view.value.detail?.status==='WAITING');
const observed=computed(()=>view.value.detail?.trace[view.value.position-1]);
const observations=computed(()=>view.value.rows.filter(row=>row.at===cursor.value.clock&&row.got?.reason));
</script>

<template>
  <section class="isolated" aria-label="隔离试算">
    <p v-if="view.closed" role="alert">试算会话已结束，请重新核对权限。</p>
    <template v-else>
      <div v-if="plan" class="explanation">
        <h2>{{plan.scope}} 的执行计划</h2>
        <p>{{plan.explanation}}</p>
        <div class="bindings">
          <button v-for="input in plan.inputs" :key="input.businessPointId" class="text-button"
            @click="$emit('locate',{nodeId:input.to.nodeId,focusPort:input.to.portId})">
            <span v-if="input.sourceId">{{input.sourceId}} / </span>{{input.businessPointId}} {{input.fieldPath}} · {{input.type}} {{input.unit}}
            → {{input.to.nodeId}} / {{input.to.portId}}
          </button>
        </div>
        <p class="muted">所需能力　{{plan.requiredCapabilities.join('、')}}</p>
        <details>
          <summary>上下游依赖与版本</summary>
          <p v-for="input in plan.inputs" :key="input.businessPointId">
            {{input.from.nodeId}} / {{input.from.portId}} → {{input.to.nodeId}} / {{input.to.portId}}
          </p>
          <p v-for="output in plan.downstream" :key="JSON.stringify(output)">
            {{plan.output.nodeId}} / {{plan.output.portId}} → {{output.nodeId}} / {{output.portId}}
          </p>
          <p v-if="plan.output.nodeId==='count'&&!plan.downstream.length">持续告警 → 事件映射 → count / out（仅审计）</p>
          <p>资源快照 {{plan.plan.resourceSnapshotId}}　草稿修订 {{plan.plan.graph.graphRevision}}</p>
          <p>计划指纹 <code>{{plan.plan.planFingerprint}}</code></p>
          <p>精确包 <code>{{plan.plan.packageDigest}}</code></p>
        </details>
      </div>
      <p v-if="plan&&!view.allowed" class="warn">需要已保存的匹配计划和授权隔离接口才能试算。</p>
      <p v-if="view.notice" class="warn" role="status">{{view.notice}}</p>
      <p v-if="view.error" class="bad" role="alert">{{view.error}}</p>
      <div class="split">
        <div v-if="plan" class="editor">
          <h3>接管顺序</h3>
          <form @submit.prevent="append">
            <fieldset :disabled="frozen">
              <label>动作
                <select v-model="kind">
                  <option v-for="(name,id) in actions" :key="id" :value="id"
                    :disabled="(id==='progress'&&!plan.trusted.length)||(id==='cutoff'&&!plan.cutoffs?.length)">{{name}}</option>
                </select>
              </label>
              <label>{{kind==='sample'?'接管':'执行'}}时间（秒）
                <input v-model.number="at" type="number" required min="0" step="0.001">
              </label>
              <template v-if="kind==='sample'">
                <label class="point">测点
                  <select v-model="point">
                    <option v-for="input in plan.inputs" :key="input.businessPointId" :value="sourceKey(input)">{{input.businessPointId}}</option>
                  </select>
                </label>
                <label>采样时间（秒）<input v-model.number="sampled" type="number" required min="0" step="0.001"></label>
                <label>读数（{{unit(point)}}）<input v-model.number="reading" type="number" step="any" required :disabled="missing"></label>
                <label class="check"><input v-model="missing" type="checkbox">缺测</label>
              </template>
              <template v-if="kind==='progress'||kind==='cutoff'">
                <label>{{kind==='cutoff'?'截止来源':'可信来源'}}<select v-model="source" required><option v-for="id in lanes" :key="id">{{id}}</option></select></label>
                <label>{{kind==='cutoff'?'截止':'进度至'}}（秒）<input v-model.number="through" type="number" min="0" step="0.001" required></label>
              </template>
              <button type="submit">追加一步</button>
              <button type="button" :disabled="!view.steps.length" @click="session.replace(view.steps.slice(0,-1))">撤回末步</button>
            </fieldset>
          </form>
          <p class="cursor" aria-live="polite">观察第 {{view.position}} 步　时钟 {{seconds(cursor.clock)}}
            <span v-for="id in plan.trusted" :key="id">　{{id}} 进度 {{seconds(cursor.progress.get(id))}}</span>
            <span v-for="id in plan.cutoffs" :key="id">　{{id}} 截止 {{seconds(cursor.progress.get(id))}}</span>
            <span v-if="observed">　待排 {{observed.pending}}　下次到期 {{seconds(observed.nextDue)}}</span>
          </p>
          <div class="timeline" role="group" aria-label="脚本观察位置">
            <button v-for="(step,i) in view.steps" :key="i" :aria-pressed="view.position===Number(i)+1"
              @click="session.observe(Number(i)+1)">
              <span>{{Number(i)+1}}</span><b>{{seconds(step.at)}}</b>
              <span>{{actionText(step)}} <small v-if="step.kind==='sample'">采样 {{seconds(step.sampled)}}</small>
                <b v-if="view.detail?.trace[i]?.decision==='LATE'" class="warn"> 迟到</b>
              </span>
            </button>
          </div>
        </div>
        <div class="report">
          <h3>预期与实际</h3>
          <p class="muted">只运行隔离脚本，模拟输出。选择观察位置不会截断脚本。</p>
          <div class="controls">
            <button v-if="view.allowed&&view.command?.state.phase!=='READY'" :disabled="frozen||!view.steps.length"
              @click="session.prepare()">{{view.report?'重新核对脚本':'核对脚本'}}</button>
            <CommandConfirmation v-if="view.command" :command="view.command" title="运行隔离试算"
              :allow-submit="view.allowed" :allow-verify="!view.closed">
              <p>只在隔离环境运行，禁止写入正式目标。</p>
              <p v-if="view.trial">修订 {{view.trial.request.base.graphRevision}}　{{view.steps.length}} 步　{{view.trial.sampleVersion}}</p>
            </CommandConfirmation>
          </div>
          <p v-if="view.loading" role="status">正在核对…</p>
          <p v-if="view.command?.state.phase==='UNCONFIRMED'" class="warn">结果未知，仅可查证原请求。</p>
          <details v-if="view.trial">
            <summary>样本 {{view.trial.sampleVersion}}</summary>
            <p>时钟脚本 {{view.trial.clockScriptId}}　预期 {{view.trial.expectationId}}</p>
          </details>
          <template v-if="view.report">
            <p>报告 {{view.report.reportId}}　实际输出 {{view.report.actualOutputId}}</p>
            <button v-if="!view.loading" @click="session.readOutputs(true)">查证原报告</button>
            <p v-if="view.detail" class="muted">隔离空间 {{view.detail.namespace}}　{{view.detail.diagnostics.join('、')}}</p>
            <template v-if="view.rows.length">
              <strong v-if="waiting" role="status" class="warn">等待来源进度或输入排空</strong>
              <strong v-else role="status" :class="view.report.passed&&matched?'ok':'bad'">
                {{!view.report.passed?'试算失败':matched?'输出与预期一致':'输出与预期不符'}}
              </strong>
              <table>
                <thead><tr><th>观察 / 结果</th><th>预期</th><th>实际</th></tr></thead>
                <tbody>
                  <tr v-for="row in view.rows" :key="JSON.stringify([row.at,row.key])"
                    :class="{different:!row.match&&!waiting,current:row.at===cursor.clock}">
                    <td>{{seconds(row.at)}} <small>{{row.key}}</small></td><td>{{result(row.want)}}</td>
                    <td>{{waiting&&!row.got?'等待':result(row.got)}}<b v-if="!row.match&&!waiting">（差异）</b></td>
                  </tr>
                </tbody>
              </table>
              <p v-for="row in observations" :key="row.key" class="reason">{{row.got.reason}}</p>
            </template>
          </template>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.isolated{padding:var(--gap);overflow-wrap:anywhere;container-type:inline-size;color:var(--ink);background:var(--surface)}
.bindings,.controls,fieldset{display:flex;gap:8px;align-items:end;flex-wrap:wrap;margin-bottom:12px}
.bindings{gap:6px 18px}
.bindings button{white-space:normal;text-align:left;padding:0}
.split{display:grid;grid-template-columns:minmax(0,1.15fr) minmax(0,1fr);border-top:1px solid var(--line)}
.editor,.report{padding-top:16px;min-width:0}
.editor{padding-right:var(--gap)}
.report{border-left:1px solid var(--line);padding-left:var(--gap)}
label{display:grid;gap:4px;min-width:0;flex:1 1 132px;color:var(--muted)}
input,select{min-width:0;width:100%;color:var(--ink)}
.point{flex-basis:180px}
.check{display:flex;align-items:center;min-height:38px;flex:0 0 68px}
.cursor{padding:8px;background:var(--raised);font-variant-numeric:tabular-nums;margin-bottom:4px}
.timeline{max-height:600px;overflow:auto}
.timeline button{width:100%;display:grid;grid-template-columns:24px 70px 1fr;text-align:left;white-space:normal;
  border:1px solid transparent;border-bottom-color:var(--line);background:transparent;border-radius:0;padding:7px}
.timeline button[aria-pressed=true]{background:var(--tint);border-color:var(--cyan);color:var(--cyan)}
.timeline button:focus-visible{outline-offset:-3px}
.timeline small,td small{display:inline-block;white-space:nowrap;margin-left:4px}
td small{white-space:normal}
table{border-collapse:collapse;table-layout:fixed;width:100%;margin-top:12px;font-variant-numeric:tabular-nums}
th,td{border-bottom:1px solid var(--line);padding:8px;text-align:left;white-space:normal}
th{background:var(--raised)}
.current,.reason{background:var(--tint)}
.reason{padding:8px;margin:0}
.warn{color:var(--amber)}
.bad,.different{color:var(--red)}
.ok{color:var(--good)}
@container (max-width:850px){
  .split{display:block}
  .editor{padding-right:0}
  .report{border:0;padding-left:0}
  fieldset{display:grid;grid-template-columns:repeat(2,minmax(0,1fr))}
  .check{align-self:center}
  .timeline{max-height:none}
  td small{display:block;margin:0}
  th,td{padding:6px 4px}
}
</style>
