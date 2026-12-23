<script setup>
import {computed,ref,watch} from 'vue';
import {kinds} from './directory-tree.js';

const props = defineProps({data:Object,id:String,group:Boolean,edges:Array});
const emit = defineEmits(['preview']);
const relations = computed(() =>
  /** @type {Array<{kind:string,role:string,target:string}>} */ (props.edges));
const options = props.group ? ['TREE','GROUP_POINT'] : props.data.groups.length ? ['PART','PRODUCTION'] : ['PART'];
const kind = ref(options[0]), role = ref(''), target = ref('');
const targets = computed(() => {
  if (kind.value === 'TREE') return props.data.groups.map(g => g.groupId).filter(id => id !== props.id);
  const members = props.data.groups.find(g => g.groupId === props.id)?.members ?? [];
  return props.data.assets.map(a => a.assetId).filter(id => props.group ? !members.includes(id) : id !== props.id);
});
watch(targets,ids => {target.value = ids[0] ?? '';},{immediate:true});
function preview(edge,active) {
  emit('preview',{expectedRevision:props.data.directoryRevision,parent:props.id,
    kind:edge.kind,target:edge.target,role:edge.role,active});
}
</script>

<template>
  <h4>关系管理</h4>
  <div class="edge" v-for="(edge,i) in relations" :key="i">
    {{kinds[edge.kind]}} · {{edge.role}} → {{edge.target}}
    <button v-if="data.writable" class="text-button danger" @click="preview(edge,false)">预检移除</button>
  </div>
  <small v-if="!edges.length">尚未建立对外关系</small>
  <small v-if="!data.groups.length">建立机组后可查看生产关联。</small>
  <form v-if="data.writable" @submit.prevent="preview({kind,role,target},true)">
    <label>关系类型<select aria-label="关系类型" v-model="kind"><option v-for="key in options" :key="key" :value="key">{{kinds[key]}}</option></select></label>
    <label>角色<input v-model.trim="role" maxlength="128" required placeholder="角色 ID"></label>
    <label>目标<select aria-label="目标" v-model="target" required><option v-for="id in targets" :key="id">{{id}}</option></select></label>
    <button :disabled="!target">预检关系</button>
  </form>
</template>

<style scoped>
h4{margin:18px 0 6px}
.edge{display:flex;align-items:center;justify-content:space-between;border-top:1px solid var(--line);padding:6px 0}
form{display:grid;grid-template-columns:1fr 1fr 1fr auto;gap:10px;align-items:end;margin-top:8px}
label{display:grid;gap:5px;min-width:0}
select,input{min-width:0;width:100%}
@media(max-width:700px){form{grid-template-columns:repeat(2,minmax(0,1fr))}}
</style>
