<script setup>
import {computed,ref,watch,onBeforeUnmount} from 'vue';
import {formModel,readForm,isField,kindName,sourceKey} from '../graph/form-model.js';
import PreviewPane from './PreviewPane.vue';

const props=defineProps({
  session:{type:Object,required:true},descriptor:{type:Object,required:true},baseline:{type:Object,required:true},
  api:{type:Object,required:true},pluginOrigin:{type:String,required:true},validate:{type:Function,required:true},
  references:{type:Array,default:()=>[]},
  sources:{type:/** @type {import('vue').PropType<any[]>} */(Array),default:()=>[]},inGraph:Boolean
});
const emit=defineEmits(['change','status','diagnostic','reload']);
const model=ref(null),mode=ref('loading'),pane=ref(null),warning=ref(''),feedback=ref(''),busy=ref(false);
let revision=0,disposed=false,schemaText;
const canValidate=props.descriptor.frontend.requestedCapabilities.includes('config.validate');
const fieldLabel=f=>[
  f.source,f.node?.nodeId??f.id,f.node?.catalogGeneration&&'代次 '+f.node.catalogGeneration,
  f.revision&&'修订 '+f.revision,f.fromPort+' → '+f.toPort,f.kind,f.path,f.meaning,f.type,f.unit
].filter(Boolean).join(' · ');
const available=computed(()=>new Set(props.sources.map(sourceKey)));
const expired=field=>field.enabled&&field.inherited&&!available.value.has(field.inherited.key);
function fieldState(field){
  if(expired(field))return '继承失效';
  if(field.fixed)return '固定';
  if(field.enabled&&field.inherited)return '继承';
  return props.session.readOnly?'只读':'可编辑';
}
function fieldError(field){
  if(!field.enabled)return '';
  if(expired(field))return '原引用已失效，已保留原值。请重新选择上游字段或手动修改。';
  if(field.value==='')return '';
  try{readForm([field]);return '';}catch(error){return error.message+'，已保留原文。';}
}
function currentConfig(){
  const invalid=model.value.fields.find(expired);
  if(invalid)throw new Error('「'+invalid.title+'」继承失效，请重新选择上游字段或手动修改。');
  return readForm(model.value.fields);
}
const labels={true:'开启',false:'关闭'};
const outline=ref([]);
function help(field){
  if(field.rule.description)return field.rule.description;
  if(unixTime(field))return '可选本机日期和时间，也可直接填 Unix 毫秒值。';
  if(isField(field.key))return '指定数据中的字段名。连线上游后可从输出字段中选择。';
  if(field.rule.enum)return '请选择算子声明的一个可用值。';
  if(field.fixed)return '该参数由算子固定，不可修改。';
  if(field.rule.type==='boolean')return '开启或关闭此选项。省略选填项时由算子决定默认行为。';
  if(/毫秒/.test(field.rule.title||''))return '时间单位为毫秒。1 秒等于 1,000 毫秒。';
  return field.rule.title?'按参数名称和取值要求填写。发布者未补充用途说明。':'包内未提供用途说明，请向发布者确认后填写。';
}

