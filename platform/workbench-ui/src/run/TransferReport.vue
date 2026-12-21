<script setup>
import {deliveryLabel,transfers} from './diagnostics.js';
defineProps({row:Object});
</script>

<template>
  <section v-if="row.transfer&&(row.transfer.segments.length||row.ACTIVATE||row.ROLLBACK)"
    class="transfer" aria-label="版本交接">
    <h3>版本交接</h3>
    <p>本版已提交 {{row.transfer.commitSeq}} 帧 · 下一位置 {{row.transfer.nextPosition}}</p>
    <template v-for="(name,key) in transfers" :key="key">
      <div v-if="row[key]">
        <strong>{{name}} · {{row[key].from}} → {{row[key].to}}</strong>
        <p v-if="row[key].affected.length" class="notice" role="alert">
          无法继承状态。受影响节点 {{row[key].affected.join('、')}}。{{row[key].differences.join('。')}}
        </p>
        <p v-else>上游依赖与状态格式兼容。按最新提交接续，确认时复核写权。</p>
      </div>
    </template>
    <details v-for="segment in row.transfer.segments" :key="segment.epoch">
      <summary>{{segment.version}} · 代次 {{segment.epoch}} · 切点 {{segment.nextPosition}} · 原交付责任</summary>
      <code>{{segment.frameDigest}}</code>
      <p v-if="!segment.deliveries.length">本段无输出，已提交 {{segment.commitSeq}} 帧。</p>
      <p v-for="item in segment.deliveries" :key="item.effectId">
        {{item.targetId}} R{{item.bindingVersion}} · {{deliveryLabel(item.state)}}
        <code>{{item.effectId}}</code>
        <code v-if="item.attemptId">{{item.attemptId}}</code>
        <code v-if="item.receiptId">{{item.receiptId}}</code>
      </p>
    </details>
  </section>
</template>

<style scoped>
.transfer{min-width:0;flex-basis:100%;padding:.7rem 0;border-block:1px solid var(--line);overflow-wrap:anywhere}
.transfer p,.transfer h3{margin:.3rem 0}
.transfer details{margin:.4rem 0}
summary{cursor:pointer}
code{display:block;white-space:normal}
</style>
