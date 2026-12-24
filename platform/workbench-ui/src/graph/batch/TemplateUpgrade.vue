<script setup>
import {ref,shallowRef,watch,onBeforeUnmount} from 'vue';
import {ScenarioApi} from '../../api/scenario-api.js';
import {canonicalWireValue} from '../../preview/wire-values.js';
import {compareTemplate,upgradePatch} from './template-upgrade.js';

const props = defineProps({client:Object,space:String,state:Object,active:Boolean,ready:Boolean});
const emit = defineEmits(['apply']);
const api = new ScenarioApi(props.client,props.space);
const dialog = ref(), diff = shallowRef(), choice = ref(''), error = ref(''), busy = ref(false);
let ticket = 0;
function clear() {
  ticket++;
  diff.value = null;
  choice.value = error.value = '';
  busy.value = false;
}
// 后台计划预览也会更新编辑状态。仅切页或草稿本身变更时丢弃本次核对。
watch([() => props.active,() => props.state.draft],() => dialog.value?.close());
onBeforeUnmount(clear);
async function read(apply = false) {
  if (busy.value || !props.ready) return;
  if (!apply) dialog.value.showModal();
  busy.value = true;
  const index = ++ticket, base = props.state.draft;
  const current = () => index === ticket && dialog.value?.open && props.active && props.state.draft === base;
  try {
    const items = await api.directory();
    if (!current()) return;
    const next = compareTemplate(items,props.state);
    if (apply) {
      if (canonicalWireValue(next) !== canonicalWireValue(diff.value)) throw new Error('模板修订已变化，请重新核对。');
      emit('apply',{base,change:upgradePatch(props.space,props.state,next,choice.value)});
      dialog.value.close();
    } else {
      diff.value = next;
      choice.value = next.choice;
    }
  } catch (cause) {
    if (!current()) return;
    diff.value = null;
    error.value = /^[\u4e00-\u9fff]/.test(cause.message) ? cause.message : '无法核对模板，请检查目录权限和修订。';
  } finally {
    if (index === ticket) busy.value = false;
  }
}
</script>

<template>
  <button class="secondary" :disabled="!ready" @click="read()">模板升级</button>
  <span v-if="state.draft.editor.parameterUpgrade">已核对参数 R{{state.draft.editor.parameterUpgrade.revision}}</span>
  <Teleport to="body">
    <dialog ref="dialog" aria-labelledby="upgrade-heading" @close="clear">
      <header class="section-heading">
        <h2 id="upgrade-heading">模板升级 · 三方差异</h2>
        <button class="text-button" @click="dialog.close()">关闭</button>
      </header>
      <p v-if="busy" role="status">核对当前发布版本…</p>
      <p v-if="error" role="alert">{{error}}</p>
      <fieldset v-if="diff" :disabled="busy">
        <h3>{{diff.to.label}} · {{diff.node.nodeId}}</h3>
        <div class="versions">
          <div>原版 R{{diff.base}}<strong>{{Number(diff.from.defaultValue)/1000}} 秒</strong></div>
          <div>当前草稿<strong>{{Number(diff.local)/1000}} 秒</strong></div>
          <div>新版 R{{diff.latest}}<strong>{{Number(diff.to.defaultValue)/1000}} 秒</strong></div>
        </div>
        <p v-if="diff.conflict" class="notice">参数冲突，请选择处理方式。{{diff.canKeep?'':'当前值超出新版范围。'}}</p>
        <p>新版允许 {{diff.to.range.min}} 至 {{diff.to.range.max}} ms。{{diff.to.constraint}}</p>
        <label><input type="radio" v-model="choice" value="local" :disabled="!diff.canKeep">保留当前值</label>
        <label><input type="radio" v-model="choice" value="latest">采用新版默认</label>
        <p>仅更新已声明的参数。保留原图、输入绑定、输出目标和来源记录，保存后需重新试算。</p>
        <button class="primary" :disabled="!choice || !ready" @click="read(true)">应用到当前草稿</button>
      </fieldset>
    </dialog>
  </Teleport>
</template>

<style scoped>
dialog{width:min(610px,94vw);padding:22px;color:var(--ink);background:var(--surface);border:1px solid var(--line);border-radius:10px;overflow-wrap:anywhere}
dialog::backdrop{background:#071a3466}
h2{margin:0}
.versions{display:grid;grid-template-columns:repeat(3,1fr);gap:6px;margin-bottom:16px}
.versions div{background:var(--raised);padding:12px}
.versions div:nth-child(2){background:var(--tint)}
strong{display:block;font-size:20px;margin-top:6px}
label{display:inline-flex;align-items:center;gap:6px;margin:0 16px 12px 0}
@media(max-width:520px){.versions div{padding:6px}strong{font-size:16px}}
</style>
