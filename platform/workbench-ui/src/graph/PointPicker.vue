<script setup>
import {computed,ref,shallowRef} from 'vue';
import {AssetApi} from '../api/asset-api.js';
import {temperaturePoint} from './temperature.js';
import {pointChoices} from '../assets/model.js';
import ObjectList from '../shared/ObjectList.vue';

const props=defineProps({client:Object,space:String,busy:Boolean,singleDirectory:Object});
const emit=defineEmits(['select','cancel']);
const choices=computed(()=>props.singleDirectory?.spaceId===props.space ? pointChoices(props.singleDirectory) : []);
const api=new AssetApi(props.client,props.space);
const directory=shallowRef(null),groupId=ref(''),revision=ref(''),point=shallowRef(null);
const loading=ref(false),error=ref('');
const group=computed(()=>directory.value?.groups.find(row=>row.groupId===groupId.value));
function clear(){
  emit('select',null);
  error.value='';
  point.value=null;
}
async function reload(){
  clear();
  revision.value='';groupId.value='';directory.value=null;
  loading.value=true;
  try{
    directory.value=await api.read();
    if(!directory.value.groups.length)error.value='没有可用机组，请先维护资产。';
  }catch{error.value='无法读取资产目录，请核对权限后重试。';}
  finally{loading.value=false;}
}
async function compare(){
  clear();
  const snapshot=group.value?.snapshots.find(row=>row.revision===revision.value);
  if(!snapshot)return;
  loading.value=true;
  try{
    const diff=await api.compare(group.value,snapshot);
    if(diff.missing.length)error.value='缺少绑定 · '+diff.missing.join('、');
    else if(diff.bindingChanges.length)error.value='成员或绑定已变更，请核对后选择对应快照。';
    else point.value=temperaturePoint(directory.value,group.value,diff);
  }catch{error.value='无法核对两泵驱动端温度，请刷新目录并检查快照与测点用途。';}
  finally{loading.value=false;}
}
</script>
<template>
  <fieldset v-if="singleDirectory" :disabled="busy">
    <h2>选择业务点</h2>
    <ObjectList :scope="space" label="筛选业务点" placeholder="按来源、设备、字段路径、单位或点号查找"
      :items="choices" @select="emit('select',$event.data)">
      <template #default="{item}">
        <span><strong>{{item.label}}</strong> · {{item.data.type}} {{item.data.unit}}
          <small>{{item.data.businessPointId}} · 实例修订 {{item.revision}}</small>
          <small>模板 {{item.data.templateId}} R{{item.data.templateRevision}} · {{item.data.templatePointId || '实例扩展'}}</small>
        </span>
        <span v-if="item.data.binding">{{item.data.binding.deviceId}} / {{item.data.binding.acquisitionPointId}}
          <small>{{item.data.binding.fieldPath}} · 绑定 {{item.data.binding.bindingRevision}}</small>
          <small>{{item.data.binding.stream.sourceInstanceId}} / {{item.data.binding.stream.streamId}}
            · 流 {{item.data.binding.stream.streamRevision}} / 解析 {{item.data.binding.stream.parserRevision}}</small>
        </span>
        <span v-else>未绑定</span>
      </template>
    </ObjectList>
    <button @click="emit('cancel')">取消选择</button>
  </fieldset>
  <fieldset v-else :disabled="busy||loading">
    <button class="secondary" @click="reload">{{loading?'核对中…':directory?'刷新机组':'从资产选点'}}</button>
    <label v-if="directory">机组
      <select v-model="groupId" @change="revision='';clear()">
        <option value="">选择机组</option>
        <option v-for="row in directory.groups" :key="row.groupId" :value="row.groupId">{{row.groupId}}</option>
      </select>
    </label>
    <label v-if="group">绑定快照
      <select v-model="revision" @change="compare">
        <option value="">{{group.snapshots.length?'选择快照':'请先冻结绑定'}}</option>
        <option v-for="row in group.snapshots" :key="row.revision" :value="row.revision">R{{row.revision}} · {{row.contentDigest.slice(7,15)}}</option>
      </select>
    </label>
    <template v-if="point">
      <p>{{point.associate.members.join('、')}} 共用一个 reading 端口</p>
      <button class="secondary" @click="emit('select',point)">选择驱动端温度 · {{point.input.fieldPath}}</button>
    </template>
    <p v-if="error" role="alert" class="notice">{{error}}</p>
  </fieldset>
</template>
