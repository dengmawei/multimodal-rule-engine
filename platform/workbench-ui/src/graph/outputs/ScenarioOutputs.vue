<script setup>
import {computed,ref,onMounted} from 'vue';
import {policies} from './output-model.js';
import {groupTargets,outputPorts,matches,selection,setMode,issue,readPanel,withTargets} from './scenario-targets.js';

const props=defineProps({draft:Object,api:Object,analysis:Object,scenario:Object,writable:Boolean});
const emit=defineEmits(['apply','locate']);
const snapshot=props.draft,editor=snapshot.editor,scope=editor.scenarioPlan;
const error=ref(''),loading=ref(false),directory=ref([]),items=ref([]),source=ref(''),choice=ref('');
const ports=computed(()=>outputPorts(props.analysis));
const key=p=>p.nodeId+'/'+p.portId;
const port=computed(()=>ports.value.find(p=>key(p)===source.value));
const target=id=>directory.value.find(t=>t.id===id);
const free=computed(()=>directory.value.filter(t=>!items.value.some(i=>i.target===t.id)));
const blocked=computed(()=>loading.value||!!error.value||!props.writable||!props.analysis||!props.scenario);
const invalid=computed(()=>items.value.some(item=>issue(item,target(item.target),port.value)));
const diagnostics=computed(()=>props.analysis?.diagnostics.filter(d=>d.nodeId==='outputs')??[]);
const denied=computed(()=>diagnostics.value.some(d=>d.code==='TARGET_SCOPE_DENIED'));
let malformed=false;
try{
  const saved=readPanel(editor);
  if(saved)source.value=key(saved);
  items.value=saved?.selections??scope.targets.map(t=>({target:t.id,revision:t.bindingRevision,
    fields:{},compare:[],mode:'EVERY_RESULT',stage:'FINAL_ONLY',periodMillis:0,repeat:false}));
}catch{
  malformed=true;
  error.value='OUTPUT_BINDING_MISMATCH · 原映射与目标不一致，已保留原文，请先核对修订。';
}

async function refresh(){
  if(malformed||loading.value)return;
  loading.value=true;error.value='';directory.value=[];choice.value='';
  try{
    directory.value=groupTargets(await props.api.outputDirectory(),props.api.space,scope.selection.groupId);
  }catch(e){error.value=e.code??'目标目录不可用，请重新核对权限。';}
  finally{loading.value=false;}
}
onMounted(refresh);
function add(){
  const row=free.value.find(t=>t.id===choice.value);
  if(!row||!port.value||items.value.length>=32)return;
  items.value.push(selection(row,port.value));choice.value='';
}
// 范围拒绝时工作台不会向包传入资源，因此没有端口证明。只修复或移除该引用，
// 保留原映射等待新一次预检，不从失效稿推断字段能力。
function repair(index,row){
  if(blocked.value||!denied.value)return;
  const panel=readPanel(editor);
  const targets=scope.targets.slice();
  if(row){
    targets[index]={id:row.id,bindingRevision:row.bindingRevision};
    if(panel)panel.selections[index].revision=row.bindingRevision;
  }else{
    targets.splice(index,1);
    panel?.selections.splice(index,1);
  }
  const next={...editor,scenarioPlan:{...scope,targets}};
  if(panel)next.publicationPanel=panel;
  if(!targets.length)delete next.publicationPanel;
  emit('apply',{snapshot,analysis:props.analysis,editor:next});
}
function apply(){
  if(blocked.value||invalid.value)return;
  try{
    const next=withTargets(editor,port.value,items.value,directory.value,snapshot.graph);
    emit('apply',{snapshot,analysis:props.analysis,editor:next});
  }catch(e){error.value=e.message;}
}
</script>

