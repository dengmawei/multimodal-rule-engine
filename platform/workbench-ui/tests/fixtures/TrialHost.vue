<script setup>
import {ref,onUnmounted} from 'vue';
import RuleViews from '../../src/shared/RuleViews.vue';
import IsolatedTrial from '../../src/preview/IsolatedTrial.vue';
import {createTrialSession} from '../../src/preview/trial-session.js';
import {trialTransport} from '../../src/preview/isolated-trial.js';
import {WorkbenchApi} from '../../src/api/workbench-api.js';
import '../../src/style.css';

const {context,resolved,rows}=window.fixture;
const owner=new AbortController();
const api=new WorkbenchApi({origin:location.origin,bearer:'x'.repeat(32),scope:owner.signal});
const service={
  ...trialTransport(api),
  resolve:async()=>resolved,
  outputs:async({reportId,actualOutputId})=>({reportId,actualOutputId,rows})
};
const tab=ref('trial'),focus=ref(''),denied=ref(false);
const session=createTrialSession({service,signal:owner.signal,onDenied:()=>denied.value=true});
session.update(context);
onUnmounted(()=>owner.abort());
function locate({nodeId,focusPort}){
  focus.value=nodeId+' / '+focusPort;
  tab.value='canvas';
}
function edit(){
  context.base.localRevision++;
  context.saved=false;
  session.update(context);
}
</script>
<template>
  <main>
    <p v-if="denied" role="alert">访问权限已撤回</p>
    <template v-else>
      <header>
        <h1>隔离试算 · 固定响应</h1>
        <button @click="session.replace(resolved.steps)">载入样本</button>
        <button @click="edit">修改参数</button>
        <button @click="owner.abort()">退出会话</button>
      </header>
      <RuleViews v-model="tab" :binding="context.preview.data.draft.graph">
        <template #trial><IsolatedTrial :session="session" @locate="locate"/></template>
        <template #canvas><p>定位 {{focus}}</p></template>
      </RuleViews>
    </template>
  </main>
</template>
<style scoped>
main{max-width:1440px;margin:auto}
header{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:16px}
h1{margin:0 auto 0 0;font-size:18px}
</style>
