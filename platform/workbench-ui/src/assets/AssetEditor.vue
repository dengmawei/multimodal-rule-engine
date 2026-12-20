<script setup>
import {computed, ref, watch} from 'vue';
import {types} from './model.js';
import {validId} from '../acquisition/stream.js';

const props = defineProps({kind:String, data:Object, current:Object, busy:Boolean});
const emit = defineEmits(['submit','cancel']);
const titles = {templates:'新建模板',assets:'新建实例',extensions:'扩展业务点',groups:'新建机组'};
const id = ref(props.current?.assetId ?? props.current?.groupId ?? '');
const name = ref(''), templateId = ref(props.data.templates[0]?.templateId ?? '');
const template = computed(() => props.data.templates.find(t => t.templateId === templateId.value));
const ids = ref([]);
watch(template,t => { ids.value = t?.points.map(() => '') ?? []; },{immediate:true});
const members = ref([...(props.current?.members ?? [])]);
const newPoint = () => ({id:'',name:'',pointCode:'',type:'FLOAT64',unit:''});
const points = ref([newPoint()]);
const invalid = computed(() => {
  if (!validId(id.value)) return 'ID 须以字母或数字开头，最多 128 个字符。';
  if (props.kind === 'groups') return members.value.length ? '' : '至少选择一个成员。';
  if (props.kind === 'assets') {
    if (!template.value) return '请先新建模板。';
    if (!ids.value.every(validId) || new Set(ids.value).size !== ids.value.length) return '请为每个继承点填写独立的业务点 ID。';
    return '';
  }
  const codes = new Set(props.current?.points.map(p => p.pointCode));
  const used = new Set(props.current?.points.map(p => p.businessPointId));
  for (const point of points.value) {
    if (!validId(point.id) || !validId(point.pointCode)) return '请填写有效的测点 ID 和点码。';
    if (used.has(point.id) || codes.has(point.pointCode)) return 'ID 或点码已使用，不能覆盖已有业务点。';
    used.add(point.id);
    codes.add(point.pointCode);
  }
  return '';
});
const attempted = ref(false);
function submit() {
  attempted.value = true;
  if (invalid.value || props.busy) return;
  let body;
  if (props.kind === 'groups') body = {members:members.value};
  else if (props.kind === 'assets') body = {name:name.value,templateId:templateId.value,
    templateRevision:template.value.revision,points:template.value.points.map((p,i) =>
      ({templatePointId:p.templatePointId,businessPointId:ids.value[i]}))};
  else {
    const key = props.kind === 'templates' ? 'templatePointId' : 'businessPointId';
    const specs = points.value.map(({id,...fields}) => ({[key]:id,...fields}));
    body = props.kind === 'templates' ? {name:name.value,points:specs} : {point:specs[0]};
  }
  emit('submit',{kind:props.kind,id:id.value,expectedRevision:props.current?.revision ?? '0',body});
}
</script>

<template>
  <form @submit.prevent="submit">
    <h2>{{current && kind==='groups' ? '编辑成员' : titles[kind]}} {{current ? id : ''}}</h2>
    <fieldset :disabled="busy">
      <div v-if="!current" class="fields">
        <label>{{ {templates:'模板',assets:'实例',groups:'机组'}[kind] }} ID<input v-model.trim="id" maxlength="128" required></label>
        <label v-if="kind!=='groups'">名称<input v-model.trim="name" required maxlength="128" pattern=".*\S.*"></label>
      </div>
      <template v-if="kind==='groups'">
        <p class="muted">提交完整成员清单，缺绑成员仍计入范围。已冻结的快照保持原样。</p>
        <label v-for="asset in data.assets" :key="asset.assetId" class="member">
          <input v-model="members" type="checkbox" :value="asset.assetId">{{asset.assetId}}　{{asset.name}}
        </label>
        <p v-if="!data.assets.length">请先新建实例。</p>
      </template>
      <template v-else-if="kind==='assets'">
        <label>继承模板<select v-model="templateId" required>
          <option v-for="t in data.templates" :key="t.templateId" :value="t.templateId">{{t.name}} · {{t.templateId}}</option>
        </select></label>
        <label v-for="(p,i) in template?.points" :key="p.templatePointId">{{p.name}}（{{p.pointCode}} · {{p.type}} {{p.unit}}）业务点 ID
          <input v-model.trim="ids[i]" required maxlength="128">
        </label>
      </template>
      <template v-else>
        <p v-if="current" class="muted">仅为此实例添加新业务点，继承点保持只读。</p>
        <div v-for="(p,i) in points" :key="i" class="fields point">
          <label>测点 ID<input v-model.trim="p.id" required maxlength="128"></label>
          <label>测点名称<input v-model.trim="p.name" required pattern=".*\S.*" maxlength="128"></label>
          <label>点码<input v-model.trim="p.pointCode" required maxlength="128"></label>
          <label>类型<select v-model="p.type"><option v-for="type in types" :key="type">{{type}}</option></select></label>
          <label>单位<input v-model.trim="p.unit" required pattern=".*\S.*" maxlength="32"></label>
          <button v-if="points.length>1" type="button" class="text-button danger" @click="points.splice(i,1)">移除此点</button>
        </div>
        <button v-if="!current" type="button" class="text-button" @click="points.push(newPoint())">添加模板测点</button>
      </template>
    </fieldset>
    <p v-if="attempted && invalid" class="error" role="alert">{{invalid}}</p>
    <div class="actions">
      <button type="button" :disabled="busy" @click="emit('cancel')">取消</button>
      <button class="primary" :disabled="busy">保存{{kind==='groups' ? '完整清单' : ''}}</button>
    </div>
  </form>
</template>

<style scoped>
.fields{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:0 14px;align-items:end}
.point,.member{border-top:1px solid var(--line);padding-block:10px}
label{display:grid;gap:5px;min-width:0}
input,select{min-width:0}
label.member{display:flex;align-items:center;gap:10px}
@media(max-width:470px){.fields{grid-template-columns:1fr}}
</style>
