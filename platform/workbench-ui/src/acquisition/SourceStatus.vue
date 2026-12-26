<script setup>
import {ref, onBeforeUnmount} from 'vue';
import {statusOf} from './observation.js';

defineProps({observed:Object, connected:Boolean, loading:Boolean});
const now = ref(Date.now());
const timer = setInterval(() => { now.value = Date.now(); }, 1000);
onBeforeUnmount(() => clearInterval(timer));
const time = new Intl.DateTimeFormat('zh-CN', {
  timeZone:'Asia/Shanghai', dateStyle:'short', timeStyle:'medium', hour12:false
});
</script>

<template>
  <dl aria-label="来源观测">
    <div>
      <dt>来源连接</dt>
      <dd>{{ loading ? '核对中…' : connected ? '已核对实例' : '未知' }}</dd>
    </div>
    <div v-for="(title,key) in {reception:'实时接收',backup:'原始备份'}" :key="key">
      <dt>{{ title }}</dt>
      <dd>{{ statusOf(observed?.[key], now, observed?.unavailable) }}</dd>
      <small v-if="observed?.[key]">最后观测 {{ time.format(observed[key].at) }} 北京时间</small>
      <small v-else>尚无观测</small>
      <small v-if="observed?.[key]?.committed">最近确认提交 {{ time.format(observed[key].committed) }} 北京时间</small>
    </div>
  </dl>
  <p v-if="observed?.unavailable" class="muted">上次来源 {{ observed.sourceInstanceId }}，请刷新来源重新核对。</p>
</template>

<style scoped>
dl{display:grid;grid-template-columns:1fr 1.4fr 1.4fr;margin:12px 0;gap:12px;background:var(--raised);padding:12px}
small{display:block}
dt,small{color:var(--muted);font-size:13px}
dd{margin:2px 0;font-weight:600}
@media(max-width:700px){
  dl{grid-template-columns:1fr}
  dl div{display:grid;grid-template-columns:72px 1fr;align-items:center}
  small{grid-column:2}
}
</style>
