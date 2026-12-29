import {identity} from '../preview/wire-values.js';
import {numberedChange,scenarioWire} from './scenario-plan.js';
import {changedNodes} from './graph-review.js';

// 字段来源属于编辑器。业务配置继续传算子声明的标量，断线或上游删除不改写下游引用。
// 只有目标参数被显式改写、删除或换包时才清除，撤销和本地恢复沿用同一份编辑快照。
export function fieldReferences(draft){
  if(!Array.isArray(draft?.editor?.fieldReferences))return [];
  const configs=new Map();
  return draft.editor.fieldReferences.filter(ref=>{
    const target=draft.graph.nodes.find(node=>node.nodeId===ref?.target);
    if(!target||target.packageDigest!==ref.digest||target.catalogGeneration!==ref.generation
      ||![ref.parameter,ref.nodeId,ref.portId,ref.fieldId,ref.toPort,ref.key].every(v=>typeof v==='string'))return false;
    if(!configs.has(target)){
      try{configs.set(target,JSON.parse(target.configJson));}catch{return false;}
    }
    const config=configs.get(target);
    if(target.operatorType==='gewu.result.publish'){
      return Array.isArray(config?.fields)&&config.fields.some(f=>f?.name===ref.parameter&&f.source===ref.fieldId);
    }
    return config?.[ref.parameter]===ref.fieldId;
  });
}

export function withReferences(draft,node,choices){
  const others=fieldReferences(draft).filter(ref=>ref.target!==node.nodeId);
  const added=choices.map(choice=>({...choice,target:node.nodeId,digest:node.packageDigest,generation:node.catalogGeneration}));
  return {...draft.editor,fieldReferences:[...others,...added]};
}

const blank=()=>({draft:null,templateSource:null,localRevision:0,conflict:false,comparison:null,analysis:null,analysisCurrent:false,saving:null,creating:null,receipt:null,dirty:false,
  pending:false,analyzing:false,error:null,scenario:null,review:new Set()});
const failed=error=>error?.code??error?.message??'GRAPH_RESULT_UNKNOWN';
export function sameDocument(a,b){
  if(a===b)return true;
  if(!a||!b||typeof a!=='object'||typeof b!=='object'||Array.isArray(a)!==Array.isArray(b))return false;
  return Object.keys(a).length===Object.keys(b).length&&Object.keys(a).every(k=>Object.hasOwn(b,k)&&sameDocument(a[k],b[k]));
}
const rejected=new Set(['INVALID_GRAPH_REQUEST','GRAPH_REQUEST_LIMIT','GRAPH_SNAPSHOT_LIMIT','UNAUTHENTICATED',
  'FORBIDDEN','GRAPH_WRITE_FORBIDDEN','GRAPH_NOT_FOUND','GRAPH_IDENTITY_EXPIRED','GRAPH_SAVE_REQUEST_CONFLICT',
  'GRAPH_REQUEST_CONFLICT','ALARM_TARGET_MISMATCH']);

