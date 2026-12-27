<script setup>
import {computed,onBeforeUnmount,onMounted,ref,shallowRef} from 'vue';
import {AssetApi} from '../../api/asset-api.js';
import {calendarKind,scopeKind,meteringResources,statusNames,origins} from '../../assets/metering-resources.js';
import {views} from '../../assets/production-calendar.js';
import {directions,owners} from '../../assets/metering-scope.js';
import {message} from '../../assets/resource-errors.js';
import {readFailure} from '../../shared/interaction.js';
import {coverageError,periodPreview} from './energy-period.js';

const props=defineProps({client:Object,space:String});
const api=new AssetApi(props.client,props.space);
const locations=shallowRef([]),location=ref(''),index=shallowRef(null);
const calendar=shallowRef(null),scope=shallowRef(null),calendarId=ref(''),scopeId=ref('');
const date=ref(''),view=ref('SHIFT'),selected=ref([]),target=ref([]);
const busy=ref(false),error=ref('');
const resources=kind=>index.value?.resources.filter(item=>item.ref.kind===kind)??[];
const calendars=computed(()=>resources(calendarKind)),scopes=computed(()=>resources(scopeKind));
const key=ref=>ref.resourceId+'/'+ref.version;
const periods=computed(()=>calendar.value?periodPreview(calendar.value,date.value,view.value):[]);
const objects=computed(()=>[...new Set(scope.value.points.flatMap(p=>p.objects))]);
const issue=computed(()=>coverageError(scope.value,selected.value,target.value,periods.value));
const source=computed(()=>{
  const binding=index.value.calendar;
  return binding&&calendarId.value===binding.resourceId+'/'+binding.publishedVersion
    ?origins[binding.origin]+' · '+index.value.sourceLabel:'手动指定预览';
});

let request;
function reset(){
  index.value=null;
  calendarId.value=scopeId.value='';
  calendar.value=scope.value=null;
  selected.value=[];
  target.value=[];
}

// 资源选择仅在当前面板有效。切换或退出撤销旧读取，拒绝后清空位置、来源与全部正文。
async function read(action){
  request?.abort();
  const controller=request=new AbortController();
  busy.value=true;
  error.value='';
  try{
    await action(controller.signal);
  }catch(cause){
    if(controller.signal.aborted)return;
    if(readFailure(cause)==='DENIED'||['ACCESS_DENIED','SPACE_MISMATCH','SCOPE_DENIED'].includes(cause.code)){
      reset();
      locations.value=[];
      location.value='';
      error.value='没有计量资源查看权限，请联系管理员。';
    }else{
      error.value=message(cause,'读取失败，请重新读取目录并核对原版本。');
    }
  }finally{
    if(!controller.signal.aborted)busy.value=false;
  }
}
function directory(){
  reset();
  locations.value=[];
  location.value='';
  read(async signal=>{
    const data=await api.read();
    if(!signal.aborted)locations.value=[
      ...data.assets.map(a=>({kind:'ASSET',id:a.assetId,label:a.name+' · '+a.assetId})),
      ...data.groups.map(g=>({kind:'GROUP',id:g.groupId,label:'组 · '+g.groupId}))
    ];
  });
}
const resourcesFor=signal=>meteringResources(api,locations.value[location.value],signal);
function loadIndex(){
  reset();
  read(async signal=>{
    const data=await resourcesFor(signal).index();
    if(signal.aborted)return;
    index.value=data;
    if(data.calendar)calendarId.value=data.calendar.resourceId+'/'+data.calendar.publishedVersion;
    if(scopes.value.length===1)scopeId.value=key(scopes.value[0].ref);
  });
}

