<script setup>
import {primary} from './routes.js';
import {useWorkspace} from './workspace.js';
import SignalIcon from '../components/SignalIcon.vue';

defineProps({view:{type:String,required:true}});
defineEmits(['navigate']);
const {access}=useWorkspace();
</script>
<template>
  <main v-if="view==='home'" class="entry-page">
    <h1>工作台首页</h1>
    <section class="home-guide">
      <svg viewBox="0 0 420 90" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
        <path d="M0 45H38L48 24 60 62 77 10 91 75 105 45H158M247 45H304V22H350V55H420"/>
        <rect x="158" y="14" width="89" height="62" rx="6"/>
        <path d="M181 42H224M181 52H210"/>
        <circle cx="158" cy="45" r="5"/><circle cx="247" cy="45" r="5"/>
      </svg>
      <h2>{{access.graphWrite?'从一条规则开始':'查看空间规则'}}</h2>
      <p>{{access.graphWrite?'选择输入和处理算子，在画布上连接端口，预览计算计划。':'按名称查找规则，查看已保存的节点与连线。'}}</p>
      <button class="primary" @click="$emit('navigate','graph')">打开规则工作台 <SignalIcon name="arrow"/></button>
    </section>
    <div class="home-actions">
      <button @click="$emit('navigate','catalog')"><SignalIcon name="box"/>查看可用算子</button>
      <button @click="$emit('navigate','run')"><SignalIcon name="run"/>查询运行状态</button>
    </div>
  </main>
  <main v-else class="entry-page">
    <h1>{{primary(view).title}}</h1>
    <section class="resource-empty">
      <SignalIcon :name="primary(view).icon"/>
      <h2>{{view==='ingress'?'采集目录尚未接入':'资产目录尚未接入'}}</h2>
      <p>当前版本暂不提供{{view==='ingress'?'来源与采集点':'设备与测点绑定'}}查询。</p>
      <button @click="$emit('navigate','home')">前往首页</button>
    </section>
  </main>
</template>
