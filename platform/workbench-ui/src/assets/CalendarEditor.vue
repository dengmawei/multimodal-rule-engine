<script setup>
import {computed,nextTick,ref,watch} from 'vue';
import {Temporal} from '@js-temporal/polyfill';
import {calendarDiff,crossings,daySpan,duration,interval,timeline,views,wall} from './production-calendar.js';
import WallTime from './WallTime.vue';

const props=defineProps({calendar:Object,before:Object,editing:Boolean,invalid:Boolean});
const index=ref(0),at=ref('');
const day=computed(()=>props.calendar.days[index.value]);
const zone=computed(()=>props.calendar.zoneId);
const path=computed(()=>'/days/'+index.value);
const rows=computed(()=>{
  if(props.invalid)return [];
  const start=Math.max(0,Math.min(index.value-1,props.calendar.days.length-3));
  return props.calendar.days.slice(start,start+3).map((d,i)=>({
    ...d,index:start+i,...timeline(d,props.calendar)
  }));
});
const diff=computed(()=>!props.invalid&&props.before&&calendarDiff(props.before,props.calendar));
const hits=computed(()=>diff.value&&at.value?crossings(props.before,props.calendar,Number(at.value)):[]);
const summary=(d,z)=>d?(d.replacement?'例外 · ':'')+d.shifts.map(s=>
  s.name+' ('+s.code+') '+interval(s,d.date,z)+(s.kind==='UNSCHEDULED'?' 未排班':'')).join(' / '):'无生产日';
const hours=s=>Number(duration(s).toFixed(3));
const stamp=value=>wall(value,zone.value).replace('T',' ');
watch(()=>props.calendar,calendar=>{
  index.value=0;
  at.value=daySpan(calendar.days[1]??calendar.days[0]).startMillis;
},{immediate:true});

function addDay(){
  const days=props.calendar.days;
  const date=Temporal.PlainDate.from(days.at(-1).date).add({days:1});
  const startMillis=daySpan(days.at(-1)).endMillis;
  let endMillis='';
  try{
    endMillis=String(date.add({days:1}).toPlainDateTime(props.calendar.cutover)
      .toZonedDateTime(zone.value,{disambiguation:'reject'}).epochMilliseconds);
  }catch{
    // 新日末端在跳时或回拨区内，留空待用户确认，不自动偏移日切。
  }
  days.push({date:String(date),replacement:false,shifts:[{name:'未排班',code:'off',kind:'UNSCHEDULED',startMillis,endMillis}]});
  index.value=days.length-1;
}
function split(i){
  const s=day.value.shifts[i];
  const mid=String(Math.floor((Number(s.startMillis)+Number(s.endMillis))/2));
  day.value.shifts.splice(i+1,0,{kind:'SHIFT',name:'新班次',code:'',startMillis:mid,endMillis:s.endMillis});
  s.endMillis=mid;
}
async function locate(pointer){
  const i=pointer.match(/^\/days\/(\d+)/)?.[1];
  if(i!=null)index.value=Number(i);
  await nextTick();
}
defineExpose({locate});
</script>

