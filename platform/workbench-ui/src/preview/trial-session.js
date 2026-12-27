import {readonly,shallowReactive} from 'vue';
import {createCommand} from '../shared/command.js';
import {canonicalWireValue,copyWireValue} from './wire-values.js';
import {bindTrial,compareOutputs,inspectScript,readCandidate,readReport} from './isolated-trial.js';

const denied=error=>[401,403].includes(error?.status);
const pending=command=>['SUBMITTING','VERIFYING','UNCONFIRMED'].includes(command?.state.phase);

// 在画布会话内持有，切页签或定位节点不销毁。换身份、换空间或撤权必须结束整个会话。
export function createTrialSession({service,signal,onDenied,requestId=()=>crypto.randomUUID()}){
  const state=shallowReactive({
    candidate:null,steps:[],position:0,command:null,trial:null,report:null,rows:[],
    notice:'',error:'',loading:false,allowed:false,closed:false,detail:null
  });
  let generation=0,expected=[],graphKey,activeCommand;
  const controller=new AbortController();

  function clearResult(){
    state.trial=null;
    state.report=null;
    state.rows=[];
    state.detail=null;
    expected=[];
    state.error='';
    state.loading=false;
    generation++;
    // 内容变化不能让在途写入变成可重发。旧请求只可查终态，报告不再归入新候选。
    if(!pending(state.command)){
      state.command?.dispose();
      state.command=null;
    }
  }

  function close(){
    state.closed=true;
    state.allowed=false;
    controller.abort();
    signal.removeEventListener('abort',close);
    state.command?.dispose();
    clearResult();
    state.candidate=null;
    state.steps=[];
    state.position=0;
    state.notice='';
  }

  function revoke(){
    close();
    onDenied();
  }

  function update(context){
    if(state.closed)return;
    if(context?.authorized!==true)return revoke();
    const key=JSON.stringify([context.base?.space,context.base?.graphId]);
    if(graphKey!==undefined&&key!==graphKey)return close();
    graphKey=key;
    let candidate=null;
    try{
      candidate=service?.candidate?service.candidate(context):readCandidate(context);
    }catch(error){
      if(denied(error))return revoke();
    }
    state.allowed=Boolean(candidate&&context.saved===true&&service);
    if(canonicalWireValue(candidate)===canonicalWireValue(state.candidate)&&state.allowed)return;
    if(state.trial||state.report)state.notice='草稿或计划已变更，旧报告失效。';
    clearResult();
    state.candidate=candidate;
    if(!candidate){
      state.steps=[];
      state.position=0;
      state.error='计划缺失或与当前修订不符，请重新预览。';
    }else{
      try{inspectScript(state.steps,candidate);}
      catch{state.steps=[];state.position=0;}
    }
  }

  function replace(steps){
    if(!state.allowed||pending(state.command)||state.loading)return;
    try{
      inspectScript(steps,state.candidate);
      const next=copyWireValue(steps);
      if(state.trial)state.notice='样本或时钟脚本已变更，旧报告失效。';
      clearResult();
      state.steps=next;
      state.position=steps.length;
      return true;
    }catch{
      state.error='检查输入、可信来源和时间。接管时刻与各来源进度不能倒退。';
      return false;
    }
  }

  function invalidate(){
    clearResult();
    state.allowed=false;
    state.candidate=null;
    state.steps=[];
    state.position=0;
    state.notice='服务端修订已变更，旧报告失效。请重新打开当前修订。';
  }

  async function readOutputs(verify=false){
    const {report}=state;
    if(!state.allowed||!report||state.loading)return;
    const ticket=generation;
    state.loading=true;
    state.error='';
    state.rows=[];
    state.detail=null;
    try{
      if(verify){
        const original=await service.lookup(copyWireValue(report.trial.request),controller.signal);
        if(ticket!==generation)return;
        if(canonicalWireValue(readReport(original,report.trial))!==canonicalWireValue(report))
          throw new Error('REPORT_MISMATCH');
      }
      const output=await service.outputs(copyWireValue(report),controller.signal);
      if(ticket!==generation)return;
      if(output.stale===true)return invalidate();
      if(output.reportId!==report.reportId||output.actualOutputId!==report.actualOutputId)
        throw new Error('OUTPUT_MISMATCH');
      state.rows=compareOutputs(expected,copyWireValue(output.rows));
      state.detail=output.detail??null;
    }catch(error){
      if(denied(error))return revoke();
      if(ticket===generation)state.error='实际输出未能核对，请重读原报告。';
    }finally{
      if(ticket===generation)state.loading=false;
    }
  }

  async function prepare(){
    if(!state.allowed||!state.steps.length||pending(state.command)||state.loading)return;
    clearResult();
    state.loading=true;
    const ticket=generation;
    const {candidate,steps}=state;
    try{
      const resolved=await service.resolve(copyWireValue(candidate.plan),copyWireValue(steps),controller.signal);
      if(ticket!==generation)return;
      const trial=bindTrial(candidate,steps,resolved,requestId());
      expected=copyWireValue(resolved.expected);
      state.trial=trial;
      state.notice='';

      async function settle(lookup){
        try{
          const message=lookup
            ?await service.lookup(copyWireValue(trial.request),controller.signal)
            :await service.submit(copyWireValue(trial),controller.signal);
          if(state.closed||activeCommand!==command)return;
          const report=readReport(message,trial);
          if(ticket===generation){
            state.report=report;
            void readOutputs();
          }else{
            state.notice='原试算已返回，候选已变化，旧报告失效。';
          }
          return {phase:'CONFIRMED',requestId:trial.request.requestId,message:'已收到隔离报告，请核对输出。'};
        }catch(error){
          if(denied(error))return revoke();
          if(!lookup&&[400,409,413,429].includes(error?.status)&&error.code!=='REQUEST_CONFLICT'){
            const message=error.status===413?'脚本超限，未保存部分报告。':
              error.status===429?'试算繁忙，请稍后再试。':'试算材料或计划被拒绝，请核对修订。';
            if(ticket===generation)state.error=message;
            return {phase:'REJECTED',requestId:trial.request.requestId,message};
          }
          // 包括超时、结果未知、错修订和无效正文。查证失败仍只能查同一请求。
          return undefined;
        }
      }

      const command=createCommand({requestId:trial.request.requestId,signal:controller.signal,
        timeoutMs:0,submit:()=>settle(false),verify:()=>settle(true)});
      activeCommand=command;
      state.command=command;
    }catch(error){
      if(denied(error))return revoke();
      if(ticket===generation)state.error='无法匹配当前计划、样本、时钟脚本和预期，未提交试算。';
    }finally{
      if(ticket===generation)state.loading=false;
    }
  }

  if(signal.aborted)close();
  else signal.addEventListener('abort',close,{once:true});
  return {
    state:readonly(state),update,replace,prepare,readOutputs,close,
    observe(position){
      if(Number.isInteger(position)&&position>=0&&position<=state.steps.length)state.position=position;
    }
  };
}
