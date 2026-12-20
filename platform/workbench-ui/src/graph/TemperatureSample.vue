<script setup>
import {computed,ref,shallowRef} from 'vue';
import PointPicker from './PointPicker.vue';
import {sampleOptions} from './temperature.js';
const props=defineProps({catalog:{type:Array,required:true},busy:Boolean,client:Object,space:String});
const point=shallowRef(null);
const live=ref(props.space!=='plant-a');
const emit=defineEmits(['apply']);
const options=computed(()=>sampleOptions(props.catalog));
const key=item=>[item.operationId,item.packageDigest,item.catalogGeneration].join('/');
const selected=ref(options.value.map(stage=>stage.items.length===1?key(stage.items[0]):''));
const chosen=computed(()=>options.value.map((stage,i)=>stage.items.find(item=>key(item)===selected.value[i])));
</script>
<template>
  <details class="temperature-sample">
    <summary>机组 · 驱动端温度</summary>
    <PointPicker :client="client" :space="space" :busy="busy" @select="value=>{live=true;point=value}"/>
    <p v-if="point">已选 {{point.associate.groupId}} · {{point.input.templatePointId}} · R{{point.input.snapshot.revision}}。目标 A 需另行授权。</p>
    <p v-else-if="!live">固定样本，快照 R1。P101、P102 共用一个 reading 端口，结果目标为 A。保存前请核对绑定和授权。</p>
    <label v-for="(stage,i) in options" :key="stage.type">{{stage.label}}
      <select v-model="selected[i]" :disabled="busy">
        <option value="">{{stage.items.length?'选择版本':'缺少匹配的包'}}</option>
        <option v-for="item in stage.items" :key="key(item)" :value="key(item)">
          v{{item.packageVersion}} · 代次 {{item.catalogGeneration}} · {{item.packageDigest.slice(7,15)}}
        </option>
      </select>
    </label>
    <button class="primary" :disabled="busy||!chosen.every(Boolean)||(live&&!point)" @click="emit('apply',chosen,point)">添加四个节点</button>
  </details>
</template>
