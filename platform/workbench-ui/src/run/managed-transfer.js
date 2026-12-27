import {exactFields,identity,revision} from '../preview/wire-values.js';

const operations={START:'启动',MOVE:'同版搬移',SWITCH:'换版',ROLLBACK:'回退',REVOKE:'紧急撤权'};
const views={SHIFT:'班次',PRODUCTION_DAY:'生产日',NATURAL_DAY:'自然日'};
const refusals={
  OLD_VERSION_OWNS_ALARM:'旧版仍负责未恢复告警，等待自然恢复。',
  OLD_VERSION_OWNS_WINDOW:'旧版仍负责未定稿窗口。',
  PREDECESSOR_OUTSTANDING:'原交付或阶段交接尚未结清。',
  QUERY_ORIGINAL_COMMIT:'有计算提交待查证，请由原宿主核对原批。',
  AUTHORIZATION_CHANGED:'授权已变化。',
  CONTROL_REVISION_CHANGED:'控制修订已变化。',
  ROLLBACK_PLAN_MISMATCH:'回退计划与前一计划不符。'
};
function check(condition){
  if(!condition)throw new Error('INVALID_MANAGED_TRANSFER');
}
function distinct(items,key){
  check(Array.isArray(items)&&items.length<=10000&&new Set(items.map(key)).size===items.length);
}

// 未决查证严格绑定原意。控制端拒绝也是终局，不能把“查原批”与命令本身未返回混为一谈。
export function requestKey(view){
  const c=view.command;
  return JSON.stringify([view.space,view.graph,view.run,c.request,c.operation,c.base,c.target,
    c.worker,c.move?.stage,c.move?.partition,c.switchMillis]);
}

function outcome(command,state){
  const d=command.decision;
  if(d===null)return {status:'结果未知',reason:'未取得原命令决定，请刷新观测核对原请求。'};
  exactFields(d,['result','revision','version']);
  identity(d.version);
  const at=revision(d.revision);
  check(at<=revision(state.revision)&&typeof d.result==='string'&&d.result.length>0);
  if(at===revision(state.revision))check(d.version===state.version);
  const revoke=command.operation==='REVOKE';
  if(d.result===(revoke?'INTERRUPTED':command.operation)){
    check(at===revision(command.base)+1n&&(revoke?state.interrupted:d.version===command.target));
    return {status:'已确认',reason:revoke?'已中断登记，保留原责任。':'仅代表当次决定。'};
  }
  check(!Object.hasOwn(operations,d.result)&&d.result!=='INTERRUPTED');
  const conflict=/^NO_COMMON_BOUNDARY\/([A-Za-z0-9._:-]+)\/(SHIFT|PRODUCTION_DAY|NATURAL_DAY)$/.exec(d.result);
  const reason=conflict?'节点 '+conflict[1]+' 的'+views[conflict[2]]+'没有共同边界。':
    Object.hasOwn(refusals,d.result)?refusals[d.result]:'拒绝原因未映射，请核对控制端记录。';
  return {status:'已拒绝',reason};
}

// 只认同空间、规则、运行、当前版本和控制修订的只读投影。许可、证据与原始恢复内容不进入页面。
export function managedReport(row,space){
  const view=row.managedTransfer;
  exactFields(view,['space','graph','run','revision','version','interrupted','calendars','command','partitions']);
  check(view.space===space&&view.graph===row.graphId&&view.run===row.operationId&&view.version===row.version&&
    view.revision===row.controlRevision&&typeof view.interrupted==='boolean');
  const cmd=view.command;
  exactFields(cmd,['request','operation','base','target','worker','move','switchMillis','decision']);
  identity(cmd.request);
  revision(cmd.base);
  check(Object.hasOwn(operations,identity(cmd.operation)));
  if(cmd.operation==='REVOKE')check(cmd.target===null&&cmd.worker===null);
  else {
    identity(cmd.target);
    identity(cmd.worker);
  }
  if(cmd.operation==='MOVE'){
    exactFields(cmd.move,['stage','partition']);
    identity(cmd.move.stage);
    identity(cmd.move.partition);
  }else check(cmd.move===null);
  let boundary='';
  if(['SWITCH','ROLLBACK'].includes(cmd.operation)){
    check(revision(cmd.switchMillis)<=8640000000000000n);
    boundary=new Date(Number(cmd.switchMillis)).toISOString();
  }else check(cmd.switchMillis===null);
  const result=outcome(cmd,view);
  distinct(view.calendars,c=>identity(c.node));
  const calendars=view.calendars.map(c=>{
    exactFields(c,['node','id','version','zone','views']);
    identity(c.id);
    revision(c.version);
    check(typeof c.zone==='string'&&c.zone.length>0);
    distinct(c.views,identity);
    check(c.views.length&&c.views.every(v=>Object.hasOwn(views,v)));
    return {...c,labels:c.views.map(v=>views[v]).join('、')};
  });
  distinct(view.partitions,p=>JSON.stringify([identity(p.stage),identity(p.partition)]));
  check(view.partitions.length);
  const open=[];
  for(const [index,p] of view.partitions.entries()){
    exactFields(p,['stage','partition','worker','epoch','originCommit','keys','positions',
      'alarms','windows','pendingDelivery','pendingHandoff']);
    identity(p.worker);
    check(revision(p.epoch)>0n&&revision(p.epoch)<=revision(view.revision)&&Number.isSafeInteger(p.keys)&&p.keys>=0);
    revision(p.originCommit);
    check(p.positions&&typeof p.positions==='object'&&!Array.isArray(p.positions));
    for(const [channel,pos] of Object.entries(p.positions)){
      identity(channel);
      revision(pos);
    }
    check(typeof p.pendingDelivery==='boolean'&&typeof p.pendingHandoff==='boolean');
    distinct(p.alarms,identity);
    distinct(p.windows,identity);
    const labels=[...p.alarms.map(id=>'告警 '+id),...p.windows.map(id=>'窗口 '+id)];
    if(p.pendingDelivery)labels.push('交付未结');
    if(p.pendingHandoff)labels.push('阶段交接未结');
    if(labels.length)open.push({index,labels:labels.join('、'),stage:p.stage,partition:p.partition});
  }
  // 同一修订的搬移只能用指定分区核对，后续修订可能再次搬移，不反推历史决定。
  if(cmd.decision?.result==='MOVE'&&cmd.decision.revision===view.revision){
    check(view.partitions.some(p=>p.stage===cmd.move.stage&&p.partition===cmd.move.partition&&
      p.worker===cmd.worker&&p.epoch===view.revision));
  }
  return {view,calendars,open,boundary,action:operations[cmd.operation],...result};
}