/** 保存引用一直指向提交时的本地快照。重试与迟到回执都不能覆盖此后发生的编辑。 */
export class GraphEditor {
  constructor(api,onChange,id=()=>crypto.randomUUID()){
    this.api=api;this.onChange=onChange;this.id=id;this.state=blank();
    this.sequence=0;
    this.analysisAbort=null;
  }
  publish(change){this.state={...this.state,...change};this.onChange(this.state);}
  discardPreview(){
    this.analysisAbort?.abort();
    this.analysisAbort=null;
  }
  rememberWire(value){
    // 旧草稿可能省略 terminals 或带页面无法精确表示的小数。未改动的部分沿用服务回读原文。
    this.wire={graphId:value.graphId,graph:value.graph,editor:value.editor,
      graphJson:value.graphJson,editorStateJson:value.editorStateJson};
  }
  install(value){
    this.discardPreview();
    this.rememberWire(value);
    this.sequence++;
    this.publish({...blank(),draft:{graphId:value.graphId,revision:value.revision,title:value.title,graph:value.graph,editor:value.editor},
      // 实例来源只由授权回读提供，不进入可编辑内容、撤销栈或保存请求。
      templateSource:value.templateSource??null,analysis:value.analysis,analysisCurrent:!value.editor.scenarioPlan});
  }
  edit(change){
    if(!this.state.draft||this.state.creating)return;
    // 改布局不改变业务契约。保留当前端口，已提交保存仍用独立编辑序列核对。
    change=numberedChange(this.state.draft,change);
    const layoutOnly=!change.graph&&!change.editor?.scenarioPlan&&this.state.analysis!=null;
    this.discardPreview();
    this.sequence++;
    const draft={...this.state.draft,...change};
    if(change.graph&&draft.editor.pointIntents){
      const nodes=new Set(change.graph.nodes.filter(n=>n.operatorType==='gewu.result.publish').map(n=>n.nodeId));
      draft.editor={...draft.editor,pointIntents:Object.fromEntries(
        Object.entries(draft.editor.pointIntents).filter(([id])=>nodes.has(id)))};
    }
    if(change.graph&&Array.isArray(draft.editor.fieldReferences)){
      draft.editor={...draft.editor,fieldReferences:fieldReferences(draft)};
    }
    const review=new Set(this.state.analysisCurrent?[]:this.state.review);
    if(change.graph)for(const id of changedNodes(this.state.draft.graph,change.graph))review.add(id);
    this.publish({localRevision:this.state.localRevision+1,draft,dirty:true,review,scenario:null,
      analysisCurrent:layoutOnly&&this.state.analysisCurrent,analyzing:false,error:null});
  }
  // 仅在服务端重读成功后展示本地内容。不同基准只允许比对，不能把本地内容套到新修订提交。
  async restoreLocal(copy){
    if(this.state.pending||this.state.saving||this.state.creating||this.state.dirty)return;
    const {draft,localRevision,save}=copy;
    const ticket=this.sequence;
    this.publish({pending:true,error:null});
    try{
      const server=await this.api.get(draft.graphId);
      if(ticket!==this.sequence)return;
      this.discardPreview();
      this.sequence++;
      const conflict=server.revision!==draft.revision;
      if(!conflict)this.rememberWire(server);
      const saving=save?{graphId:draft.graphId,revision:draft.revision,operationId:save.operationId,
        sequence:save.submittedRevision===localRevision?this.sequence:-1,localRevision:save.submittedRevision,
        input:{saveId:save.saveId},phase:'UNKNOWN'}:null;
      this.publish({...blank(),draft,templateSource:server.templateSource??null,
        localRevision,dirty:true,conflict,comparison:server,saving});
    }catch(error){this.publish({error:failed(error)});}
    finally{this.publish({pending:false});}
  }
  async compare(current=undefined,denied=undefined){
    const {draft,pending,saving}=this.state;
    if(!draft||pending||saving)return;
    this.publish({pending:true,error:null});
    try{
      const server=await this.api.get(draft.graphId);
      if(current?.()===false)return;
      const conflict=server.revision!==draft.revision;
      this.publish({comparison:current&&!conflict?null:server,conflict});
    }catch(error){
      if(current?.()===false)return;
      if([401,403,404].includes(error.status))denied?.();
      this.publish({error:failed(error)});
    }
    finally{this.publish({pending:false});}
  }
  async load(graph,{discard=false,target=undefined,current=undefined}={}){
    if(this.state.pending||this.state.saving||this.state.creating)return;
    if(this.state.dirty&&!discard){this.publish({error:'UNSAVED_GRAPH_CHANGES'});return;}
    const sequence=this.sequence;
    this.publish({pending:true,error:null});
    try{
      const found=await this.api.get(identity(graph.trim()));
      if(current?.()===false||sequence!==this.sequence)return;
      if((target?.templateId&&(found.templateSource?.templateId!==target.templateId||
          found.templateSource.templateRevision!==target.templateRevision))||
          (target?.revision&&found.revision!==target.revision)||
          (target?.node&&!found.graph.nodes.some(node=>node.nodeId===target.node))){
        this.publish({error:'GRAPH_TARGET_STALE'});
        return;
      }
      this.install(found);
    }catch(error){if(current?.()!==false&&sequence===this.sequence)this.publish({error:failed(error)});}
    finally{this.publish({pending:false});}
  }
  async create(title){
    if(this.state.pending||this.state.saving||this.state.creating)return;
    if(this.state.dirty){this.publish({error:'UNSAVED_GRAPH_CHANGES'});return;}
    await this.createRequest(Object.freeze({requestId:this.id(),title:title.trim()}),'submit',false);
  }
  async recoverCreate(action){
    if(action==='query'&&!this.state.pending&&this.state.creating)await this.createRequest(this.state.creating,action,true);
  }
  async createRequest(input,action,retry){
    this.publish({pending:true,creating:input,error:null});
    let created;
    try{
      created=await (action==='query'?this.api.queryCreate(input.requestId):this.api.create(input));
      this.install(await this.api.get(created.graphId));
    }catch(error){
      if(!created&&!retry&&error.status>=400&&error.status<500&&rejected.has(error.code))this.publish({creating:null,error:failed(error)});
      else this.publish({creating:input,error:failed(error)});
    }finally{this.publish({pending:false});}
  }
  input(draft){
    const raw=this.wire?.graphId===draft.graphId?this.wire:null;
    const keep=(value,original,text)=>text&&(value===original||JSON.stringify(value)===JSON.stringify(original))
      ?text:draft.editor.scenarioPlan?scenarioWire(value):JSON.stringify(value);
    return Object.freeze({saveId:this.id(),expectedRevision:draft.revision,title:draft.title,
      graphJson:keep(draft.graph,raw?.graph,raw?.graphJson),
      editorStateJson:keep(draft.editor,raw?.editor,raw?.editorStateJson)});
  }
  async preview(){
    const draft=this.state.draft;
    if(!draft||this.state.pending||this.state.saving||this.state.conflict)return;
    this.discardPreview();
    const ticket=new AbortController(),sequence=this.sequence;this.analysisAbort=ticket;
    this.publish({analyzing:true,error:null,...(draft.editor.scenarioPlan?{scenario:null,analysisCurrent:false}:{})});
    try{
      const result=await this.api.preview(draft.graphId,this.input(draft),ticket.signal);
      if(this.analysisAbort===ticket&&this.sequence===sequence){
        if(result.analysis.status==='FAILED'&&this.state.analysisCurrent&&this.state.analysis?.status==='VALID'){
          this.publish({error:'PREVIEW_UNAVAILABLE'});
        }else{
          this.publish({analysis:result.analysis,analysisCurrent:true,scenario:result.scenario??null});
          return result.analysis;
        }
      }
    }catch(error){if(this.analysisAbort===ticket)this.publish({error:failed(error),
      conflict:error.status===409&&['CAS_CONFLICT','GRAPH_REVISION_CONFLICT'].includes(error.code)});}
    finally{if(this.analysisAbort===ticket){this.analysisAbort=null;this.publish({analyzing:false});}}
  }
  async save(){
    if(!this.state.draft||this.state.conflict||this.state.saving||this.state.creating||this.state.pending)return;
    const draft=this.state.draft;
    const operation={graphId:draft.graphId,revision:draft.revision,sequence:this.sequence,localRevision:this.state.localRevision,input:this.input(draft),phase:'UNKNOWN'};
    await this.saveRequest(operation,'submit',false);
  }
  async recoverSave(action){
    if(this.state.pending||!this.state.saving)return;
    if(action!=='query'&&(this.state.saving.phase==='UNKNOWN'||!['resume','cancel'].includes(action)))return;
    await this.saveRequest(this.state.saving,action,true);
  }
  async saveRequest(operation,action,retry){
    this.publish({pending:true,saving:operation,error:null});
    const id=operation.input.saveId;
    let record;
    try{
      switch(action){
        case 'query': record=await this.api.querySave(id,operation);break;
        case 'resume':case 'cancel':record=await this.api.advanceSave(id,operation,action);break;
        default:record=await this.api.save(operation.graphId,operation.input,operation.operationId);
      }
      if(record.phase==='COMMITTED'){
        this.discardPreview();
        const includesAllEdits=this.sequence===operation.sequence;
        const latest=this.state.comparison;
        const conflict=latest&&BigInt(latest.revision)>BigInt(record.resultRevision);
        this.publish({saving:null,receipt:record,conflict:!!conflict,comparison:conflict?latest:null,draft:{...this.state.draft,revision:record.resultRevision},
          dirty:!includesAllEdits,analysisCurrent:false,analyzing:false,scenario:null});
        if(includesAllEdits){
          try{
            const scenario=!!this.state.draft.editor.scenarioPlan;
            const found=await this.api.get(operation.graphId,scenario?record.resultRevision:null);
            if(this.sequence===operation.sequence&&found.revision===record.resultRevision){
              if(scenario){
                // 原修订回读确认内容，实时授权和字段必须重新预检。
                const local=this.state.draft;
                if(found.title!==local.title||!sameDocument(found.graph,local.graph)||!sameDocument(found.editor,local.editor)){
                  this.publish({error:'GRAPH_READBACK_MISMATCH',conflict:true,comparison:found});
                  return;
                }
                this.rememberWire(found);
              }
              this.publish({analysis:found.analysis,analysisCurrent:!scenario});
            }
          }catch(error){this.publish({error:failed(error)});}
        }
      }else if(record.phase==='ABORTED'){
        this.publish({saving:null,receipt:record,error:record.reason,
          conflict:this.state.conflict||['CAS_CONFLICT','GRAPH_REVISION_CONFLICT'].includes(record.reason)});
      }else this.publish({saving:{...operation,phase:record.phase,operationId:record.operationId},receipt:record});
    }catch(error){
      // 服务端先查询原意图，再拒绝未准入的配置。这种明确拒绝可结束原保存的结果未知状态。
      const unadmitted=error.status===422&&error.code==='GRAPH_CONFIGURATION_NOT_ADMITTED';
      if(!retry&&error.status===409&&['CAS_CONFLICT','GRAPH_REVISION_CONFLICT'].includes(error.code))
        this.publish({saving:null,error:failed(error),conflict:true});
      else if(unadmitted||(!retry&&error.status>=400&&error.status<500&&rejected.has(error.code)))
        this.publish({saving:null,error:failed(error)});
      else this.publish({saving:{...operation,phase:'UNKNOWN'},error:failed(error)});
    }finally{this.publish({pending:false});}
  }
  async lookupSave(id){
    if(this.state.saving||this.state.creating||this.state.pending)return;
    this.publish({pending:true,error:null});
    try{this.publish({receipt:await this.api.querySave(id.trim())});}
    catch(error){this.publish({error:failed(error)});}
    finally{this.publish({pending:false});}
  }
}
