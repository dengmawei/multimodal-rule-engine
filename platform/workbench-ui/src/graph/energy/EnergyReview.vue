<script setup>
import {computed,onMounted,ref,watch} from 'vue';
import PublishedCoverage from './PublishedCoverage.vue';
import {clock,meters,pumpReview,selectMeters,shiftReview,situations} from './energy-sample.js';

defineProps({client:Object,space:String,draft:Object,node:String});
defineEmits(['close']);
const dialog=ref(null),published=ref(false),path=ref('meter'),period=ref('day');
const situation=ref('missing'),wait=ref(5),validity=ref(15),selected=ref(['M01']);
const selection=computed(()=>selectMeters(selected.value,situation.value));
const report=computed(()=>shiftReview(situation.value,wait.value));
const pump=computed(()=>pumpReview(validity.value));
const detail=ref('');
const evidence=computed(()=>report.value.details.find(item=>item.id===detail.value));
const power=computed(()=>path.value==='power');
watch([situation,wait,selected,path,period],()=>detail.value='');
onMounted(()=>dialog.value.showModal());
</script>

<template>
  <dialog ref="dialog" class="energy" aria-label="电量核对" @close="$emit('close')">
    <header>
      <div><h2>电量核对</h2>
        <small v-if="draft">画布 · {{draft.title}} · 修订 {{draft.revision}}{{node?' · '+node:''}}</small>
      </div>
      <button @click="dialog.close()">返回画布</button>
    </header>
    <div class="energy-controls">
      <button :aria-pressed="!published" @click="published=false">样本试算</button>
      <button :aria-pressed="published" @click="published=true">已发布资源</button>
      <small>{{published?'按授权只读预览日历和覆盖，不切换规则。':'固定输入，仅供试算，不写入规则或运行结果。'}}</small>
    </div>
    <PublishedCoverage v-if="published" :client="client" :space="space"/>
    <template v-else>
      <div class="energy-controls">
        <label>主路径<select v-model="path">
          <option value="meter">累计表底 → 表计差值</option>
          <option value="power">瞬时功率 → 时间积分</option>
        </select></label>
        <label v-if="!power">周期<select v-model="period">
          <option value="day">车间 · 班报与自然日报</option>
          <option value="pump">P101 · 半小时</option>
        </select></label>
        <template v-if="!power&&period==='day'">
          <label>交班依据<select v-model="situation">
            <option v-for="(name,id) in situations" :key="id" :value="id">{{name}}</option>
          </select></label>
          <label>一班截止<select v-model="wait">
            <option :value="5">08:05</option><option :value="15">08:15</option>
          </select></label>
        </template>
        <label v-else>功率前值有效期<select v-model="validity">
          <option :value="15">15 分钟</option><option :value="10">10 分钟</option>
        </select></label>
      </div>

      <template v-if="power||period==='pump'">
        <h3>P101 · 10:00 – 10:30 · 正向</h3>
        <p class="energy-result" role="status">主路径{{power?'积分':'表计'}}已确认 {{power?pump.confirmed:pump.meter}} kWh ·
          完整量 {{power?(pump.complete??'不可用'):pump.meter}} · 已覆盖 {{power?pump.minutes:30}} / 30 分钟</p>
        <div class="energy-table" tabindex="0"><table>
          <thead><tr><th>区间</th><th>表底 kWh</th><th>差值 kWh</th><th>功率 kW</th><th>有效分钟</th><th>积分 kWh</th></tr></thead>
          <tbody><tr v-for="s in pump.segments" :key="s.range">
            <td>{{s.range}}</td><td>{{s.left}} → {{s.right}}</td><td>{{s.meter}}</td>
            <td>{{s.power}}</td><td>{{s.covered}}</td><td>{{s.integral}}</td>
          </tr></tbody>
        </table></div>
        <p v-if="pump.difference===null" class="energy-note">10:25 – 10:30 缺 5 分钟功率依据。积分完整量为空，不能补差。</p>
        <p v-else>两路均完整定稿。积分量 − 表计量 = {{pump.difference}} kWh。</p>
        <small>另一条路径仅供对照，不累加、不补缺。10:30 新功率 45 kW 从下一窗生效。</small>
      </template>

      <template v-else>
        <div class="energy-controls">
          <span>正向计量</span>
          <label v-for="m in meters" :key="m.pointId" class="field-check">
            <input v-model="selected" type="checkbox" :value="m.pointId">{{m.pointId}} · {{m.objects.join('、')}}
          </label>
          <small>总表 M01 包含 M11、M12 · 倍率已由来源处理</small>
        </div>
        <p v-if="selection.blocked" role="alert">{{selection.blocked}}</p>
        <template v-else-if="selection.branch">
          <p class="energy-result">支路 {{selection.objects.join('、')}} 已计量 {{selection.total}} kWh</p>
          <p>M11 为 160，M12 为 90。分表未覆盖 C，不推算车间总量。</p>
          <p v-if="selected.length===2&&situation!=='replacement'">总表与支路合计相差 {{report.dayComplete-selection.total}} kWh，原因待核实。</p>
        </template>
        <template v-else>
          <p class="muted">2026-01-18 · Asia/Shanghai · 零点日切 · 三班制 · 单位 kWh</p>
          <p class="energy-result" role="status">
            班次已确认 {{report.confirmed}}
            <template v-if="report.reconciled">
              <template v-for="item in report.details" :key="item.id"> + {{item.reason}} {{item.amount}}</template>
              = 直接日报 {{report.dayComplete}} kWh
            </template>
            <template v-else> · 直接日报已确认 {{report.dayConfirmed}} kWh · 完整量不可用</template>
          </p>
          <div class="energy-table" tabindex="0"><table>
            <thead><tr><th>周期</th><th>已确认</th><th>归属 / 应计分钟</th><th>完整量</th><th>计量状态</th><th>计算</th><th>回执</th><th>依据</th></tr></thead>
            <tbody>
              <tr v-for="row in report.rows" :key="row.name">
                <th>{{row.name}} <small>{{row.range}}</small></th>
                <td>{{row.confirmed}}</td>
                <td>{{row.assigned}} / {{row.end-row.start}}<small>{{(100*row.assigned/(row.end-row.start)).toFixed(2)}}%</small></td>
                <td>{{row.complete??'—'}}</td>
                <td :class="{'energy-warn':row.gap}">{{row.gap?'部分':'完整'}}</td>
                <td>已定稿</td><td>未发送</td>
                <td><button v-if="row.gap" class="text-button" :aria-label="row.name+'缺口'"
                  :aria-expanded="detail===row.gap.id" @click="detail=row.gap.id">
                  {{row.gap.reason}} · {{row.gap.minutes}} 分钟
                </button><span v-else>班内齐全</span>
                <small v-if="row.gap">{{row.gap.range}}</small></td>
              </tr>
              <tr><th>自然日</th><td>{{report.dayConfirmed}}</td><td>{{report.dayMinutes}} / 1440</td>
                <td>{{report.dayComplete??'—'}}</td><td>{{report.dayComplete===null?'部分':'完整'}}</td>
                <td>已定稿</td><td>未发送</td><td>独立原段汇总</td></tr>
            </tbody>
          </table></div>
          <div v-if="evidence" class="energy-note" role="region" aria-label="跨期明细">
            <strong>{{evidence.reason}} · {{evidence.id}} · {{evidence.range}} · 影响{{evidence.affected.join('、')}}</strong>
            <p>表底 {{evidence.left}} → {{evidence.right}} kWh · 一班截止 {{clock(report.rows[0].cutoff)}}{{evidence.accepted>report.rows[0].cutoff?' 时右端未到':''}}。
              <template v-if="evidence.amount===null">旧表缺终值，右端为新表读数。20 分钟用量未知，没有可加的未分配数值。</template>
              <template v-else-if="evidence.reason==='未分配'">缺 08:00 交班读数。08:10 才确认整段 {{evidence.amount}} kWh，两班只引用同一笔，不按时间均分。</template>
              <template v-else>{{clock(evidence.accepted)}} 接管，截止后确认 {{evidence.amount}} kWh。一班原定稿 {{report.rows[0].confirmed}} 保持不变，不转入二班。</template>
            </p>
          </div>
          <p v-if="situation==='late'||situation==='inFlight'">上游仍接纳 08:00 读数，按接管时刻判断截止。更改截止只重算样本，不改原定稿。</p>
          <details><summary>查看原始区间 · {{report.source.length}} 笔</summary>
            <p v-for="s in report.source" :key="s.id">{{s.range}} · {{s.left}} → {{s.right}} ·
              {{s.amount===null?'换表，数量未知':s.amount+' kWh'}} · {{clock(s.accepted)}} 接管</p>
          </details>
        </template>
      </template>
    </template>
  </dialog>
