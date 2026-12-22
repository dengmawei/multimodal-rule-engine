<script setup>
import {computed, inject, nextTick, onBeforeUnmount, ref, shallowRef, watch} from 'vue';
import {workspaceKey} from '../shell/workspace.js';
import {LatestRead} from '../catalog/latest-read.js';
import {readFailure, sameObject} from './interaction.js';

/** @typedef {{id:string, revision:string, label:string, detail?:string, disabled?:boolean, data?:any}} Choice */
const props = defineProps({
  scope:{type:String, required:true},
  label:{type:String, required:true},
  choiceClass:String,
  placeholder:{type:String, default:'按名称或 ID 查找'},
  empty:{type:String, default:'暂无可选对象'},
  items:{type:/** @type {import('vue').PropType<Choice[]>} */ (Array), default:() => []},
  phase:{type:String, default:'READY'},
  read:Function,
  selected:Object,
  restore:Object,
  remember:String,
  cancellable:Boolean,
  disabled:Boolean
});
const emit = defineEmits(['select', 'cancel', 'retry']);
const viewport = ref(null);
const query = ref('');
const remote = shallowRef([]);
const remotePhase = ref('LOADING');
const phase = computed(() => props.read ? remotePhase.value : props.phase);
const latest = new LatestRead();
const matches = computed(() => {
  if (props.read) return remote.value;
  const term = query.value.trim().toLowerCase();
  return props.items.filter(row => [row.label, row.id, row.detail].join(' ').toLowerCase().includes(term));
});
const localSelection = shallowRef(null);
const selection = computed(() => props.selected === undefined ? localSelection.value : props.selected);
let position;
const workspace=inject(workspaceKey,null);
const page=computed(()=>props.remember && workspace?.page?.value?.view===props.remember
  ? workspace.page.value : null);
const key=computed(()=>JSON.stringify(['list',props.scope]));
function remember(selected=selection.value) {
  const saved={scope:props.scope, query:query.value, selected, scrollTop:viewport.value.scrollTop};
  if (!position) page.value?.filters.set(key.value,saved);
  return saved;
}

function search() {
  if (!props.read) return;
  remote.value = [];
  remotePhase.value = 'LOADING';
  const {scope, read} = props;
  const term = query.value.trim();
  void latest.run(() => read(term, scope), rows => {
    if (!Array.isArray(rows)) throw new Error('INVALID_LIST');
    remote.value = rows;
    remotePhase.value = 'READY';
  }, error => { remotePhase.value = readFailure(error); });
}

// 空间或授权代次变化后，不沿用前一会话的筛选、选中行或读取结果。
watch([() => props.scope, () => props.read, page], () => {
  latest.invalidate();
  position = page.value?.filters.get(key.value) ?? (props.restore?.scope === props.scope ? props.restore : null);
  localSelection.value = position?.selected;
  query.value = position?.query ?? '';
  if (viewport.value) viewport.value.scrollTop = 0;
  search();
}, {immediate:true});
onBeforeUnmount(() => latest.invalidate());

function filter(event) {
  position = null;
  query.value = event.target.value;
  viewport.value.scrollTop = 0;
  remember();
  search();
}
function choose(item) {
  if (props.disabled || item.disabled || phase.value !== 'READY') return;
  const selected = {id:item.id, revision:item.revision};
  localSelection.value = selected;
  emit('select', item, remember(selected));
}

// 只在本次返回的列表完成读取后恢复。原修订已失效时不定位到同名或新版对象。
watch([phase, matches, page], async () => {
  const saved = position;
  if (!saved || phase.value !== 'READY') return;
  await nextTick();
  if (!viewport.value || position !== saved || phase.value !== 'READY') return;
  viewport.value.scrollTop = saved.scrollTop;
  if (sameObject(saved.selected,selection.value)) {
    viewport.value.querySelector('[aria-pressed="true"]')?.focus({preventScroll:true});
  }
  position = null;
}, {immediate:true});
</script>

<template>
  <div class="object-list">
    <div class="search-tools">
      <input type="search" :aria-label="label" :placeholder="placeholder" :value="query" @input="filter">
      <slot name="tools"/>
      <button v-if="cancellable" type="button" class="text-button" @click="emit('cancel')">取消选择</button>
    </div>
    <div ref="viewport" class="object-results" :aria-busy="phase==='LOADING'" @scroll="page && remember()">
      <p v-if="phase==='LOADING'" class="muted" role="status">正在读取…</p>
      <p v-else-if="phase==='DENIED'" class="error" role="alert">无权读取，请核对空间和授权。</p>
      <div v-else-if="phase!=='READY'" class="error" role="alert">
        读取失败，当前状态未知。
        <button class="text-button" type="button" @click="read ? search() : emit('retry')">重试读取</button>
      </div>
      <p v-else-if="!matches.length" class="muted" role="status">{{query.trim()?'没有匹配项，请调整筛选条件。':empty}}</p>
      <div v-for="item in phase==='READY' ? matches : []" :key="JSON.stringify([item.id,item.revision])"
        class="object-entry" :class="{selected:sameObject(item,selection)}">
        <button :class="choiceClass || 'object-choice'" type="button" :disabled="disabled || item.disabled"
          :aria-pressed="sameObject(item,selection)" @click="choose(item)">
          <slot :item="item">
            <span><strong>{{item.label}}</strong><small>{{item.detail}}</small></span>
            <code>{{item.id}}</code><small>修订 {{item.revision}}</small>
          </slot>
        </button>
        <slot name="actions" :item="item"/>
      </div>
    </div>
  </div>
</template>

<style scoped>
.object-list{min-width:0;display:grid;gap:12px;grid-template-columns:minmax(0,1fr)}
.search-tools,.object-entry{display:flex;align-items:center;gap:8px}
.search-tools input{margin:0;min-width:0;flex:1}
.object-results{overflow:auto;max-height:min(52vh,520px)}
.object-results>p{margin:10px 0}
.object-entry{border-block-end:1px solid var(--line)}
.object-choice{display:grid;flex:1;min-width:0;grid-template-columns:minmax(0,1fr) minmax(20%,auto) auto;
  text-align:left;justify-items:start;overflow-wrap:anywhere;border:0;background:transparent;padding:var(--row,12px) 12px}
.object-entry>button:focus-visible{outline-offset:-3px}
.object-choice :deep(small){display:block}
.selected{background:var(--tint,color-mix(in srgb,var(--cyan) 9%,transparent));box-shadow:inset 3px 0 var(--cyan)}
.object-choice :deep(code){color:var(--cyan)}
@media(max-width:600px){
  .object-choice{grid-template-columns:minmax(0,1fr) auto;gap:4px 8px}
  .object-choice :deep(span){grid-column:1/-1}
}
</style>
