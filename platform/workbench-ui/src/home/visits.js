import {shallowRef,ref} from 'vue';
import {identity,revision} from '../preview/wire-values.js';

const limit=5;
export const draftKey=row=>JSON.stringify([row.graph,row.revision,row.node]);
function reference(row){
  revision(row.revision);
  return {graph:identity(row.graph),revision:row.revision,node:row.node?identity(row.node):undefined};
}

// 只保存定位字段。标题、草稿正文、观测值和授权均不进入访问记录。
export function useVisits({client,space,access,signal}){
  const key=JSON.stringify(['gewu.visits',client.base,space,access.actorId]);
  const recent=shallowRef([]),pins=shallowRef([]),temporary=ref(false);
  try{
    const raw=localStorage.getItem(key);
    if(raw){
      const saved=JSON.parse(raw);
      recent.value=saved.recent.slice(0,limit).map(reference);
      pins.value=saved.pins.slice(0,limit).map(reference);
    }
  }catch{temporary.value=true;}

  function persist(){
    if(signal.aborted)return;
    try{
      localStorage.setItem(key,JSON.stringify({recent:recent.value,pins:pins.value}));
      temporary.value=false;
    }catch{temporary.value=true;}
  }
  function visit(row){
    if(signal.aborted)return;
    const target=reference(row);
    if(recent.value.length&&draftKey(recent.value[0])===draftKey(target))return;
    recent.value=[target,...recent.value.filter(item=>item.graph!==row.graph)].slice(0,limit);
    persist();
  }
  function pinned(row){
    return pins.value.some(item=>draftKey(item)===draftKey(row));
  }
  function toggle(row){
    if(pinned(row))pins.value=pins.value.filter(item=>draftKey(item)!==draftKey(row));
    else if(pins.value.length<limit)pins.value=[reference(row),...pins.value];
    persist();
  }
  function forget(graph){
    recent.value=recent.value.filter(item=>item.graph!==graph);
    pins.value=pins.value.filter(item=>item.graph!==graph);
    persist();
  }
  return {recent,pins,temporary,visit,pinned,toggle,forget,limit,search:ref(''),favorites:ref(false)};
}
