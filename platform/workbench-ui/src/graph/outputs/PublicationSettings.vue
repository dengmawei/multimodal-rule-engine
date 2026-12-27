<script setup>
import {computed} from 'vue';
import {canExpire,canReplace,defaultPublication,stages} from './publication.js';

const props = defineProps({config:{type:Object,required:true},profile:{type:Object,required:true}});
const emit = defineEmits(['change']);
const publication = computed(() => props.config.publication);
const complete = computed(() => props.config.fields.some(f => props.profile.roles[f.source] === 'COMPLETE'));
const replaceable = computed(() => canReplace(props.profile,props.config.kind));

function change(key,event) {
  const next={...publication.value,[key]:event.target.value};
  if(key==='retention'){
    if(next.retention==='UNTIL_EXPIRY')next.expiryMillis=props.profile.expiryMillis;
    else delete next.expiryMillis;
  }
  emit('change',next);
}
</script>

<template>
  <button v-if="!publication" type="button" @click="emit('change',defaultPublication(profile))">启用发布口径</button>
  <template v-else>
    <div class="settings">
      <label>发布阶段
        <select :value="publication.stage" @change="change('stage',$event)">
          <template v-if="profile.periodicResult">
            <option value="FINAL">{{stages.FINAL}}</option>
            <option value="SNAPSHOT_AND_FINAL" :disabled="complete">{{stages.SNAPSHOT_AND_FINAL}}</option>
          </template>
          <option v-else value="UPDATE">{{stages.UPDATE}}</option>
        </select>
      </label>
      <template v-if="config.kind==='HTTP'">
        <label>可靠性
          <select :value="publication.retention" @change="change('retention',$event)">
            <option value="ALL">逐份保留</option>
            <option value="LATEST" :disabled="!replaceable">只保留最新值</option>
            <option v-if="canExpire(profile,config.kind)" value="UNTIL_EXPIRY">按有效期保留</option>
          </select>
        </label>
        <label>发送方式
          <select :value="publication.mode" @change="change('mode',$event)">
            <option value="SINGLE">逐条</option>
            <option value="BATCH" :disabled="!profile.allowBatch">批量</option>
          </select>
        </label>
      </template>
    </div>
    <p v-if="complete">仅写入完整定稿。部分、缺失和等待期间不沿用上期数值。</p>
    <p v-else-if="profile.periodicResult">同一周期按修订替换。已确认量可含部分结果，定稿时仍须核对完整程度。</p>
    <p v-if="config.kind==='HTTP'">
      <template v-if="publication.retention==='LATEST'">仅覆盖同对象未领取、未尝试的展示值。在途或回执未知时保留原责任。</template>
      <template v-else-if="publication.retention==='UNTIL_EXPIRY'">按授权保留 {{publication.expiryMillis}} ms。过期仅跳过未发送项并记账，不清除未决尝试。</template>
      <template v-else-if="!replaceable">该目标不允许覆盖待交付结果。</template>
      <template v-else>逐份登记责任，回执未知时按原尝试核对。</template>
      {{profile.allowBatch ? '' : '目标未声明批量能力。'}}
    </p>
  </template>
</template>

<style scoped>
.settings{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,132px),1fr));gap:10px}
select{display:block;width:100%;margin-top:5px}
p{font-size:13px;margin:8px 0 14px;color:var(--muted)}
</style>
