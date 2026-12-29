import {configForPage} from '../configuration-wire.js';
import {sameEnd} from '../port-contract.js';
import {removeParameter,validAttachment} from '../scenario-plan.js';

const operators = {
  condition:'condition.evaluate', 'sustained-alarm':'alarm.sustained',
  mapping:'statistics.alarm-event-mapping', count:'statistics.event-count'
};
const sequence = Object.keys(operators);
const maximum = 2147483647;

export function alarmNodes(graph) {
  if (graph.nodes.length !== sequence.length && !validAttachment('ALARM',graph)) return null;
  const nodes = Object.fromEntries(graph.nodes.map(n => [n.nodeId,n]));
  return sequence.every(id => nodes[id]?.operatorType === operators[id]) ? nodes : null;
}

// 只恢复当前服务诊断指向的单一缺边或错源，不删其他边、不补造节点或包证明。
export function alarmRepair(graph,analysis) {
  if (!alarmNodes(graph) || !analysis) return null;
  for (const d of analysis.diagnostics) {
    const index = sequence.indexOf(d.nodeId);
    if (d.severity !== 'ERROR' || index <= 0 || d.portId !== 'in') continue;
    const from = {nodeId:sequence[index-1],portId:'out'};
    const to = {nodeId:d.nodeId,portId:'in'};
    const incoming = graph.edges.filter(e => sameEnd(e.to,to));
    if (d.code === 'SCENARIO_EDGE_MISSING' && !incoming.length && graph.edges.length < 128) {
      const edgeId = d.nodeId+'.in';
      if (!graph.edges.some(e => e.edgeId === edgeId))
        return {from,to,edges:[...graph.edges,{edgeId,from,to}]};
    }
    if (d.code === 'SCENARIO_EDGE_MISMATCH' && incoming.length === 1
        && d.edgeId === incoming[0].edgeId && !sameEnd(incoming[0].from,from))
      return {from,to,edges:graph.edges.map(e => e === incoming[0] ? {...e,from} : e)};
  }
  return null;
}

// 限于机组温度场景。复杂谓词及未知版配置交给原包编辑，不将其解释为固定阈值。
export function alarmConfig(graph) {
  const nodes = alarmNodes(graph);
  if (!nodes) return null;
  try {
    const read = id => configForPage(nodes[id].configJson);
    const condition = read('condition'), alarm = read('sustained-alarm');
    const mapping = read('mapping'), count = read('count');
    const threshold = (id,op) => {
      const rule = condition.conditions.find(c => c.id === id);
      const test = rule?.all?.[0];
      if (rule?.requires !== 'membersComplete' || rule.not || rule.all?.length !== 1 ||
          test.field !== 'meanTemperature' || test.op !== op || test.unit !== 'Cel' ||
          !Number.isFinite(test.value)) throw new Error('UNSUPPORTED_PREDICATE');
      return test.value;
    };
    if (condition.kind !== 'group-temperature-snapshot' || alarm.kind !== condition.kind ||
        alarm.trigger !== 'hot' || ![undefined,'cool'].includes(alarm.recovery) ||
        !['hot','cool'].every(id => condition.exclusive?.includes(id)) ||
        alarm.evidence !== 'INTERVAL' || alarm.policy !== 'STRICT' || count.policy !== 'STRICT' ||
        !Array.isArray(count.items) || !count.items.every(item => Array.isArray(item?.actions))) return null;
    const linked = mapping.sourceNodeId === 'sustained-alarm' &&
      ['definitionId','definitionVersion','ruleVersion','policy'].every(k => mapping[k] === alarm[k]);
    return {nodes,condition,alarm,mapping,count,linked,
      high:threshold('hot','GT'),low:threshold('cool','LE')};
  } catch { return null; }
}

export function alarmFields(model) {
  const {triggerSeconds,recoverySeconds,recovery,definitionVersion} = model.alarm;
  const {retentionMillis,maxEvents,maxObjects,items} = model.count;
  const distinct = items.filter(item=>item.method==='DISTINCT');
  const actions = distinct.length===1 ? distinct[0].actions.join(',') : null;
  return {triggerSeconds,recoverySeconds,recovery:recovery ?? '',definitionVersion,
    retentionMillis,maxEvents,maxObjects,actions};
}

export function fieldError(model,fields) {
  const valid = (n,min,max) => Number.isInteger(n) && n >= min && n <= max && !Object.is(n,-0);
  if (![fields.triggerSeconds,fields.recoverySeconds].every(n => valid(n,0,maximum)))
    return '触发和恢复均须填写 0 至 2147483647 的整数秒。';
  if (!['','cool'].includes(fields.recovery)) return '恢复判断须引用上游独立条件或明确为假。';
  if (!valid(fields.retentionMillis,1,maximum) || ![fields.maxEvents,fields.maxObjects].every(n => valid(n,1,64)))
    return '去重保留须为 1 至 2147483647 毫秒，事件和对象上限均为 1 至 64 的整数。';
  if (!/^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/.test(fields.definitionVersion))
    return '定义版本须以字母或数字开头，最多 128 个字符。';
  const before = alarmFields(model);
  if (fields.actions!==before.actions && (!before.actions ||
      !['TRIGGERED','RECOVERED','TRIGGERED,RECOVERED'].includes(fields.actions)))
    return '请核对对象去重使用的事件动作。';
  if (['triggerSeconds','recoverySeconds','recovery'].some(k => before[k] !== fields[k])
      && before.definitionVersion === fields.definitionVersion)
    return '计时或恢复条件已变化，请填写新的定义版本并同步事件映射。';
  return '';
}

// 独立恢复的取消需要真正省略 recovery。映射的来源、版本与策略在同一编辑序号内同步。
export function alarmChanges(model,fields) {
  const error = fieldError(model,fields);
  if (error) throw new Error(error);
  const {definitionVersion,triggerSeconds,recoverySeconds,recovery,retentionMillis,maxEvents,maxObjects} = fields;
  const {definitionId,ruleVersion,policy} = model.alarm;
  const count = {retentionMillis,maxEvents,maxObjects};
  if (fields.actions!==alarmFields(model).actions) {
    count.items=model.count.items.map(item=>item.method==='DISTINCT'
      ? {...item,actions:fields.actions.split(',')} : item);
  }
  return {
    'sustained-alarm':{definitionVersion,triggerSeconds,recoverySeconds,recovery:recovery || removeParameter},
    mapping:{definitionVersion,definitionId,ruleVersion,policy,sourceNodeId:'sustained-alarm'},
    count
  };
}
