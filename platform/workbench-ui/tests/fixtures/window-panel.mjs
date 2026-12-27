import draft from '../../../contract-json/src/test/resources/workbench/v2/window.json' with {type:'json'};
import plan from '../../../contract-json/src/test/resources/workbench/v2/plan.json' with {type:'json'};
import preview from '../../../contract-json/src/test/resources/workbench/v2/preview.json' with {type:'json'};
import home from '../../../contract-json/src/test/resources/workbench/v2/home.json' with {type:'json'};
import vector from '../../../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json' with {type:'json'};
import onTime from '../../../build-support/local-integration/pump-samples/v2/unit-temperature-on-time.json' with {type:'json'};
import {readWindow} from '../../src/shared/window-evidence.js';
import {sourceKey} from '../../src/graph/form-model.js';

const sample=readWindow(draft,home.data.context);
const {graph,method,minimumMembers,minimumCoveragePercent,windowMillis,validityMillis}=sample;
const {resourceSnapshotId:snapshotId,packageDigest}=plan.data.plan;
const {branchId,policy,startMillis,endMillis}=vector.timely;
const nodeId=sample.output.nodeId;
const base={space:graph.spaceId,graphId:graph.graphId,revision:graph.graphRevision,localRevision:0};
const pkg={nodeId,packageDigest,catalogGeneration:'3'};
const config={method,minimumMembers,minimumCoveragePercent,windowMillis,validityMillis,
  minimumSamples:1,refreshMillis:0,branchTime:{timeSource:'SAMPLE',policy,waitMillis:'0'}};

// 按时用独立输入，迟到用运行向量。额外字段只服务于插槽测试，不作为正式协议。
function example(late){
  const readings=late?vector.samples.map(({id,reading,raw})=>({
    eventId:id,deviceId:reading.report.deviceId,sampledAtMillis:Number(reading.report.timestampMillis),
    takenAtMillis:Number(reading.takenAtMillis),seq:Number(reading.takeoverSeq),
    value:JSON.parse(raw).properties.temperature
  })):onTime.actions.filter(row=>row.id).map(row=>({
    eventId:row.id,deviceId:row.local[0],sampledAtMillis:row.sample*1000,takenAtMillis:row.at*1000,
    seq:row.order,value:row.fields.temperature
  }));
  const deadline=onTime.actions.find(row=>row.action==='deadline');
  const progress=onTime.actions.find(row=>row.action==='progress');
  const {timely,complete}=vector;
  return {snapshotId,groupId:sample.objectId,fieldPath:sample.inputs[0].fieldPath,unit:sample.inputs[0].unit,
    startMillis:Number(startMillis),endMillis:Number(endMillis),
    observationStartMillis:0,readings,steps:late?[10000,12000,13000]:[10000],
    version:late?vector.caseId+'.'+vector.caseVersion:onTime.case+'.'+onTime.version,
    title:late?'第 5 秒读数在第 12 秒接管':'全部按时接管',
    boundaries:{
      TIMELY:late?{markerSeq:Number(timely.marker.takeoverSeq),recordedAtMillis:Number(timely.marker.recordedAtMillis),
        cutoffMillis:Number(timely.marker.cutoffMillis),completedAtMillis:Number(timely.finalizedAtMillis)}:
        {markerSeq:deadline.order,recordedAtMillis:deadline.at*1000,cutoffMillis:deadline.end*1000,completedAtMillis:deadline.at*1000},
      STRICT:late?{markerSeq:Number(complete.marker.takeoverSeq),recordedAtMillis:Number(complete.marker.recordedAtMillis),
        trustedThroughMillis:Number(complete.marker.progressMillis),completedAtMillis:Number(complete.finalizedAtMillis)}:
        {markerSeq:progress.order,recordedAtMillis:progress.at*1000,trustedThroughMillis:progress.through*1000,
          completedAtMillis:progress.at*1000}
    }};
}

export function windowFixture(change={}){
  const sources=sample.inputs.map(p=>({
    node:{nodeId:p.from.nodeId,packageDigest:'sha256:'+'1'.repeat(64),catalogGeneration:'3'},
    fromPort:p.from.portId,toPort:p.to.portId,path:p.fieldPath,unit:p.unit,type:p.type
  }));
  const inputs=sample.inputs.map((p,i)=>({deviceId:p.deviceId,validityMillis,
    toPort:p.to.portId,sourceKey:sourceKey(sources[i])}));
  const {fieldPath,type,unit}=sample.inputs[0];
  const configJson=JSON.stringify({...config,...change});
  return structuredClone({base,node:{...pkg,configJson},writable:true,sources,
    proof:{...pkg,validationAttempt:'checked',normalizedConfigJson:configJson},
    time:{sources:[{timeSource:'SAMPLE',trusted:true}],maxWaitMillis:'60000'},
    binding:{...pkg,base:{...base},validationAttempt:'checked',groupId:sample.objectId,snapshotId,
      preview:Object.keys(change).length?null:{base:{...base},configJson,previewId:preview.data.previewId,
        editSequence:preview.data.draft.editSequence,response:plan},
      fieldPath,type,unit,branchId,policy,anchorMillis:0,startMillis:Number(startMillis),endMillis:Number(endMillis),
      timeSource:'SAMPLE',waitMillis:'0',stage:'FINAL',throughMillis:Number(endMillis),method,inputs,
      scripts:[example(false),example(true)]}
  });
}