function restoreFields(baseline,refs){
  const form=formModel(schemaText,baseline);
  for(const field of form.fields){
    const ref=refs.find(r=>r.parameter===field.key&&r.fieldId===field.value);
    if(ref)field.inherited={...ref,label:ref.nodeId+' / '+ref.portId+' → '+ref.toPort+' · '+ref.fieldId};
  }
  return form;
}
function chosenFields(){
  return model.value?.fields.filter(f=>f.enabled&&f.inherited).map(f=>{
    const {label,...ref}=f.inherited;
    return ref;
  })??props.references;
}
async function init(){
  try{
    const raw=await props.api.configurationSchema(props.session);
    if(disposed)return;
    schemaText=raw;
    // 联合约束由随包页面处理，仍允许用户在宿主查阅顶层参数说明。
    const schema=JSON.parse(raw);
    outline.value=Object.entries(schema.properties??{}).slice(0,128).map(([key,rule])=>({
      key,title:rule?.title||key,description:rule?.description,required:schema.required?.includes(key),
      constraints:JSON.stringify(rule,null,2)
    }));
    model.value=restoreFields(props.baseline,props.references);
    mode.value='form';
    emit('status','ACTIVE');
  }catch(e){
    if(disposed)return;
    warning.value=e.message==='CUSTOM_FORM'?'此算子使用自定义配置，请在下方完成编辑。':'通用参数说明不可用，已切换到算子自带页面。';
    mode.value='plugin';
  }
}
void init();
function inputValue(field,event,picker=false){
  // 同名路径可来自不同输出，使用所选选项的完整身份，不能按路径反查第一项。
  const option=picker?props.sources[event.target.selectedIndex-1]:null;
  field.inherited=option?{key:sourceKey(option),label:fieldLabel(option),parameter:field.key,
    nodeId:option.node?.nodeId??option.id,portId:option.fromPort,toPort:option.toPort,fieldId:option.path}:null;
  field.value=event.target.value;
  if(picker)event.target.value='';
  change();
}
// 时间控件只辅助选择明确标注为 Unix 毫秒的参数。保留原整数与精度，避免隐式修改时区。
const unixTime=f=>f.rule.type==='integer'&&/unix\s*(毫秒|ms)/i.test(f.rule.title||'');
function localTime(value){
  if(value==='')return '';
  const date=new Date(Number(value));
  if(!Number.isFinite(date.getTime()))return '';
  const local=new Date(date.getTime()-date.getTimezoneOffset()*60000);
  return Number.isFinite(local.getTime())?local.toISOString().slice(0,23):'';
}
function setTime(field,event){
  const time=new Date(event.target.value);
  if(!Number.isFinite(time.getTime()))return;
  field.value=time.getTime();
  change();
}
function change(){
  revision++;feedback.value='';
  if(props.session.readOnly)return;
  try{emit('change',currentConfig());}catch{/* 输入尚未完成，在校验或应用时定位。 */}
}
function switchPage(){
  if(mode.value==='form'){
    if(!props.session.readOnly){
      try{emit('change',currentConfig());}catch(e){feedback.value=e.message;return;}
    }
    emit('status','WAIT_READY');mode.value='plugin';
  }else{
    try{model.value=restoreFields(props.baseline,chosenFields());}catch{feedback.value='当前内容需使用算子自带页面。';return;}
    mode.value='form';emit('status','ACTIVE');
  }
  revision++;feedback.value='';
}
async function readConfig(){
  if(mode.value==='plugin'){
    const snapshot=await pane.value.readConfig();
    if(!props.inGraph&&canValidate&&!props.session.readOnly){
      const current=revision;
      const result=await props.validate(snapshot,{requestId:crypto.randomUUID()});
      if(disposed||current!==revision)throw new Error('配置已变化，请重新校验。');
      if(result.status!=='VALID')throw new Error('示例或配置未通过校验，请检查 '+(result.instancePointer||result.keyword));
    }
    return snapshot;
  }
  if(!model.value||disposed)throw new Error('参数还在加载，请稍后重试。');
  const snapshot={config:currentConfig(),editRevision:String(revision),contextRevision:'0'};
  if(canValidate){
    const checked=await props.validate(snapshot,{requestId:crypto.randomUUID()});
    if(disposed||snapshot.editRevision!==String(revision))throw new Error('配置已变化，请重新校验。');
    if(checked.status!=='VALID'){
      const name=model.value.fields.find(f=>'/'+f.key===checked.instancePointer)?.title;
      throw new Error((name||checked.instancePointer||'配置')+' 未通过校验，请检查取值范围和格式（'+checked.keyword+'）');
    }
  }
  return snapshot;
}
async function check(){
  busy.value=true;feedback.value='';
  try{await readConfig();feedback.value='参数格式校验通过。连线和业务约束还需校验规则。';}
  catch(e){feedback.value=e.message;}finally{busy.value=false;}
}
function dispose(){disposed=true;pane.value?.dispose();}
watch(()=>props.session.readOnly,()=>{revision++;});
watch(available,(current,previous)=>{
  if(model.value?.fields.some(field=>field.enabled&&field.inherited&&
    current.has(field.inherited.key)!==previous.has(field.inherited.key))){
    revision++;
    feedback.value='';
  }
});
onBeforeUnmount(dispose);
defineExpose({readConfig,dispose,chosenFields});
</script>
<template>
  <div class="operator-form">
    <p v-if="session.readOnly" class="notice">当前会话只读。请检查规则编辑权限和算子是否可用，获授权后重新打开。</p>
    <p v-if="mode==='loading'" class="muted">正在读取算子声明的参数…</p>
    <div v-else class="section-heading">
      <strong>{{mode==='form'?'参数设置 · '+model.fields.length+' 项':'算子自带页面'}}</strong>
      <button v-if="model" class="text-button" :disabled="busy" @click="switchPage">{{mode==='form'?'打开自定义页面':'返回通用表单'}}</button>
    </div>
    <p v-if="inGraph&&descriptor.description" class="muted">{{descriptor.description}}</p>
    <p v-if="warning" class="muted">{{warning}}</p>
    <template v-if="mode==='form'">
      <p v-if="model.description" class="muted">{{model.description}}</p>
      <p v-if="!model.fields.length" class="notice">此算子没有可填写的参数。添加到规则后，按端口连接数据即可。</p>
      <div v-for="field in model.fields" :key="field.key" class="config-row">
        <div class="field-info">
          <strong>{{field.title}} <small class="field-state">{{fieldState(field)}}</small></strong>
          <small v-if="field.enabled&&field.inherited">来源　{{field.inherited.label}}</small>
          <small>{{kindName[field.rule.type]}} · {{field.required?'必填':'选填'}}<template v-if="field.rule.default!==undefined"> · 默认 {{labels[String(field.rule.default)]??field.rule.default}}</template></small>
          <p>{{help(field)}}</p>
          <small v-if="field.title!==field.key" class="mono">{{field.key}}</small>
          <small v-if="field.limits.length">{{field.limits.join(' · ')}}</small>
        </div>
        <div class="field-control">
          <fieldset v-if="field.enabled" :disabled="session.readOnly||busy||field.fixed">
            <label v-if="unixTime(field)" class="time-choice">本机时间 · {{Intl.DateTimeFormat().resolvedOptions().timeZone}}
              <input type="datetime-local" step="0.001" :value="localTime(field.value)" @change="setTime(field,$event)">
            </label>
            <select v-if="field.rule.enum" v-model="field.value" :aria-label="field.title" @change="field.inherited=null;change()">
              <option v-if="!field.rule.enum.includes(field.value)" :value="field.value" disabled>{{field.value===''?'请选择':field.value}}</option>
              <option v-for="option in field.rule.enum" :key="option" :value="option">{{option}}</option>
            </select>
            <label v-else-if="field.rule.type==='boolean'" class="toggle"><input v-model="field.value" type="checkbox" :aria-label="field.title" @change="change"><span>{{field.value?'已开启':'已关闭'}}</span></label>
            <template v-else>
              <input :value="field.value" :aria-label="field.title" :inputmode="field.rule.type==='string'?'text':'decimal'"
                :placeholder="field.rule.examples?.[0]??(field.required?'请填写':'未设置')" @input="inputValue(field,$event)">
              <select v-if="!field.fixed&&field.rule.type==='string'&&sources.length" :aria-label="'为'+field.title+'选择上游字段'" value=""
                @change="inputValue(field,$event,true)">
                <option disabled value="">从上游字段填入…</option>
                <option v-for="option in sources" :key="sourceKey(option)" :value="option.path">{{fieldLabel(option)}}</option>
              </select>
              <small v-else-if="isField(field.key)">{{inGraph?'连接上游并完成预览后可选择字段。':'请在规则中连接上游后选择字段。'}}</small>
            </template>
          </fieldset>
          <small v-if="fieldError(field)" role="alert" class="danger">{{fieldError(field)}}</small>
          <div class="actions" v-if="!field.required&&!field.fixed&&!session.readOnly">
            <button class="text-button" :disabled="busy" @click="field.enabled=!field.enabled;change()">{{field.enabled?'省略此项':'＋ 设置此项'}}</button>
            <button v-if="field.enabled&&field.rule.default!==undefined&&String(field.value)!==String(field.rule.default)" class="text-button" :disabled="busy"
              @click="field.inherited=null;field.value=field.rule.default;change()">恢复默认</button>
          </div>
          <small v-if="!field.enabled">未设置，将省略该参数</small>
        </div>
      </div>
      <p v-if="model.fields.length" class="muted small">选填参数可省略。仅在需要绑定测点或字段名时，使用上游字段填入。</p>
      <button v-if="canValidate" class="secondary" :disabled="busy" @click="check">{{busy?'校验中…':'校验配置'}}</button>
    </template>
    <template v-if="mode==='plugin'">
      <details v-if="outline.length"><summary>查看包内参数说明 · {{outline.length}} 项</summary>
        <div v-for="item in outline" :key="item.key" class="field-info">
          <strong>{{item.title}} · {{item.required?'必填':'选填'}}</strong>
          <p>{{item.description||'请按自定义页面填写。'}} <code>{{item.key}}</code></p>
          <pre v-if="!inGraph">{{item.constraints}}</pre>
        </div>
      </details>
      <p v-if="!session.readOnly" class="small muted">如页面有应用按钮，请先在页内确认修改，再{{inGraph?'应用到节点':'查看暂存配置'}}。</p>
      <PreviewPane ref="pane" :session="session" :descriptor="descriptor" :baseline="baseline" :plugin-origin="pluginOrigin"
        :validate="validate" @change="revision++;emit('change',$event)" @status="emit('status',$event)" @diagnostic="emit('diagnostic',$event)" @reload="emit('reload')"/>
    </template>
    <p v-if="feedback" role="status" class="notice">{{feedback}}</p>
  </div>
</template>
<style scoped>
.field-state{padding-left:6px;color:var(--cyan);font-weight:400}
</style>