<template>
  <section class="calendar" aria-label="生产日历">
    <div class="line">
      <strong>生产日按开班日期归属</strong>
      <span v-if="!editing">{{zone}} · {{calendar.cutover}} 日切</span>
      <span v-if="!invalid">覆盖至 {{stamp(daySpan(calendar.days.at(-1)).endMillis)}}（不含）</span>
      <label>定位日期
        <select v-model="index"><option v-for="(d,i) in calendar.days" :key="i" :value="i">{{d.date}}</option></select>
      </label>
    </div>
    <div v-if="!invalid" class="chart">
      <div v-for="row in rows" :key="row.date" class="production" :class="{active:index===row.index}">
        <button class="date" :aria-pressed="index===row.index" @click="index=row.index">
          {{row.date}}<small>{{row.replacement?'整日替换':'常规'}} · {{hours(daySpan(row))}} 小时</small>
        </button>
        <div class="track">
          <div v-for="s in row.shifts" :key="s.code" class="bar" :class="{off:s.kind==='UNSCHEDULED'}"
            :style="s.style" :title="s.name+' '+s.time">
            <b>{{s.kind==='UNSCHEDULED'?'未排班':s.name}} · {{hours(s)}} 小时</b><span>{{s.time}}</span>
          </div>
          <div v-for="(mark,i) in row.marks" :key="i" class="mark" :style="mark" title="检修"/>
          <div v-if="row.midnight" class="midnight" :style="{left:row.midnight}"/>
          <small v-if="row.midnight" class="midnight-label" :style="{left:'clamp(18px,'+row.midnight+',100% - 18px)'}">00:00</small>
        </div>
      </div>
      <small>虚线标记自然日分界，橙线标记检修。交班时刻归下一班，检修计入原班，未排班单列。</small>
      <p v-if="!editing">{{day.date}}　{{summary(day,zone)}}</p>
      <p v-for="(mark,i) in calendar.maintenance" :key="i">检修　{{stamp(mark.startMillis)}} 至 {{stamp(mark.endMillis)}}</p>
    </div>

    <template v-if="editing">
      <div class="line">
        <label>时区 <input v-model.trim="calendar.zoneId" data-path="/zoneId" size="18" list="zones"/></label>
        <datalist id="zones"><option>Asia/Shanghai</option><option>UTC</option><option>America/New_York</option></datalist>
        <label>日切 <input v-model="calendar.cutover" data-path="/cutover" type="time" step="any"/></label>
        <label>生产日期 <input v-model="day.date" type="date" :data-path="path+'/date'"/></label>
        <label><input v-model="day.replacement" type="checkbox"/> 整日替换</label>
      </div>
      <small>变更时区保留实际时刻，请复核各日边界。选中上方日期可逐日调整。</small>
      <div v-for="(s,i) in day.shifts" :key="index+'-'+i" class="edit-row">
        <label>编码<input v-model.trim="s.code" :data-path="path+'/shifts/'+i+'/code'"/></label>
        <label>班名<input v-model.trim="s.name" :data-path="path+'/shifts/'+i+'/name'"/></label>
        <label>类型<select v-model="s.kind" :data-path="path+'/shifts/'+i+'/kind'"><option value="SHIFT">班次</option><option value="UNSCHEDULED">未排班</option></select></label>
        <WallTime v-model="s.startMillis" :path="path+'/shifts/'+i+'/startMillis'" title="开始" :zone="zone"/>
        <WallTime v-model="s.endMillis" :path="path+'/shifts/'+i+'/endMillis'" title="结束" :zone="zone"/>
        <div class="line">
          <button :disabled="!s.startMillis||!s.endMillis||duration(s)<=0" @click="split(i)">拆班</button>
          <button :disabled="day.shifts.length===1" @click="day.shifts.splice(i,1)">移除</button>
        </div>
      </div>
      <div class="line">
        <button :disabled="invalid" @click="addDay">追加生产日</button>
        <button :disabled="calendar.days.length===1" @click="calendar.days.pop();index=Math.min(index,calendar.days.length-1)">移除末日</button>
        <button :disabled="invalid" @click="calendar.maintenance.push(daySpan(day))">添加检修</button>
      </div>
      <div v-for="(mark,i) in calendar.maintenance" :key="i" class="line">
        <WallTime v-model="mark.startMillis" :path="'/maintenance/'+i+'/startMillis'" title="检修开始" :zone="zone"/>
        <WallTime v-model="mark.endMillis" :path="'/maintenance/'+i+'/endMillis'" title="检修结束" :zone="zone"/>
        <button @click="calendar.maintenance.splice(i,1)">移除检修</button>
      </div>
    </template>
    <section v-if="diff" aria-label="换版预检">
      <h3>与 V{{before.ref.version}} 对照 · {{diff.dates.length}} 个生产日变化</h3>
      <p v-if="diff.zoneOrCutoverChanged">时区或日切变化，原为 {{before.zoneId}} {{before.cutover}}</p>
      <p v-if="diff.maintenanceChanged">检修标记有变化，请复核检修区间。</p>
      <div class="changes">
        <div v-for="change in diff.dates" :key="change.date" class="change">
          <strong>{{change.date}}</strong>
          <span>原版　{{summary(change.before,before.zoneId)}}</span>
          <span>候选　{{summary(change.after,zone)}}</span>
        </div>
      </div>
      <div class="line">
        <WallTime v-model="at" title="预演交接时刻" :zone="zone"/>
        <span v-for="(title,view) in views" :key="view" :class="{'danger':hits.some(h=>h.view===view)}">
          {{title}} · {{!at?'待选':hits.some(h=>h.view===view)?'冲突':'共同边界'}}
        </span>
      </div>
      <div v-for="hit in hits" :key="hit.side+hit.view">{{hit.side}} {{views[hit.view]}}　{{hit.period.replaceAll('T',' ')}}</div>
      <small>仅预演候选边界。仍开放的分支需由服务端逐一复核，运行中的班次沿用原版。</small>
    </section>
  </section>
