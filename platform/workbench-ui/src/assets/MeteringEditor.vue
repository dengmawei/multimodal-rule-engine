<script setup>
import {computed,nextTick,onBeforeUnmount,ref,shallowRef,toRaw,watch} from 'vue';
import {useWorkspace} from '../shell/workspace.js';
import {readFailure} from '../shared/interaction.js';
import {Temporal} from '@js-temporal/polyfill';
import {calendarKind,scopeKind,meteringResources,origins,sameBody,sameRef,statusNames} from './metering-resources.js';
import {label,requireField,token} from './resource-fields.js';
import {revision} from '../preview/wire-values.js';
import {boundary,checkCalendar} from './production-calendar.js';
import {checkScope,emptyPoint} from './metering-scope.js';
import {message} from './resource-errors.js';
import CalendarEditor from './CalendarEditor.vue';
import MeteringScope from './MeteringScope.vue';

const props=defineProps({api:Object,target:Object,data:Object});
const emit=defineEmits(['close','denied','bind','busy','updated']);
const {signal}=useWorkspace();
const controller=new AbortController();
const api=meteringResources(props.api,props.target,controller.signal);
const active=()=>!controller.signal.aborted&&!signal.aborted;
onBeforeUnmount(()=>controller.abort());
const root=ref(null),editor=ref(null),index=shallowRef(null),selected=shallowRef(null);
const resource=shallowRef(null),original=shallowRef(null),draft=ref(null),name=ref('');
const pending=shallowRef(null),busy=ref(false),notice=ref(''),error=ref(''),confirm=ref('');
const confirmation=ref(null);
watch(confirm,async action=>{
  if(action){
    await nextTick();
    confirmation.value?.focus();
  }
});
const current=computed(()=>draft.value??resource.value);
const creating=ref(false);
const isCalendar=computed(()=>current.value?.ref.kind===calendarKind);
const before=computed(()=>creating.value?null:draft.value?resource.value:original.value);
const writable=computed(()=>props.data.writable&&index.value&&!pending.value);
const issue=computed(()=>{
  if(!draft.value)return null;
  try{
    const ref=draft.value.ref;
    if(isCalendar.value)checkCalendar(draft.value);
    else checkScope(draft.value);
    token(ref.resourceId,'/ref/resourceId');
    try{revision(ref.version);}catch{requireField(false,'/ref/version','INVALID_VERSION');}
    label(name.value,'/name');
    requireField(!index.value.resources.some(item=>sameRef(item.ref,ref)),'/ref/version','RESOURCE_VERSION_CONFLICT');
    return null;
  }catch(cause){return cause;}
});
const locked=computed(()=>busy.value||!!pending.value||!!confirm.value);
const affected=computed(()=>index.value?.resources.find(item=>sameRef(item.ref,before.value?.ref))?.affected??selected.value?.affected);
const key=ref=>[ref.kind,ref.resourceId,ref.version].join('/');
const find=(data,ref)=>data.resources.find(item=>sameRef(item.ref,ref));
function selectVersion(event){
  const item=index.value.resources.find(item=>key(item.ref)===event.target.value);
  void run(()=>choose(index.value,item));
}

async function locate(){
  const pointer=issue.value.pointer;
  if(!pointer)return;
  await editor.value?.locate?.(pointer);
  await nextTick();
  const field=root.value?.querySelector('[data-path="'+pointer+'"]');
  field?.focus();
  field?.scrollIntoView({block:'center'});
}

function clear(){
  creating.value=false;
  index.value=resource.value=original.value=selected.value=draft.value=null;
  name.value=notice.value=error.value=confirm.value='';
}
async function run(action){
  if(busy.value)return;
  busy.value=true;
  error.value=notice.value='';
  try{
    await action();
  }catch(cause){
    if(!active())return;
    if(readFailure(cause)==='DENIED'||['ACCESS_DENIED','SCOPE_DENIED','SPACE_MISMATCH'].includes(cause.code)){
      clear();
      pending.value=null;
      emit('denied',{status:403});
      return;
    }
    if(pending.value){
      error.value='结果待核实，请按原版本查证，勿重复提交。';
    }else{
      error.value=message(cause,'无法核实资源，请检查计量服务、目录和授权。');
    }
  }finally{
    busy.value=false;
    if(active())emit('busy',false);
  }
}

