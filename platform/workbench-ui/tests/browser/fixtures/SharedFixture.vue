<script setup>
import {onBeforeUnmount, ref, shallowRef} from 'vue';
import CommandConfirmation from '../../../src/shared/CommandConfirmation.vue';
import {createCommand} from '../../../src/shared/command.js';
import DiagnosticList from '../../../src/shared/DiagnosticList.vue';
import {displayValue} from '../../../src/shared/interaction.js';
import ObjectList from '../../../src/shared/ObjectList.vue';
import RevisionDiff from '../../../src/shared/RevisionDiff.vue';
import StateLabel from '../../../src/shared/StateLabel.vue';
import OperatorForm from '../../../src/components/OperatorForm.vue';

// 仅挂载产品组件。采集目录、绑定准入、修订差异和回执均由本测试提供。
const params = new URLSearchParams(location.search);
const view = ref(params.get('view') || 'ingress');
const scope = ref('test-space/1');
const bookmark = shallowRef(null);
const point = shallowRef(null);
const command = shallowRef(null);
const read = async (query, generation) => {
  const response = await fetch('/fixture/points?' + new URLSearchParams({query,generation}));
  if (!response.ok) throw {status:response.status};
  return response.json();
};
function selectPoint(item, position) {
  bookmark.value = position;
  point.value = item;
  view.value = 'assets';
}
const assets = [
  {id:'P101', revision:'7', label:'循环泵', detail:'驱动端温度'},
  {id:'P102', revision:'6', label:'循环泵', detail:'驱动端温度', disabled:true}
];
const changes = [
  {label:'机组成员', before:'P101、P102', after:'P101、P102、P103'},
  {label:'缺绑数', before:0, after:1},
  {label:'P103 驱动端', after:'待绑定'}
];
function chooseAsset(asset) {
  function send(requestId, method) {
    return fetch('/fixture/commands/' + requestId, {
      method, body:method === 'POST' ? JSON.stringify({
        point:bookmark.value.selected, asset:{id:asset.id, revision:asset.revision}
      }) : undefined
    }).then(response => response.json());
  }
  command.value = createCommand({
    requestId:'bind-1001', timeoutMs:Number(params.get('timeout')),
    submit:id => send(id, 'POST'), verify:id => send(id, 'GET')
  });
}
onBeforeUnmount(() => command.value?.dispose());

const status = ref('NORMAL');
const diagnostics = [
  {id:'impact', rootId:'primary', code:'UPSTREAM_BLOCKED', message:'机组汇总缺少输入', action:'定位机组', target:'G1'},
  {id:'primary', rootId:'primary', code:'MISSING_BINDING', message:'P103 驱动端温度缺少采集点', action:'定位测点', target:'P103'},
  {id:'plan', rootId:'primary', code:'PLAN_BLOCKED', message:'计划等待补绑', action:'定位计划', target:'plan'}
];
const target = ref('');
const sources = ref(['D1','D2'].map(id => ({
  source:'温度采集', id, revision:'7', fromPort:'out', toPort:'in', path:'temp', type:'FLOAT64', unit:'℃'
})));
const api = {configurationSchema:async () => JSON.stringify({
  type:'object', required:['field','period','multiplier'], properties:{
    field:{title:'温度字段', type:'string', minLength:1, description:'从上游选择参与计算的字段。'},
    period:{title:'周期', type:'integer', const:60, description:'采集周期，单位为秒。'},
    multiplier:{title:'系数', type:'number', default:0, description:'按测点量程调整系数。'}
  }
})};
</script>
<template>
  <main>
    <section v-if="view==='ingress'">
      <div class="section-heading">
        <h1>采集点目录</h1>
        <button class="text-button" @click="scope='test-space/2'">切换空间</button>
      </div>
      <ObjectList :scope="scope" label="筛选采集点" :read="read" :restore="bookmark" @select="selectPoint"/>
    </section>
    <section v-else-if="view==='assets'">
      <h1>选择绑定对象</h1>
      <p>{{point.detail}} · <code>{{point.id}}</code> · 修订 {{point.revision}}</p>
      <ObjectList v-if="!command" :scope="scope" label="筛选资产" :items="assets"
        cancellable @select="chooseAsset" @cancel="view='ingress'"/>
      <template v-else>
        <h2>P101 驱动端温度</h2>
        <CommandConfirmation :command="command" title="绑定采集点" allow-submit allow-verify>
          <p>将 {{point.detail}}（{{point.id}}）绑定到 P101 驱动端温度。</p>
        </CommandConfirmation>
        <button v-if="command.state.phase==='CONFIRMED'" type="button" class="text-button"
          @click="view='ingress'">返回采集目录</button>
      </template>
      <hr>
      <RevisionDiff before="R1" after="R2" :changes="changes"/>
    </section>
    <section v-else-if="view==='monitor'">
      <div class="section-heading"><h1>运行监控</h1><StateLabel :state="status"/></div>
      <p>已确认帧　{{displayValue(0)}}　　最近观测　{{displayValue(null)}}</p>
      <button class="secondary" @click="status='UNKNOWN'">切换观测状态</button>
      <h2>计划诊断</h2>
      <DiagnosticList :rows="diagnostics" @locate="target=$event"/>
      <p v-if="target" role="status">已定位到 {{target}}</p>
    </section>
    <section v-else-if="view==='form'">
      <h1>温度转换</h1>
      <OperatorForm :api="api" :sources="sources" :session="{readOnly:params.has('readonly')}"
        :descriptor="{frontend:{requestedCapabilities:['config.validate']}}" :baseline="{}"
        plugin-origin="https://example.invalid" :validate="async()=>({status:'VALID'})" in-graph/>
      <hr>
      <button class="secondary" @click="sources[1].revision='8'">更换 D2 修订</button>
    </section>
  </main>
</template>
<style scoped>
main{max-width:850px;margin:auto;padding:clamp(12px,3vw,32px)}
section{background:var(--surface);padding:clamp(14px,3vw,26px);border:1px solid var(--line);border-radius:8px}
h1{font-size:21px}
.section-heading h1{margin:0}
h2{margin-top:20px}
hr{border:none;border-top:1px solid var(--line);margin:20px 0}
</style>