<template>
  <section class="targets" aria-label="场景发布目标">
    <div class="line">
      <strong>发布目标 · {{scope.selection.groupId}} · 修订 {{draft.revision}}</strong>
      <span>已应用 {{scope.targets.length}} 项</span>
      <button class="text-button" :disabled="malformed||loading" @click="refresh">重读目标目录</button>
    </div>
    <p v-if="['PRESSURE','REALTIME'].includes(scope.selection.kind)">选择末端输出和同组目标，按仅定稿映射字段。应用并保存后，在正式运行区核对原修订、写权与依赖。</p>
    <p v-else>此处仅保存编辑意图，不能改变原图审计终点或授予外发权限。</p>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-for="d in diagnostics" :key="d.fieldPath" role="alert">{{d.code}} · {{d.fieldPath}} · 请核对目标授权与修订</p>
    <fieldset :disabled="blocked">
      <div class="line">
        <label>来源端口
          <select v-model="source" :disabled="!!items.length&&!!port">
            <option disabled value="">选择输出</option>
            <option v-for="p in ports" :key="key(p)" :value="key(p)">{{p.nodeId}} · {{p.portId}}</option>
          </select>
        </label>
        <button v-if="port" class="text-button" @click="emit('locate',port)">定位来源</button>
        <label>可选目标
          <select v-model="choice">
            <option value="">{{loading?'读取中':free.length?'选择同组目标':'暂无可选标量目标'}}</option>
            <option v-for="row in free" :key="row.id" :value="row.id">{{row.label}} · {{row.id}} · R{{row.bindingRevision}}</option>
          </select>
        </label>
        <button class="secondary" :disabled="!choice||!port||items.length>=32" @click="add">添加目标</button>
      </div>
      <p v-if="source&&!port">原来源 {{source}} 尚未解析，需重新预检。</p>
      <div class="cards">
        <article v-for="(item,index) in items" :key="item.target" :aria-label="'目标 '+item.target">
          <div class="line">
            <strong>{{item.target}} · R{{item.revision}}</strong>
            <span>{{target(item.target)?.label}}</span>
            <button v-if="denied" class="text-button" @click="repair(index,null)">移除并重检</button>
            <button v-else class="text-button" @click="items.splice(index,1)">移除</button>
          </div>
          <details v-if="target(item.target)?.bindingRevision===item.revision&&target(item.target).memberIds">
            <summary>目录范围 · {{target(item.target).memberIds.length}} 个成员</summary>
            <template v-if="target(item.target).pointScope">
              <p v-for="member in target(item.target).pointScope.members" :key="member.assetId">
                {{member.assetId}} · {{member.businessPointId}}
                <span v-for="input in member.inputs" :key="input.role+input.point.businessPointId">
                  ← {{input.point.assetId}} / {{input.point.businessPointId}}（{{input.kind}}）
                </span>
              </p>
            </template>
            <p v-else>{{target(item.target).memberIds.join('、')}}</p>
          </details>
          <template v-if="denied||!analysis">
            <button v-if="target(item.target)&&target(item.target).bindingRevision!==item.revision"
              class="secondary" @click="repair(index,target(item.target))">换至 R{{target(item.target).bindingRevision}} 并重检</button>
            <p>{{policies[item.mode]}} · 保留原映射，待重检</p>
          </template>
          <template v-else-if="target(item.target)?.bindingRevision===item.revision&&Object.keys(item.fields).length">
            <div class="line" v-if="target(item.target).kind!=='POINT'">
              <label>发布方式
                <select v-model="item.mode" @change="setMode(item,item.mode)">
                  <option v-for="(label,id) in policies" :key="id" :value="id">{{label}}</option>
                </select>
              </label>
              <label>发布阶段
                <select v-model="item.stage">
                  <option value="FINAL_ONLY">仅定稿</option>
                  <option value="UPDATES_AND_FINAL">更新与定稿</option>
                </select>
              </label>
            </div>
            <p v-else>每次 · 仅定稿 · 点值写入待复核</p>
            <div v-if="item.mode==='PERIODIC'" class="line">
              <label>周期（毫秒）<input type="number" min="1" step="1" v-model.number="item.periodMillis"></label>
              <label><input type="checkbox" v-model="item.repeat">无新结果时重复有效值</label>
            </div>
            <div class="line" v-for="(spec,name) in target(item.target).fields" :key="name">
              <label>{{name}} · {{spec.type}} {{spec.unit}}
                <select v-model="item.fields[name]">
                  <option value="">选择源字段</option>
                  <option v-for="f in matches(port,spec)" :key="f.path" :value="f.path">{{f.path}} {{f.meaning}}</option>
                </select>
              </label>
              <label v-if="item.mode==='ON_CHANGE'"><input type="checkbox" v-model="item.compare" :value="name">比较 {{name}}</label>
            </div>
          </template>
          <button v-else-if="target(item.target)&&port" class="secondary"
            @click="items[index]=selection(target(item.target),port)">重新绑定 R{{target(item.target).bindingRevision}} 并重设映射</button>
          <p v-if="analysis&&!loading&&!denied&&issue(item,target(item.target),port)" role="alert">{{issue(item,target(item.target),port)}}</p>
        </article>
      </div>
      <div class="line">
        <button class="primary" :disabled="invalid||(!items.length&&!scope.targets.length)" @click="apply">应用目标并预检</button>
        <span>追加结果直接生效。周期读取最新有效值，完整量缺失时不沿用旧值。部分状态须独立映射。</span>
      </div>
    </fieldset>
  </section>
</template>

<style scoped>
.targets{padding:14px;margin-bottom:12px;background:var(--surface);border:1px solid var(--line);border-radius:8px;font-size:14px;overflow-wrap:anywhere}
.line{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
fieldset{border:0;padding:0;margin:0;min-width:0}
.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,300px),1fr));gap:10px;margin:14px 0}
article{padding:12px;border:1px solid var(--line);border-radius:6px;min-width:0}
article .line+.line,details{margin-top:10px}
details{margin-bottom:10px}
details span{display:block}
label{min-width:0;display:flex;align-items:center;gap:5px;flex-wrap:wrap}
input[type=number]{width:110px}
select{max-width:100%}
[role=alert]{color:var(--danger,#982828)}
</style>
