<script setup>
import {computed,ref} from 'vue';
import {checkTotal,directions,owners,emptyPoint} from './metering-scope.js';
import {message} from './resource-errors.js';
import {wall} from './production-calendar.js';
import WallTime from './WallTime.vue';

const props=defineProps({
  scope:Object,before:Object,editing:Boolean,invalid:Boolean,
  assets:/** @type {import('vue').PropType<{assetId:string,points:{businessPointId:string,binding:object}[]}[]>} */(Array)
});
const emit=defineEmits(['bind']);
const selected=ref([]),target=ref([]);
const ids=event=>event.target.value.split(/[\s,，、]+/).filter(Boolean);
const index=computed(()=>new Map(props.assets.flatMap(asset=>asset.points.map(point=>[point.businessPointId,{asset,point}]))));
const changed=computed(()=>{
  const points=list=>new Map(list.map(p=>[p.pointId,JSON.stringify([p.direction,p.unit,p.multiplierOwner,
    p.multiplier,p.exhaustive,[...p.includes].sort(),[...p.objects].sort()])]));
  const old=points(props.before.points),next=points(props.scope.points);
  return [...new Set([...old.keys(),...next.keys()])].filter(id=>old.get(id)!==next.get(id));
});
const total=computed(()=>{
  if(props.invalid)return '请先修复计量关系';
  try{
    checkTotal(props.scope,selected.value,target.value);
    return '范围可加，读数完整性另行核验';
  }catch(error){
    const id=selected.value[error.pointer?.split('/')[2]];
    return (id?id+' · ':'')+message(error)+'，仅可分列核对';
  }
});
</script>
<template>
  <section aria-label="计量范围">
    <div v-if="editing" class="line">
      <WallTime v-model="scope.startMillis" title="生效（UTC）" zone="UTC" path="/startMillis"/>
      <WallTime v-model="scope.endMillis" title="截止（UTC）" zone="UTC" path="/endMillis"/>
      <button @click="scope.points.push(emptyPoint())">添加计量点</button>
    </div>
    <p v-else>有效期（UTC）　{{wall(scope.startMillis,'UTC')}} 至 {{wall(scope.endMillis,'UTC')}}（不含）</p>
    <p v-if="before">与 V{{before.ref.version}} 对照　变化测点 {{changed.join('、')||'无'}}
      <strong v-if="scope.startMillis!==before.startMillis||scope.endMillis!==before.endMillis">　有效期变化</strong>
    </p>
    <div v-if="!editing" class="line">
      <strong>加总目标</strong>
      <label v-for="a in assets" :key="a.assetId"><input v-model="target" type="checkbox" :value="a.assetId"/> {{a.assetId}}</label>
    </div>
    <p v-if="!editing" role="status" class="notice">按选择顺序分列　{{selected.join('、')||'尚未选择'}}<br/>{{total}}</p>
    <small v-if="editing">覆盖对象填写最小互斥实例，包含关系只填直接分表。多项用逗号分隔。</small>
    <small>来源已处理的倍率不重复应用。</small>
    <datalist id="business-points"><option v-for="id in index.keys()" :key="id">{{id}}</option></datalist>
    <div v-for="(p,i) in scope.points" :key="i" class="point" :class="{editing}">
      <template v-if="editing">
        <label>业务点<input v-model.trim="p.pointId" list="business-points" :data-path="'/points/'+i+'/pointId'"/></label>
        <label>方向<select v-model="p.direction"><option v-for="(text,key) in directions" :key="key" :value="key">{{text}}</option></select></label>
        <label>单位<input v-model.trim="p.unit" :data-path="'/points/'+i+'/unit'"/></label>
        <label>倍率<input v-model.trim="p.multiplier" :data-path="'/points/'+i+'/multiplier'" inputmode="decimal"/></label>
        <label>倍率责任<select v-model="p.multiplierOwner"><option v-for="(text,key) in owners" :key="key" :value="key">{{text}}</option></select></label>
        <label>覆盖对象<input :value="p.objects.join(',')" :data-path="'/points/'+i+'/objects'" @change="p.objects=ids($event)"/></label>
        <label>包含分表<input :value="p.includes.join(',')" :data-path="'/points/'+i+'/includes'" @change="p.includes=ids($event)"/></label>
        <label><input v-model="p.exhaustive" type="checkbox"/> 穷尽覆盖</label>
        <button :disabled="scope.points.length===1" @click="scope.points.splice(i,1)">移除测点</button>
      </template>
      <template v-else>
        <label><input v-model="selected" type="checkbox" :value="p.pointId"/> <strong>{{p.pointId}}</strong></label>
        <span>{{directions[p.direction]}} · {{p.unit}}<small>倍率 {{p.multiplier}} · {{owners[p.multiplierOwner]}}</small></span>
        <span>覆盖 {{p.objects.join('、')}} · {{p.exhaustive?'穷尽':'未穷尽'}}<small>包含分表 {{p.includes.join('、')||'无'}}</small></span>
        <span v-if="!index.has(p.pointId)">目录中未定位</span>
        <button v-else-if="!index.get(p.pointId).point.binding" @click="emit('bind',index.get(p.pointId))">定位缺绑 {{p.pointId}}</button>
        <span v-else>已绑定</span>
      </template>
    </div>
  </section>
</template>
<style scoped>
.line{display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:10px}
.line label,.point:not(.editing) label{display:flex;gap:6px;align-items:center}
.point{display:grid;grid-template-columns:1fr 2fr 2fr 1.4fr;gap:10px;align-items:center;border-top:1px solid var(--line);padding:10px 0}
.point.editing{grid-template-columns:repeat(auto-fit,minmax(140px,1fr));align-items:end}
.point label,.point input,.point select{min-width:0}
.point input:not([type=checkbox]),.point select,.point small{display:block;width:100%}
@media(max-width:650px){.point{grid-template-columns:1fr 1.5fr}}
</style>
