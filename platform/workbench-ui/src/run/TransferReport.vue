<script setup>
import {computed,nextTick,ref,watch} from 'vue';
import {deliveryLabel,rollbackLimit,transfers} from './diagnostics.js';
import {continuityLimit,migrationModes,responsibilities} from './continuity.js';

const props=defineProps({row:Object,pending:Object,refreshing:Boolean,live:Boolean,business:Boolean});
defineEmits(['refresh']);
const limit=computed(()=>rollbackLimit(props.row));
const parts=computed(()=>props.row.transfer?.partitions??[]);
const previous=computed(()=>props.row.transfer?.segments.at(-1));
const pendingDecision=computed(()=>props.pending?.destination&&
  ['UNCONFIRMED','VERIFYING','SUBMITTING'].includes(props.pending.command.state.phase));
const currentIssues=computed(()=>(props.row.transfer?.deliveries??props.row.deliveries??[])
  .filter(d=>!['PENDING','ACKNOWLEDGED'].includes(d.state)));
const outstanding=segment=>segment.deliveries.filter(d=>d.state!=='ACKNOWLEDGED');
const expanded=ref(false),region=ref(null);
const showDetails=computed(()=>!props.business||expanded.value);
const unresolved=computed(()=>props.row.transfer.segments.flatMap((segment,index)=>
  outstanding(segment).map(item=>({segment,index,item}))));
watch([()=>props.row.operationId,()=>props.row.ownerEpoch],()=>expanded.value=false);

// 原责任只能在对应封存段查找，不能借用当前运行的身份查询旧尝试或触发重发。
async function locate(index,effect){
  expanded.value=true;
  await nextTick();
  const segment=region.value?.querySelectorAll('details')[index];
  const line=segment?.querySelector('[data-effect="'+effect+'"]');
  if(!line)return;
  segment.open=true;
  line.focus();
  line.scrollIntoView({block:'center'});
}
</script>

