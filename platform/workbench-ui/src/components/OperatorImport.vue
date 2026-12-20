<script setup>
import {ref,shallowRef,triggerRef} from 'vue';
import {OperatorImport} from '../catalog/operator-import.js';
const props=defineProps(['client','space','access']);
const emit=defineEmits(['changed']);
const task=shallowRef(null),busy=ref(false),error=ref(''),picker=ref(null);
const phases={READY:'文件已选择，等待上传',REQUEST:'等待确认上传请求',CONTENT:'等待确认原包保存结果',
  CHECK_STORAGE:'存储结果待确认',RETRY_CONTENT:'原操作仍等待文件',UPLOADED:'文件已保存，可以提交安装',
  INSTALLING:'安装结果待确认',FAILED:'未成功启用，请核对报告',AVAILABLE:'算子已可用，目录已请求刷新。新引用还需核对上架状态。'};
const messages={PLUGIN_TRUST_REQUIRED:'请将下方摘要交给环境管理员完成本空间的可信包审核，再提交安装。',
  FORBIDDEN:'当前账户无上传权限，请联系空间管理员。',RESULT_UNKNOWN:'未收到回执，请按原请求确认进度。',
  RESPONSE_INVALID:'回执与当前文件不匹配或格式异常，请查询原请求。',CONTENT_MISMATCH:'文件大小或摘要不一致，请重新选择原包。'};
async function perform(action){
  if(busy.value)return;
  busy.value=true;error.value='';
  try{
    await action();
    if(task.value.phase==='AVAILABLE')emit('changed');
  }catch(e){error.value=messages[e.code||e.message]||e.message;}
  finally{busy.value=false;triggerRef(task);}
}
function select(event){
  const file=event.target.files[0];
  if(!file||!props.access?.upload)return;
  const job=new OperatorImport(props.client,props.space,props.access.actorId);
  task.value=job;
  void perform(()=>job.select(file));
}
function reset(){task.value=null;error.value='';picker.value.value='';}
</script>
<template>
  <section class="import-box" aria-label="导入算子包">
    <h2>导入算子包</h2>
    <p>选择开发者交付的 ZIP 包，包含算子定义、配置说明、Java 实现和自定义页面。只有通过本空间审核的包才能安装。</p>
    <details class="author-help"><summary>开发者如何让参数在平台上可读？</summary>
      <p>在配置 Schema 中为每项填写中文名称（title）、用途和单位（description），列出示例、范围及允许值。将字段名声明为文本，用户接好上游后即可选择字段。</p>
      <p>通用表单支持文本、数字、开关和枚举。数组、嵌套对象和组合约束使用包内自定义页面。导入后还需取得运行许可，规则才可运行。</p>
    </details>
    <p v-if="!access?.upload" class="notice">{{access?'当前账户无上传权限，请联系空间管理员。已有算子可在目录中查看。':'未能确认上传权限，请刷新后重试。'}}</p>
    <template v-else>
      <label>选择本地算子包<input ref="picker" type="file" accept=".zip" :disabled="busy||!!task?.digest" @change="select($event)"></label>
      <div v-if="task?.digest">
        <h3 role="status">{{busy?'正在处理，请稍候…':phases[task.phase]}}</h3>
        <p class="mono small">文件摘要 {{task.digest}}<br>上传请求 {{task.requestId}}<span v-if="task.operation"><br>上传操作 {{task.operation}}</span><br>安装请求 {{task.installId}}</p>
        <p v-if="task.detail" class="error">{{task.detail}}</p>
        <div class="actions">
          <button v-if="['READY','REQUEST','RETRY_CONTENT'].includes(task.phase)" class="primary" :disabled="busy" @click="perform(()=>task.upload())">{{task.phase==='READY'?'上传原包':'接续原上传'}}</button>
          <button v-if="task.phase==='UPLOADED'" class="primary" :disabled="busy" @click="perform(()=>task.install())">提交校验与安装</button>
          <button v-if="['CONTENT','INSTALLING','CHECK_STORAGE'].includes(task.phase)" class="secondary" :disabled="busy" @click="perform(()=>task.query())">查询原操作</button>
          <button v-if="task.phase==='CHECK_STORAGE'&&access.manage" class="secondary" :disabled="busy" @click="perform(()=>task.reconcile())">核对存储并接续</button>
          <span v-if="task.phase==='CHECK_STORAGE'&&!access.manage">若保存长时间未完成，请将上传操作 ID 提供给管理员核对。</span>
          <button v-if="task.phase==='INSTALLING'&&error" class="secondary" :disabled="busy" @click="perform(()=>task.install())">按原请求重试安装</button>
          <button v-if="['READY','AVAILABLE','FAILED','UPLOADED'].includes(task.phase)" class="secondary" :disabled="busy" @click="reset">选择其他文件</button>
        </div>
        <p class="muted small">上传与安装分别确认。离开工作台前请记下上面的请求 ID，关闭面板可保留本页进度。</p>
      </div>
    </template>
    <p v-if="error" class="error" role="alert">{{error}}</p>
  </section>
</template>
