import {canonicalWireValue,identity,revision} from '../../preview/wire-values.js';

const same=(a,b)=>canonicalWireValue(a)===canonicalWireValue(b);

// 仅列出有权接收完整事件的当前组目标。实际成员、版本和资源摘要仍由工作台复核。
export function eventTargets(rows,space,group,members,fields){
  return rows.filter(row=>{
    try{
      identity(row.id);revision(row.bindingRevision);
      return row.authorized===true&&row.kind==='HTTP'&&row.spaceId===space&&row.objectId===group&&
        rows.filter(other=>other.id===row.id).length===1&&same(row.fields,fields)&&
        !row.acceptsMembers&&!['maxMembers','maxBytes','minIntervalMillis','pointScope'].some(k=>Object.hasOwn(row,k))&&
        (!members||!row.memberIds||members.length===row.memberIds.length&&members.every(id=>row.memberIds.includes(id)));
    }catch{return false;}
  });
}

export function sameEventBindings(draft,generated){
  const pins=graph=>graph.nodes.map(({nodeId,operatorType,packageDigest,catalogGeneration})=>
    ({nodeId,operatorType,packageDigest,catalogGeneration})).sort((a,b)=>a.nodeId.localeCompare(b.nodeId));
  return same(pins(draft.graph),pins(generated.graph))&&['selection','groupRevision','bindingDigest','calendar']
    .every(k=>same(draft.editor.scenarioPlan[k],generated.editor.scenarioPlan[k]));
}
