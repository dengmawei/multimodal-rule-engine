<script setup>
import {computed,onBeforeUnmount,ref,shallowRef,watch} from 'vue';
import {LatestRead} from '../catalog/latest-read.js';
import {GraphApi} from '../api/graph-api.js';
const props = defineProps({client:{type:Object,required:true},space:{type:String,required:true},binding:{type:Object,required:true},
  nodeId:{type:String,required:true}});
const boundary = shallowRef(props.binding),graph = ref(props.binding.graphId),revision = ref(props.binding.revision);
const busy = ref(false),error = ref(''), reads = new LatestRead();
const source = ref(''),sink = ref(''),sourcePort = ref(''),sinkPort = ref(''),inputPort = ref(''),outputPort = ref('');
const ports = (node,direction) => (node?.ports || []).filter(port=>port.direction===direction).map(port=>port.portId);
const node = computed(()=>props.binding.bindings.find(item=>item.nodeId===props.nodeId));
const sources = computed(() => (boundary.value?.bindings || []).filter(item=>ports(item,'OUTPUT').length && !ports(item,'INPUT').length));
const sinks = computed(() => (boundary.value?.bindings || []).filter(item=>ports(item,'INPUT').length && !ports(item,'OUTPUT').length));
const sourcePorts = computed(()=>ports(sources.value.find(item=>item.nodeId===source.value),'OUTPUT'));
const sinkPorts = computed(()=>ports(sinks.value.find(item=>item.nodeId===sink.value),'INPUT'));
function single(list) { return list.length===1 ? list[0] : ''; }
watch(sources,items=>{source.value=single(items.map(item=>item.nodeId));},{immediate:true});
watch(sinks,items=>{sink.value=single(items.map(item=>item.nodeId));},{immediate:true});
watch(sourcePorts,values=>{sourcePort.value=single(values);},{immediate:true});
watch(sinkPorts,values=>{sinkPort.value=single(values);},{immediate:true});
watch(node,item=>{inputPort.value=single(ports(item,'INPUT'));outputPort.value=single(ports(item,'OUTPUT'));},{immediate:true});
watch([graph,revision],()=>{reads.invalidate();boundary.value=null;busy.value=false;error.value='';},{flush:'sync'});
onBeforeUnmount(()=>reads.invalidate());
function load() {
  busy.value=true;error.value='';
  reads.run(()=>new GraphApi(props.client,props.space).contractReport(graph.value.trim(),revision.value.trim()),
    result=>{boundary.value=result;busy.value=false;},()=>{busy.value=false;error.value='读取失败，请核对边界图修订和读取权限。';});
}
function selection() {
  if (!boundary.value || ![source.value,sink.value,sourcePort.value,sinkPort.value,inputPort.value,outputPort.value].every(Boolean)) {
    throw new Error('请选择已保存的样本来源、捕获目标及四个连接端口。');
  }
  return {snapshotDigest:props.binding.snapshotDigest,boundaryGraphId:boundary.value.graphId,boundaryRevision:boundary.value.revision,
    boundarySnapshotDigest:boundary.value.snapshotDigest,sourceNodeId:source.value,sourcePort:sourcePort.value,
    inputPort:inputPort.value,outputPort:outputPort.value,sinkNodeId:sink.value,sinkPort:sinkPort.value};
}
defineExpose({selection});
</script>
<template>
  <section aria-label="单节点包装图">
    <h3>单节点输入与捕获</h3>
    <p class="muted">选择已保存的来源和捕获节点，为选中计算节点连接输入和输出。可以从同一空间的另一规则修订取用边界。</p>
    <div class="debug-row">
      <label>边界规则 ID<input v-model="graph" required></label><label>边界修订<input v-model="revision" required></label>
      <button type="button" class="secondary" :disabled="busy" @click="load">读取边界修订</button></div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div v-if="boundary" class="debug-fields">
      <label>样本来源节点<select v-model="source" required><option value="">选择来源</option><option v-for="item in sources" :key="item.nodeId">{{ item.nodeId }}</option></select></label>
      <label>来源输出端口<select v-model="sourcePort" required><option value="">选择端口</option><option v-for="id in sourcePorts" :key="id">{{ id }}</option></select></label>
      <label>选中节点输入端口<select v-model="inputPort" required><option value="">选择端口</option><option v-for="id in ports(node,'INPUT')" :key="id">{{ id }}</option></select></label>
      <label>选中节点输出端口<select v-model="outputPort" required><option value="">选择端口</option><option v-for="id in ports(node,'OUTPUT')" :key="id">{{ id }}</option></select></label>
      <label>捕获目标节点<select v-model="sink" required><option value="">选择目标</option><option v-for="item in sinks" :key="item.nodeId">{{ item.nodeId }}</option></select></label>
      <label>捕获输入端口<select v-model="sinkPort" required><option value="">选择端口</option><option v-for="id in sinkPorts" :key="id">{{ id }}</option></select></label>
    </div>
  </section>
</template>