// 每次都按精确引用重读。不同资源不能用同名班次或相同版本号互相替代。
async function choose(data,item){
  resource.value=original.value=null;
  selected.value=item;
  if(!item)return;
  const {ref}=item;
  const base=data.calendar;
  const previous=ref.kind===calendarKind&&base?.resourceId===ref.resourceId&&base.publishedVersion!==ref.version
    ?{...ref,version:base.publishedVersion}:null;
  const body=await api.read(ref);
  const old=previous?await api.read(previous):null;
  if(!active())return;
  resource.value=body;
  original.value=old;
}

async function load(){
  clear();
  const data=await api.index();
  if(!active())return;
  index.value=data;
  const binding=data.calendar;
  const initial=binding?data.resources.find(({ref})=>ref.kind===calendarKind&&ref.resourceId===binding.resourceId&&
    ref.version===binding.publishedVersion):data.resources[0];
  await choose(data,initial);
}
function edit(){
  draft.value=structuredClone(toRaw(resource.value));
  name.value=selected.value.name;
  const versions=index.value.resources.filter(({ref})=>ref.kind===resource.value.ref.kind&&
    ref.resourceId===resource.value.ref.resourceId).map(({ref})=>revision(ref.version));
  draft.value.ref.version=String(versions.reduce((a,b)=>a>b?a:b)+1n);
  notice.value=error.value='';
}
function create(kind){
  // 空目录也可起草。只预填当天的未排班区间，不能替现场推断班表或计量关系。
  const zoneId='Asia/Shanghai',cutover='08:00';
  const date=Temporal.Now.plainDateISO(zoneId);
  const startMillis=boundary(String(date)+'T'+cutover,zoneId);
  const endMillis=boundary(String(date.add({days:1}))+'T'+cutover,zoneId);
  const ref={kind,spaceId:props.api.space,resourceId:'',version:'1'};
  creating.value=true;
  name.value=notice.value=error.value='';
  draft.value=kind===calendarKind?{
    formatVersion:1,ref,zoneId,cutover,maintenance:[],
    days:[{date:String(date),replacement:false,shifts:[{code:'off',name:'未排班',kind:'UNSCHEDULED',startMillis,endMillis}]}]
  }:{formatVersion:1,ref,startMillis,endMillis,points:[emptyPoint()]};
}
function cancel(){
  creating.value=false;
  draft.value=null;
  confirm.value=notice.value=error.value='';
}

