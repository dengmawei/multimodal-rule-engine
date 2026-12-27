import samples from './managed-transfer.json' with {type:'json'};
import {stagedRun} from './backlog.mjs';

// 分段曲线、机组、观测时间和旧信封的 ownerEpoch 仅作 FE20 导航载体。
// 分区代次、原点、命令和日历只用同一候选 Java 投影，不合成运行级权属。
export function managedRun(name){
  const view=structuredClone(samples[name]);
  const row=stagedRun();
  const binding={operationId:view.run,version:view.version,graphId:view.graph,runScope:view.run};
  Object.assign(row.stageCurve.context,binding);
  Object.assign(row,binding,{title:'受管接续演练',latestVersion:null,actions:[],changes:[],
    controlRevision:view.revision,managedTransfer:view,instance:view.interrupted?'INTERRUPTED':'RUNNING',
    delivery:'UNOBSERVED',deliveryBacklog:null,deliveries:[],commit:'UNOBSERVED',members:[],expectedMembers:null});
  return row;
}