<template>
  <section v-if="row.transfer&&(row.transfer.segments.length||row.ACTIVATE||row.ROLLBACK||parts.length>1)"
    class="transfer" aria-label="版本交接" ref="region">
    <header>
      <h3>版本交接</h3>
      <span>{{previous?'已交接 '+previous.version+' →':'运行版'}} {{row.version??row.run.version}}
        <template v-if="showDetails"> · 代次 {{row.ownerEpoch}} · 控制修订 {{row.controlRevision}}</template>
      </span>
      <button v-if="business" class="secondary" :aria-expanded="expanded" @click="expanded=!expanded">
        {{expanded?'收起运维详情':'展开运维详情'}}
      </button>
    </header>
    <p v-if="pendingDecision" class="wait" role="status">交接决定待核实。请查看请求并查证原请求，再核对生效版本和各分区提交头。</p>
    <p v-else-if="!live" class="wait">非实时观测，仅供核对。</p>
    <p v-if="showDetails&&parts.length<2">本版已提交 {{row.transfer.commitSeq}} 帧 · 下一位置 {{row.transfer.nextPosition}}</p>
    <p v-else-if="parts.length>1" class="muted"><template v-if="!row.transfer.partitionReceipt">多分区交接记录只读。</template>各分区优先续算已接管的输入。</p>
    <p v-if="row.commit==='UNCONFIRMED'||row.frames?.some(f=>f.state==='UNCONFIRMED')" class="wait">
      提交待核实，请查证原帧后再交接。
    </p>
    <div v-if="unresolved.length" class="recheck">
      <strong class="wait">旧版未决交付 {{unresolved.length}} 笔</strong>
      <button v-for="{segment,index,item} in unresolved" :key="index+'-'+item.effectId" class="secondary"
        @click="locate(index,item.effectId)">定位 {{segment.version}} · {{item.targetId}} R{{item.bindingVersion}} · {{deliveryLabel(item.state)}} · {{item.attemptId??item.effectId}}</button>
    </div>

    <div v-if="parts.length&&showDetails" class="progress">
      <div class="line columns" aria-hidden="true">
        <span>阶段 / 分区</span><span>本版起点</span><span>最近提交</span><span>下一计算</span><span>新接管起点</span>
      </div>
      <div class="line" v-for="part in parts" :key="JSON.stringify([part.stageId,part.partitionId])">
        <strong>{{part.stageId}} / {{part.partitionId}}</strong>
        <span data-label="本版起点">{{part.startPosition}}</span>
        <span data-label="最近提交">{{part.timer?'定时提交':part.lastPosition??'尚无提交'}}<b v-if="part.stateOnly"> · 仅更新状态</b></span>
        <strong data-label="下一计算" class="next">{{part.nextPosition}}</strong>
        <span data-label="新接管起点">{{part.acceptedNextPosition??'未提供'}}</span>
      </div>
    </div>

    <template v-for="(name,key) in transfers" :key="key">
      <div v-if="row[key]" class="decision">
        <strong>{{name}} · {{row[key].from}} → {{row[key].to}}</strong>
        <template v-if="row[key].continuity">
          <p>{{migrationModes[row[key].continuity.mode]}}</p>
          <p v-if="row[key].continuity.calendar">
            {{row[key].continuity.calendar.branch}} · 日历 {{row[key].continuity.calendar.from}} → {{row[key].continuity.calendar.to}}
            · 共同边界 {{row[key].continuity.calendar.commonBoundary??'未找到'}}
          </p>
          <p v-for="item in row[key].continuity.pending" :key="item.reference" class="wait">
            {{item.version}} · {{responsibilities[item.kind]}} {{item.reference}} · 节点 {{item.nodeId}}
          </p>
          <template v-if="showDetails">
            <p v-for="part in row[key].continuity.partitions" :key="JSON.stringify([part.stageId,part.partitionId])">
              {{part.stageId}} / {{part.partitionId}} · {{part.fromWorker}} → {{part.toWorker}} · 依据位置 {{part.nextPosition}}
            </p>
          </template>
        </template>
        <p v-if="continuityLimit(row,key)" class="blocked" role="status">{{continuityLimit(row,key)}}</p>
        <p v-if="row[key].affected.length" class="blocked" role="alert">
          {{key==='ROLLBACK'?limit:''}}无法继承状态。受影响节点 {{row[key].affected.join('、')}}。{{row[key].differences.join('。')}}
        </p>
        <template v-else>
          <span v-if="row[key].differences.length"> · {{row[key].differences.join('。')}}</span>
          <p v-if="!continuityLimit(row,key)">上游依赖与状态格式兼容。保留已提交的状态和位置，交接前须复核写权。已写入的测点不撤销，历史结果不补发。</p>
          <p v-if="key==='ROLLBACK'&&!limit&&!continuityLimit(row,key)&&!pendingDecision&&live&&parts.length>1&&showDetails">
            预计回退接续位置
            <strong v-for="part in parts" :key="JSON.stringify([part.stageId,part.partitionId])" class="next">
              {{part.stageId}} / {{part.partitionId}} 从 {{part.nextPosition}} 开始
            </strong>
          </p>
          <p v-if="key==='ROLLBACK'&&limit" role="status" class="wait">{{limit}}</p>
          <p v-if="!row.actions.includes(key)" class="muted">当前未获此操作许可。</p>
        </template>
      </div>
    </template>

    <p v-for="d in currentIssues" :key="d.effectId" class="wait">
      当前目标 {{d.targetId}} R{{d.bindingVersion}} · {{deliveryLabel(d.state)}} · {{d.attemptId??'缺少原尝试标识'}}
    </p>
    <details v-for="segment in row.transfer.segments" v-show="showDetails" :key="JSON.stringify([segment.epoch,segment.stageId,segment.partitionId])">
      <summary>
        {{segment.version}} · 代次 {{segment.epoch}} · 切点 {{segment.nextPosition}} · 原交付责任
        <span v-if="segment.partitionId">{{segment.stageId}} / {{segment.partitionId}}</span>
        <strong v-for="item in outstanding(segment)" :key="item.effectId" class="wait">
          {{item.targetId}} R{{item.bindingVersion}} · {{deliveryLabel(item.state)}}
        </strong>
      </summary>
      <code>封存帧 {{segment.frameDigest}}</code>
      <p v-if="!segment.deliveries.length">本段无输出，已提交 {{segment.commitSeq}} 帧。</p>
      <p v-for="item in segment.deliveries" :key="item.effectId" :data-effect="item.effectId" tabindex="-1">
        {{item.targetId}} R{{item.bindingVersion}} · {{deliveryLabel(item.state)}}
        <code>效果 {{item.effectId}}</code>
        <code v-if="item.attemptId">原尝试 {{item.attemptId}}</code>
        <code v-else-if="item.state==='UNKNOWN'">缺少原尝试标识，无法查证。</code>
        <code v-if="item.receiptId">回执 {{item.receiptId}}</code>
      </p>
    </details>
    <div v-if="(unresolved.length||limit&&!row.ROLLBACK.affected.length)&&!pendingDecision" class="recheck">
      <button class="secondary" :disabled="!live||refreshing||!!pending" @click="$emit('refresh')">重查交接记录</button>
      <span>仅读取控制端记录。旧责任由原目标按原尝试结算，不会重发。</span>
    </div>
  </section>
</template>

<style scoped>
.transfer{min-width:0;flex-basis:100%;padding:.8rem 0;border-block:1px solid var(--line);overflow-wrap:anywhere;container-type:inline-size;font-variant-numeric:tabular-nums}
header,.recheck{display:flex;align-items:baseline;flex-wrap:wrap;gap:.35rem 1rem}
header span,.recheck span,.columns,code{color:var(--muted);font-size:.92em}
.transfer p,.transfer h3{margin:.3rem 0}
.progress{margin:.7rem 0;border-bottom:1px solid var(--line)}
.line{display:grid;grid-template-columns:1.3fr .8fr 1.6fr .8fr 1fr;gap:.5rem;padding:.55rem .7rem;align-items:baseline}
.line>*{min-width:0}
.columns{background:var(--raised)}
.line+.line{border-top:1px solid var(--line)}
.next{color:var(--cyan);font-size:1.1em}
.decision .next{display:inline-block;max-width:100%;font-size:1em;margin-right:1em}
.line b{color:var(--good)}
.decision{border-left:3px solid var(--cyan);margin:.8rem 0;padding-left:.8rem}
.blocked{color:var(--red)}
.wait{color:var(--amber)}
.recheck button{white-space:normal;overflow-wrap:anywhere;max-width:100%}
[data-effect]:focus{outline:2px solid var(--cyan);outline-offset:3px}
.transfer details{margin:.4rem 0;background:var(--raised);padding:.5rem .7rem}
summary{cursor:pointer}
summary strong{margin-left:.5rem}
code{display:block;white-space:normal}
@container (max-width:560px){
  .columns{display:none}
  .line:not(.columns){grid-template-columns:1fr 1fr}
  .line strong:first-child{grid-column:1/-1}
  [data-label]::before{display:block;content:attr(data-label);color:var(--muted);font-weight:400;font-size:12px}
}
</style>
