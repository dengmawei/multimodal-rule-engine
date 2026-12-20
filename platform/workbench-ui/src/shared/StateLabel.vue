<script setup>
import {computed} from 'vue';
import {displayState} from './interaction.js';

const props = defineProps({state:String});
const presentation = computed(() => displayState(props.state));
</script>
<template>
  <strong class="state-label" :class="presentation.tone">{{presentation.label}}</strong>
</template>
<style scoped>
.state-label{display:inline-flex;align-items:center;gap:7px;white-space:nowrap}
.state-label::before{content:"";width:7px;height:7px;border-radius:50%;background:currentColor}
.normal{color:var(--good,var(--cyan))}
.pending{color:var(--amber)}
.state-label.error{color:var(--red);background:none;border:0;padding:0;margin:0}
</style>
