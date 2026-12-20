<script setup>
import {ref, watch} from 'vue';
import StateLabel from './StateLabel.vue';

const props = defineProps({
  command:{type:Object, required:true},
  title:{type:String, required:true},
  allowSubmit:Boolean,
  allowVerify:Boolean
});
const emit = defineEmits(['cancel']);
const dialog = ref(null);
function close() {
  dialog.value.close();
  if (props.command.state.phase === 'READY') emit('cancel');
}
watch(() => props.command, () => dialog.value?.close());
</script>
<template>
  <div v-if="command.state.phase!=='EXPIRED'" class="command">
    <button v-if="command.state.phase==='READY'" type="button" class="primary"
      :disabled="!allowSubmit" @click="dialog.showModal()">{{title}}</button>
    <button v-else type="button" class="secondary" @click="dialog.showModal()">
      <StateLabel :state="command.state.phase"/> 查看请求
    </button>
    <dialog ref="dialog" :aria-label="title" @cancel.prevent="close">
      <h2>{{title}}</h2>
      <slot/>
      <p class="muted">原请求 ID　<code>{{command.state.requestId}}</code></p>
      <div v-if="command.state.phase!=='READY'" role="status">
        <StateLabel :state="command.state.phase"/>
        <p v-if="command.state.phase==='UNCONFIRMED'">请按原请求查证，避免重复提交。</p>
        <p v-else-if="['SUBMITTING','VERIFYING'].includes(command.state.phase)">关闭窗口后，已发出的请求仍会继续处理。</p>
        <p v-else>{{command.state.message}}</p>
      </div>
      <div class="actions">
        <button type="button" class="secondary" autofocus @click="close">{{command.state.phase==='READY'?'取消':'关闭'}}</button>
        <button v-if="command.state.phase==='READY'" type="button" class="primary"
          :disabled="!allowSubmit" @click="allowSubmit && command.submit()">确认提交</button>
        <button v-if="command.state.phase==='UNCONFIRMED'" type="button" class="primary"
          :disabled="!allowVerify" @click="allowVerify && command.verify()">查证原请求</button>
      </div>
    </dialog>
  </div>
</template>
<style scoped>
dialog{max-width:min(440px,92vw);max-height:90dvh;border:1px solid var(--line);border-radius:8px;
  background:var(--surface);color:var(--ink);padding:22px;overflow-wrap:anywhere}
dialog::backdrop{background:#020c18aa}
.actions{justify-content:flex-end;margin-top:18px}
</style>