</template>

<style scoped>
.calendar{font-variant-numeric:tabular-nums}
.line,.chart{margin:10px 0}
.line{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
.line>*{max-width:100%}
.line span:last-of-type{margin-right:auto}
.production{display:grid;grid-template-columns:125px minmax(0,1fr);gap:12px;align-items:end;padding:5px 0}
.date{flex-direction:column;gap:0;padding:5px}
.active .date{border-color:var(--cyan);color:var(--cyan)}
.track{position:relative;height:74px}
.bar{position:absolute;bottom:0;height:54px;padding:5px 10px;overflow:hidden;white-space:nowrap;
  background:var(--tint);color:var(--cyan);border-left:2px solid currentColor}
.bar:nth-child(even){background:var(--input-port);color:var(--violet)}
.bar.off{background:repeating-linear-gradient(135deg,var(--base) 0 4px,var(--line) 4px 6px);color:var(--ink)}
.bar span{display:block;font-size:13px;color:var(--ink)}
.mark,.midnight{position:absolute;bottom:0}
.mark{height:4px;background:var(--amber)}
.midnight{top:19px;border-left:1px dashed var(--muted);opacity:.6;pointer-events:none}
.midnight-label{position:absolute;top:0;white-space:nowrap;transform:translateX(-50%)}
.chart p{margin:5px 0}
.edit-row{display:grid;grid-template-columns:1fr 1fr 1fr 2.7fr 2.7fr auto;align-items:end;gap:6px;margin:10px 0}
.edit-row>*{min-width:0}
.edit-row label{display:grid;gap:3px}
.edit-row input,.edit-row select{width:100%;min-width:0;padding-inline:5px}
.edit-row .line{gap:2px;margin:0}
.edit-row button{padding-inline:6px}
.changes{max-height:185px;overflow:auto}
.change{display:grid;grid-template-columns:110px minmax(0,1fr);padding:6px 0;border-top:1px solid var(--line)}
.change strong{grid-row:span 2}
.change span:last-child{color:var(--cyan)}
h3{margin:14px 0 6px}
@media(max-width:950px){
  .edit-row{grid-template-columns:repeat(3,minmax(0,1fr))}
  .edit-row :deep(.wall-time){grid-column:1/-1}
}
@media(max-width:650px){
  .production,.change{grid-template-columns:minmax(0,1fr);gap:2px}
  .date{flex-direction:row;gap:10px}
  .bar{padding-inline:3px;font-size:12px}
  .bar span{font-size:11px}
}
</style>
