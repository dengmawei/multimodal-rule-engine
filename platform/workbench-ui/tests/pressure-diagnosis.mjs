import {projection} from './run-fixture.mjs';

const at=seconds=>new Date(Date.UTC(2026,11,20,4,0,seconds)).toISOString();

// 独立的页面样本。临界点沿用分组算子验证的成员与时间，18、20 秒由受控输出场景补充。
export function pressureRun(position=1) {
  const [missing,period,unknown]=projection().items;
  function point(second) {
    const waiting=second===18,absent=second===15,lost=second===20;
    const {nodes,edges}=missing;
    const selected=absent?'associate':second===16?'mean':'output';
    const members=Array.from({length:40},(_,i)=>({
      assetId:'P'+String(61+i).padStart(3,'0'),state:i?'VALID':absent?'EXPIRED':'RECOVERED',
      lastValidAt:at(i?12:absent?0:16)
    }));
    return {
      observedAt:at(second),elapsedMillis:second*1000,instance:'RUNNING',
      calculation:absent?'WAITING':'NORMAL',commit:'COMMITTED',delivery:lost?'UNKNOWN':'NONE',
      cause:absent?'MISSING':lost?'UNKNOWN':'NONE',nodeId:selected,
      reason:absent?'P061 采样到期，等待有效读数':waiting?'等待下一周期':
        lost?'目标 B 的回执尚未确认':'全员有效，均值已更新',
      members,expectedMembers:40,edges,
      nodes:nodes.map(n=>{
        const node={...n,state:'NORMAL'};
        if(absent&&n.nodeId!=='input') node.state='WAITING';
        if(!absent&&n.nodeId==='mean') node.reading={value:'0.79',unit:'MPa'};
        if(n.nodeId==='output'&&waiting) Object.assign(node,{state:'WAITING_PERIOD',nextDueAt:at(20)});
        if(n.nodeId==='output'&&lost) node.state='UNKNOWN';
        return node;
      }),
      queues:[],recovery:[],frames:[],sources:[],
      deliveries:lost?unknown.deliveries.map((d,i)=>({...d,state:i?'UNKNOWN':'ACKNOWLEDGED',
        waitMillis:i?'1200':'0',receiptId:i?null:'receipt-A'})):[]
    };
  }
  const row={...period,...point(20),operationId:'pressure-run',graphId:'pressure',groupId:'GB20',
    title:'机组平均压差',eventId:'pressure-20',history:[15,16,18].map(point),actions:[],changes:[],
    observedAt:at(19+position),deliveryBacklog:'1',waitMillis:'1200'};
  const node=row.nodes.find(n=>n.nodeId==='mean');
  const input={position:String(position),inputDigest:'sha256:'+position.toString(16).padStart(64,'0'),
    unit:'MPa',value:'0.79',coverage:'COMPLETE'};
  node.samplingAllowed=true;
  node.sample={...input,trial:{...input,nodeId:'mean',graphId:row.graphId,groupId:row.groupId,version:'V4',
    operationId:'trial',runScope:'isolated',phase:'COMPLETED',releaseState:'RELEASED',
    truncated:false,externalWrites:0,occurrences:1,assertionStatus:'PASSED'}};
  return row;
}
