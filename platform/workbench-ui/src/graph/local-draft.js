import {graphDocument} from '../api/graph-api.js';
import {identity,revision} from '../preview/wire-values.js';

// 暂存只在当前标签页使用。键包含管理入口、空间和操作者，不保存凭据、目录、分析或运行授权。
const key=(base,space,actor)=>JSON.stringify(['gewu.graph',base,space,actor]);
export function forgetLocal(base,space,actor){
  try{sessionStorage.removeItem(key(base,space,actor));}catch{/* 存储被禁用时仍允许退出。 */}
}

export function checkpoint(state){
  const {draft,saving,localRevision}=state;
  if(!draft||(!state.dirty&&!saving))return null;
  return {draft,localRevision,save:saving?{
    saveId:saving.input.saveId,operationId:saving.operationId,
    submittedRevision:saving.localRevision
  }:null};
}

export function parseCheckpoint(raw){
  const {draft,localRevision,save}=JSON.parse(raw);
  const {graphId,title,revision:base,editor}=draft;
  identity(graphId);
  revision(base);
  if(typeof title!=='string'||title.length>256||!editor||typeof editor!=='object'||Array.isArray(editor)
    ||!Number.isSafeInteger(localRevision)||localRevision<0)throw new Error('LOCAL_INVALID');
  if(save){
    identity(save.saveId);
    if(save.operationId!=null)identity(save.operationId);
    if(!Number.isSafeInteger(save.submittedRevision)||save.submittedRevision<0||save.submittedRevision>localRevision)
      throw new Error('LOCAL_INVALID');
  }
  const graph=graphDocument(draft.graph,editor.scenarioPlan);
  if(graph.alarmDelivery&&Object.hasOwn(editor,'publicationPanel'))throw new Error('LOCAL_INVALID');
  return {draft:{graphId,title,revision:base,editor,graph},localRevision,save};
}

export function localDraft(client,space,actor){
  const id=key(client.base,space,actor);
  return {
    read(){
      const raw=sessionStorage.getItem(id);
      return raw?parseCheckpoint(raw):null;
    },
    write(copy){
      if(client.scope?.aborted)return;
      if(copy)sessionStorage.setItem(id,JSON.stringify(copy));
      else sessionStorage.removeItem(id);
    }
  };
}

// 对比按稳定身份配对，不能仅凭数量判断节点、配置和端口是否相同。
export function differences(server,local){
  const changes=[];
  function compare(label,before,after){
    if(before!==after)changes.push({label,before,after});
  }
  compare('名称',server.title,local.title);
  for(const [list,id,label] of [['nodes','nodeId','节点'],['edges','edgeId','连线']]){
    const map=draft=>new Map(draft.graph[list].map(item=>[item[id],item]));
    const before=map(server),after=map(local);
    for(const key of new Set([...before.keys(),...after.keys()])){
      const a=before.get(key),b=after.get(key);
      const describe=row=>!row?'无':list==='edges'
        ?row.from.nodeId+'.'+row.from.portId+' → '+row.to.nodeId+'.'+row.to.portId
        :row.operatorType+' · '+row.packageDigest+' · 代次 '+row.catalogGeneration;
      compare(label+' '+key,describe(a),describe(b));
      if(a&&b&&list==='nodes')compare('参数 '+key,a.configJson,b.configJson);
    }
  }
  compare('终结设置',JSON.stringify(server.graph.terminals??[]),JSON.stringify(local.graph.terminals??[]));
  compare('画布布局',JSON.stringify(server.editor),JSON.stringify(local.editor));
  return changes;
}