// 回执仅说明命令被接收。查证使用原空间、原对象和完整发布正文，禁止超时后换号重发。
async function verify(){
  const command=pending.value;
  const data=await api.index();
  if(!active())return;
  const item=find(data,command.ref);
  requireField(item,'/ref');
  const actual=await api.read(item.ref);
  if(!active())return;
  const base=command.action==='publish'&&!creating.value?resource.value:null;
  if(command.action==='publish'){
    requireField(item.name===command.name&&sameBody(command.body,actual),'/ref');
  }else{
    requireField(BigInt(data.directoryRevision)>BigInt(command.revision)&&
      (command.action==='remove'?data.localDefault===null:sameRef(data.localDefault,command.ref)),'/localDefault');
  }
  clear();
  index.value=data;
  resource.value=actual;
  original.value=base;
  selected.value=item;
  pending.value=null;
  notice.value=command.action==='publish'?'新版已发布并回读，已有规则仍引用原版。':'默认日历变更已回读。';
  emit('updated');
}
function submit(){
  if(!writable.value||!confirm.value||issue.value)return;
  const action=confirm.value;
  if(action==='publish'?!index.value.canPublish:!index.value.canSetDefault)return;
  const command={action,ref:current.value.ref,revision:index.value.directoryRevision,
    name:name.value,body:structuredClone(toRaw(current.value))};
  confirm.value='';
  void run(async()=>{
    pending.value=command;
    emit('busy',true);
    try{
      if(action==='publish')await api.publish(command.name,command.body);
      else await api.setDefault(command.revision,action==='remove'?null:command.ref);
    }catch(cause){
      if(cause.status>=400&&cause.status<500&&cause.code!=='RESULT_UNKNOWN'&&cause.status!==408)pending.value=null;
      throw cause;
    }
    if(active())await verify();
  });
}
void run(load);
</script>
<template>
  <section ref="root" class="metering" aria-label="日历与计量关系">
    <div class="section-heading">
      <h2>{{target.kind==='GROUP'?'机组':'实例'}} {{target.id}} · 日历与计量关系</h2>
      <div class="actions">
        <template v-if="!draft&&writable&&index.canPublish">
          <button class="text-button" :disabled="locked" @click="create(calendarKind)">新建日历</button>
          <button class="text-button" :disabled="locked" @click="create(scopeKind)">新建计量范围</button>
        </template>
        <button :disabled="!!pending&&busy" @click="emit('close')">返回资产</button>
      </div>
    </div>
    <p v-if="busy" role="status">正在核对资源与版本…</p>
    <p v-if="notice" role="status" class="notice">{{notice}}</p>
    <p v-if="error" role="alert" class="error">{{error}}</p>
    <button v-if="pending&&!busy" @click="run(verify)">查证原版本 {{pending.ref.resourceId}} V{{pending.ref.version}}</button>
    <button v-else-if="error&&!busy&&!draft" @click="run(load)">重读资源</button>
    <template v-if="index">
      <p v-if="index.calendar">{{origins[index.calendar.origin]}} · {{index.sourceLabel}}　
        {{index.calendar.resourceId}} V{{index.calendar.publishedVersion}}　目录 R{{index.directoryRevision}}</p>
      <p v-else>未绑定日历　目录 R{{index.directoryRevision}}</p>
      <div v-if="!creating" class="controls">
        <label v-if="index.resources.length">已发布版本
          <select :value="selected?key(selected.ref):''" :disabled="locked||!!draft"
            @change="selectVersion">
            <option v-for="item in index.resources" :key="key(item.ref)" :value="key(item.ref)">
              {{item.ref.kind===scopeKind?'计量范围':'生产日历'}} · {{item.name}} ({{item.ref.resourceId}}) V{{item.ref.version}}
            </option>
          </select>
        </label>
        <span v-if="selected" :class="{danger:['EXPIRING','EXPIRED'].includes(selected.status)}">{{statusNames[selected.status]}}</span>
        <span v-if="!index.resources.length">当前没有可读版本。</span>
        <button v-if="current&&!draft&&writable&&index.canPublish" :disabled="locked" @click="edit">编辑新版</button>
        <template v-if="isCalendar&&current&&!draft&&writable&&index.canSetDefault">
          <button :disabled="locked" v-if="sameRef(index.localDefault,current.ref)" @click="confirm='remove'">撤销本级默认</button>
          <button :disabled="locked" v-else @click="confirm='default'">保存为本级默认</button>
        </template>
      </div>

      <fieldset v-if="current" :disabled="locked">
        <div v-if="draft" class="controls">
          <label v-if="creating">资源标识 <input v-model.trim="draft.ref.resourceId" data-path="/ref/resourceId" size="12"/></label>
          <label>名称 <input v-model.trim="name" data-path="/name"/></label>
          <label>新版本 <input v-model.trim="draft.ref.version" inputmode="numeric" size="8" data-path="/ref/version"/></label>
          <button @click="cancel">放弃编辑</button>
          <button class="primary" :disabled="!!issue" @click="confirm='publish'">发布新版</button>
        </div>
        <button v-if="issue" role="alert" class="danger" @click="locate">{{message(issue)}} · {{issue.pointer}}　定位</button>
        <CalendarEditor v-if="isCalendar" ref="editor" :calendar="current" :before="before"
          :editing="!!draft" :invalid="!!issue&&!issue.pointer?.startsWith('/ref/')&&issue.pointer!=='/name'"/>
        <MeteringScope v-else :key="creating?'new':key(selected.ref)" :scope="current" :before="before" :assets="data.assets"
          :editing="!!draft" :invalid="!!issue" @bind="emit('bind',$event)"/>
        <div v-if="!creating" class="impact">
          <strong>V{{before?.ref.version??selected.ref.version}} 可见影响</strong>
          <span v-for="(use,i) in affected" :key="i">{{use.graphId}} R{{use.graphRevision}} / {{use.nodeId}}</span>
          <small>仅列授权范围内的引用。发布和修改默认值均不会自动切换规则。</small>
        </div>
      </fieldset>
      <div v-if="confirm" class="controls notice">
        <strong>{{confirm==='publish'?'发布 '+name:confirm==='remove'?'撤销本级默认':'保存本级默认'}} · {{current.ref.resourceId}} V{{current.ref.version}}</strong>
        <button ref="confirmation" @click="confirm=''">取消</button>
        <button class="primary" @click="submit">确认{{confirm==='publish'?'发布':'变更'}}</button>
      </div>
    </template>
  </section>
</template>
<style scoped>
.metering{font-variant-numeric:tabular-nums}
.controls,.impact{display:flex;flex-wrap:wrap;align-items:center;gap:10px;margin:12px 0}
.controls label{min-width:0}
.controls select{max-width:min(100%,410px)}
.impact{padding-top:10px;border-top:1px solid var(--line)}
.impact small{width:100%}
</style>
