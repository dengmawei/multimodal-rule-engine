import {readFileSync} from 'node:fs';

const load=name=>JSON.parse(readFileSync(new URL('../../../workbench-service/src/'+name+'.json',import.meta.url)));
const sample=name=>load('test/scenarios/scenario-planning/'+name);
const patterns=load('main/resources/graph/scenario-forms');
export const forms=Object.fromEntries(Object.entries(patterns).map(([kind,nodes])=>{
  const {points}=sample(kind).scenario;
  return [kind,{nodes,roles:Object.fromEntries(points.map(p=>[p.role,p.unit]))}];
}));

// 只模拟 ScenarioForms.build 的响应形状。来源没有客户端包引用，也不能据此认定具备试算授权。
export function scenarioForm(kind,attached=false){
  const result=sample(kind);
  if(!attached)return result;
  const graph=JSON.parse(result.edit.graphJson);
  const window=JSON.parse(sample('window-trial/result').form.edit.graphJson);
  const target={WINDOW:'window',METER:'delta',ALARM:'condition'}[kind];
  const outputs={WINDOW:['equal'],METER:['shift','day'],ALARM:['count']}[kind];
  graph.nodes.push({...window.nodes.find(n=>n.nodeId==='source'),operatorType:'fixture.'+kind.toLowerCase()});
  graph.edges.push({edgeId:target+'.in',from:{nodeId:'source',portId:'out'},to:{nodeId:target,portId:'in'}});
  graph.terminals=outputs.map(nodeId=>({nodeId,portId:'out',mode:'DISCARD_AUDITED'}));
  result.edit.graphJson=JSON.stringify(graph);
  return result;
}