function loadVersions(){
  calendar.value=scope.value=null;
  selected.value=[];
  target.value=[];
  read(async signal=>{
    const service=resourcesFor(signal);
    const cal=await service.read(calendars.value.find(r=>key(r.ref)===calendarId.value).ref);
    if(signal.aborted)return;
    const range=await service.read(scopes.value.find(r=>key(r.ref)===scopeId.value).ref);
    if(signal.aborted)return;
    date.value=cal.days[0].date;
    calendar.value=cal;
    scope.value=range;
  });
}
onMounted(directory);
onBeforeUnmount(()=>request?.abort());
</script>

<template>
  <div class="energy-controls">
    <label v-if="locations.length">资产位置
      <select v-model="location" @change="loadIndex">
        <option value="" disabled>选择实例或组</option>
        <option v-for="(item,i) in locations" :key="i" :value="String(i)">{{item.label}}</option>
      </select>
    </label>
    <button @click="directory">重读目录</button>
    <span v-if="busy" role="status">正在读取…</span>
    <span v-else-if="!locations.length&&!error">没有可见实例或组</span>
  </div>
  <p v-if="error" role="alert">{{error}}</p>
  <template v-if="index">
    <p v-if="!calendars.length||!scopes.length">缺少可见的日历或计量范围，请在业务资产中核对。</p>
    <div v-else class="energy-controls">
      <label>日历版本<select v-model="calendarId" :disabled="busy" @change="calendar=null">
        <option value="" disabled>请选择</option>
        <option v-for="r in calendars" :key="key(r.ref)" :value="key(r.ref)">{{r.name}} · {{key(r.ref)}} · {{statusNames[r.status]}}</option>
      </select></label>
      <label>计量范围<select v-model="scopeId" :disabled="busy" @change="calendar=null">
        <option value="" disabled>请选择</option>
        <option v-for="r in scopes" :key="key(r.ref)" :value="key(r.ref)">{{r.name}} · {{key(r.ref)}} · {{statusNames[r.status]}}</option>
      </select></label>
      <button class="primary" :disabled="busy||!scopeId||!calendarId" @click="loadVersions">预览所选版本</button>
    </div>
  </template>
  <template v-if="calendar&&scope">
    <div class="energy-controls">
      <label>定位日期<select v-model="date">
        <option v-for="d in calendar.days" :key="d.date" :value="d.date">{{d.date}}{{d.replacement?' · 调班':''}}</option>
      </select></label>
      <label>周期视图<select v-model="view"><option v-for="(name,id) in views" :key="id" :value="id">{{name}}</option></select></label>
      <span>{{source}} · {{calendar.zoneId}} · {{calendar.cutover}} 日切 · 目录修订 {{index.directoryRevision}}</span>
    </div>
    <div class="energy-strip">
      <div v-for="p in periods" :key="p.start" :style="{flexGrow:p.minutes}">
        <strong>{{p.name}}{{p.unscheduled?' · 未排班':''}} · {{p.minutes}} 分钟</strong>
        <small>{{p.range}}</small>
        <small v-for="m in p.maintenance" :key="m">含检修 {{m}}</small>
      </div>
    </div>
    <fieldset class="energy-controls">
      <legend>目标对象</legend>
      <label v-for="id in objects" :key="id" class="field-check"><input v-model="target" type="checkbox" :value="id">{{id}}</label>
    </fieldset>
    <fieldset class="energy-points">
      <legend>参与计量的表</legend>
      <label v-for="p in scope.points" :key="p.pointId" class="field-check">
        <input v-model="selected" type="checkbox" :value="p.pointId">
        <span><strong>{{p.pointId}}</strong> · {{directions[p.direction]}} · {{p.unit}} · {{p.objects.join('、')}}
          <small>倍率 {{p.multiplier}}（{{owners[p.multiplierOwner]}}）{{p.includes.length?' · 包含 '+p.includes.join('、'):''}}{{p.exhaustive?'':' · 覆盖未穷尽'}}</small>
        </span>
      </label>
    </fieldset>
    <p v-if="issue" role="alert">{{issue}}</p>
    <p v-else class="energy-result">所选表可加，覆盖目标对象与所选周期。未读取运行电量。</p>
  </template>
</template>