</template>

<style>
.energy{width:min(1000px,96vw);max-width:96vw;max-height:92dvh;padding:var(--gap);background:var(--surface);color:var(--ink);
  border:1px solid var(--line);border-radius:9px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
.energy::backdrop{background:#10223c70}
.energy header,.energy-controls,.energy-strip{display:flex;align-items:center;flex-wrap:wrap;gap:12px;margin-bottom:16px}
.energy header{justify-content:space-between;border-bottom:1px solid var(--line);padding-bottom:12px}
.energy h2,.energy-note p{margin:0}
.energy small{display:block;font-weight:400;color:var(--muted)}
.energy-controls{align-items:end}
.energy-controls>*{min-width:0;max-width:100%}
.energy-controls button[aria-pressed=true]{color:var(--cyan);background:var(--tint);border-color:var(--cyan)}
.energy-controls :is(span,small){align-self:center}
.energy-result,.energy-note,.energy [role=alert]{padding:12px 14px;border-left:4px solid;margin-bottom:14px}
.energy-result{background:var(--confirmed);color:var(--good);font-weight:600;font-size:16px}
.energy-note,.energy-warn{color:var(--amber)}
.energy-note{background:var(--warning)}
.energy [role=alert]{color:var(--red);background:var(--critical)}
.energy-table{overflow:auto;margin-bottom:16px}
.energy table{width:100%;border-collapse:collapse;white-space:nowrap}
.energy :is(td,th){text-align:right;border-bottom:1px solid var(--line);padding:10px 8px}
.energy :is(td,th):first-child{text-align:left}
.energy thead,.energy-strip>div{background:var(--raised)}
.energy-strip>div{border-top:3px solid var(--cyan);padding:10px;flex-basis:200px}
.energy-strip>div:nth-child(even){border-color:var(--violet)}
.energy-points{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(255px,100%),1fr));gap:14px;margin-bottom:18px}
.energy legend{font-weight:600;margin-bottom:8px}
.energy label.field-check{display:flex;align-items:center;gap:7px;cursor:pointer}
.energy input[type=checkbox]{flex-shrink:0}
@media(max-width:820px){
  .energy-table::before{content:'横向滚动查看全部列';color:var(--muted);font-size:12px}
}
</style>
