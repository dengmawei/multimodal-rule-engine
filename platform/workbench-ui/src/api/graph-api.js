import {checkForms,checkGenerated,checkScenarioPreview,checkScope} from '../graph/scenario-plan.js';
import {checkGuidance} from '../graph/port-contract.js';
import {checkBranchTime} from '../graph/branch-time.js';
import {checkPointOptions} from '../graph/graph-review.js';
import {checkSamplingTrial} from '../graph/sampling-trial.js';
import {checkTransfer} from '../run/diagnostics.js';
import {checkRelease} from '../run/release-review.js';
import {AssetApi} from './asset-api.js';
import {powerAttachment} from '../graph/energy/power-target.js';
import {alarmAttachment} from '../graph/alarm/delivery.js';
import {attachScope,checkReport} from '../graph/outputs/point-dependencies.js';
import {templateSource} from './scenario-api.js';
import {exactFields,identity,revision} from '../preview/wire-values.js';

const statusNames=['PARTIAL','INVALID','VALID','FAILED'];
const digest=/^sha256:[0-9a-f]{64}$/;
// 工作台整图分析最多 75 秒，保存还需要等待引用接续及修订提交。
const previewTimeout=85_000;
const saveTimeout=110_000;
const advanceSaveTimeout=60_000;
const array=(value,max)=>{if(!Array.isArray(value)||value.length>max)throw new Error('RESPONSE_INVALID');return value;};
const nullableIdentity=value=>{if(value!==null)identity(value);};

function binding(value){
  identity(value.nodeId);
  if(!digest.test(value.packageDigest)||typeof value.operatorType!=='string')throw new Error('RESPONSE_INVALID');
  revision(value.catalogGeneration);
  if(typeof value.configJson!=='string'||value.configJson.length>65536)throw new Error('RESPONSE_INVALID');
}

export function graphDocument(value,scope=null){
  exactFields(value,['nodes','edges'],['terminals','alarmDelivery']);
  array(value.nodes,32).forEach(node=>{
    exactFields(node,['nodeId','packageDigest','operatorType','catalogGeneration','configJson']);binding(node);
  });
  array(value.edges,128).forEach(edge=>{
    exactFields(edge,['edgeId','from','to']);identity(edge.edgeId);
    for(const end of [edge.from,edge.to]){exactFields(end,['nodeId','portId']);identity(end.nodeId);identity(end.portId);}
  });
  const terminals=array(value.terminals??[],32);
  if(Object.hasOwn(value,'alarmDelivery')){
    checkScope(scope);
    if(!alarmAttachment(value,scope))throw new Error('RESPONSE_INVALID');
    return {nodes:value.nodes,edges:value.edges,terminals,alarmDelivery:value.alarmDelivery};
  }
  const power=scope?.selection?.kind==='POWER';
  const powerSource=scope&&value.nodes.some(n=>n.operatorType==='gewu.industrial.power-reading');
  if(powerSource||power&&(scope.targets?.length||terminals.length||value.nodes.some(n=>n.nodeId==='source'))){
    checkScope(scope);
    if(!powerAttachment(value,scope))throw new Error('RESPONSE_INVALID');
  }else terminals.forEach(terminal=>{
    exactFields(terminal,['nodeId','portId','mode']);identity(terminal.nodeId);identity(terminal.portId);
    if(terminal.mode!=='DISCARD_AUDITED')throw new Error('RESPONSE_INVALID');
  });
  return {nodes:value.nodes,edges:value.edges,terminals:value.terminals??[]};
}

function parseAnalysis(value){
  exactFields(value,['status','diagnostics'],['nodes','plan']);
  if(!statusNames.includes(value.status)||((value.status==='VALID')!==Boolean(value.plan)))throw new Error('RESPONSE_INVALID');
  array(value.diagnostics,10000).forEach(row=>{
    identity(row.code);for(const key of ['nodeId','edgeId','portId'])nullableIdentity(row[key]??null);
    if(row.fieldPath!=null&&typeof row.fieldPath!=='string')throw new Error('RESPONSE_INVALID');
  });
  array(value.nodes??[],32).forEach(row=>{
    identity(row.nodeId);identity(row.validationAttempt);revision(row.catalogGeneration);
    if(!digest.test(row.packageDigest)||typeof row.normalizedConfigJson!=='string')throw new Error('RESPONSE_INVALID');
    if(Object.hasOwn(row,'branchTime'))checkBranchTime(row.branchTime,array);
    if(Object.hasOwn(row,'pointOptions'))checkPointOptions(row.pointOptions,array);
    array(row.ports,256).forEach(port=>{
      if(port.displayName!=null&&(typeof port.displayName!=='string'||!port.displayName.trim()||port.displayName.length>128))
        throw new Error('RESPONSE_INVALID');
      identity(port.portId);if(!['INPUT','OUTPUT'].includes(port.direction))throw new Error('RESPONSE_INVALID');
      if(port.guidance!=null)checkGuidance(port.guidance,identity,array);
      if(port.fields!=null){
        if(port.direction!=='OUTPUT')throw new Error('RESPONSE_INVALID');
        array(port.fields,10000).forEach(field=>{
          if(typeof field.path!=='string'||typeof field.type!=='string'
            ||[field.kind,field.meaning,field.unit].some(v=>v!=null&&typeof v!=='string'))throw new Error('RESPONSE_INVALID');
        });
      }
    });
  });
  if(value.plan){
    for(const field of ['graphFingerprint','planningInputFingerprint','planFingerprint'])
      if(!digest.test(value.plan[field]))throw new Error('RESPONSE_INVALID');
    array(value.plan.stages,32).forEach(row=>{identity(row.stageId);array(row.nodeIds,32).forEach(identity);});
    array(value.plan.exchanges,128).forEach(row=>{
      for(const field of ['exchangeId','edgeId','fromStage','toStage','mode'])identity(row[field]);
    });
  }
  return value;
}

const graphPath=(space,graph)=>`/api/workbench/spaces/${identity(space)}/graphs/${identity(graph)}`;
const requestPath=(space,kind,id)=>`/api/workbench/spaces/${identity(space)}/graph-${kind}-requests/${identity(id)}`;

/** 专用图接口继续复用现有仅内存凭据、同源 HTTP 和响应额度。 */
export class GraphApi {
  constructor(client,space){this.client=client;this.space=identity(space);}
  // 场景预检只需组目标目录。已有输出节点的建点意图仍须另外读取资产范围。
  async outputDirectory(){
    return this.client.checked(this.client.call('/api/workbench/spaces/'+this.space+'/output-targets'),rows=>
      array(rows,256).map(target=>{
        exactFields(target,['id','spaceId','objectId','bindingRevision','kind','fields'],
          ['acceptsMembers','maxMembers','maxBytes','minIntervalMillis','pointScope','memberIds']);
        if(Object.hasOwn(target,'memberIds')){
          const ids=array(target.memberIds,1000).map(id=>identity(id));
          if(!ids.length||new Set(ids).size!==ids.length)throw new Error('RESPONSE_INVALID');
        }
        identity(target.id);identity(target.objectId);revision(target.bindingRevision);
        if(target.spaceId!==this.space||!['POINT','HTTP'].includes(target.kind))throw new Error('RESPONSE_INVALID');
        return {...target,authorized:true,label:target.kind==='POINT'?'虚拟测点':'HTTP'};
      }));
  }
  async outputTargets(){
    const targets=await this.outputDirectory();
    if(!targets.some(t=>t.pointScope))return targets;
    const directory=await new AssetApi(this.client,this.space).read();
    return targets.map(t=>attachScope(t,directory));
  }
  pointPreflight(plan,signal){
    const path='/api/control/spaces/'+this.space+'/assets/point-preflight';
    return this.client.checked(this.client.call(path,'POST',plan,signal),result=>checkReport(result,plan));
  }
  directory(after=null){
    const path=`/api/workbench/spaces/${this.space}/graph-directory`+(after?'/after/'+identity(after):'');
    return this.client.checked(this.client.call(path),page=>{
      nullableIdentity(page.nextAfter);
      array(page.items,30).forEach(row=>{
        identity(row.graphId);revision(row.revision);
        if(typeof row.title!=='string'||!statusNames.includes(row.analysisState))throw new Error();
      });
      return page;
    });
  }
  created(work,id){
    return this.client.checked(work,row=>{
      exactFields(row,['graphId','requestId','resultRevision']);identity(row.graphId);
      if(row.requestId!==id||row.resultRevision!=='0')throw new Error('RESPONSE_INVALID');
      return row;
    });
  }
  create(input){
    identity(input.requestId);
    return this.created(this.client.call(`/api/workbench/spaces/${this.space}/graphs`,'POST',input),input.requestId);
  }
  queryCreate(id){return this.created(this.client.call(requestPath(this.space,'create',id)),id);}
  contractReport(graph, savedRevision) {
    revision(savedRevision);
    const path = graphPath(this.space, graph) + '/revisions/' + savedRevision + '/contract-report';
    return this.client.checked(this.client.call(path), row => {
      exactFields(row, ['graphId','revision','snapshotDigest','status','planEvidence','planFingerprint','bindings','diagnostics']);
      if (row.graphId !== graph || row.revision !== savedRevision || !digest.test(row.snapshotDigest)
          || !['PARTIAL','INVALID','VALID'].includes(row.status)
          || !(row.status === 'VALID' ? ['FROZEN_PLAN','HISTORICAL_SUMMARY'] : ['NO_PLAN']).includes(row.planEvidence)
          || (row.planEvidence === 'FROZEN_PLAN' ? !digest.test(row.planFingerprint) : row.planFingerprint !== null)) {
        throw new Error('RESPONSE_INVALID');
      }
      array(row.bindings,32).forEach(node => {
        identity(node.nodeId);
        revision(node.catalogGeneration);
        if (!digest.test(node.packageDigest) || typeof node.operatorType !== 'string') throw new Error('RESPONSE_INVALID');
        array(node.ports ?? [],256).forEach(port => {
          identity(port.portId);
          if (!['INPUT','OUTPUT'].includes(port.direction)) throw new Error('RESPONSE_INVALID');
        });
      });
      array(row.diagnostics,10000).forEach(issue => identity(issue.code));
      return row;
    });
  }
  samplingTrial(graph,input,signal){
    const path=graphPath(this.space,graph)+'/sampling-trial';
    return this.client.checked(this.client.call(path,'POST',input,signal,{timeoutMillis:previewTimeout}),
      report=>checkSamplingTrial(graph,input,report));
  }
  pointTrial(graph,input,signal){
    const path=graphPath(this.space,graph)+'/point-trial';
    return this.client.checked(this.client.call(path,'POST',input,signal,{timeoutMillis:previewTimeout}),report=>{
      exactFields(report,['graphId','graphRevision','planFingerprint','selectedNodeId','groupId','snapshotDigest','steps']);
      if(report.graphId!==graph||report.graphRevision!==input.graphRevision||report.planFingerprint!==input.planFingerprint
        ||report.selectedNodeId!==input.selectedNodeId||!digest.test(report.snapshotDigest)
        ||array(report.steps,32).length!==input.messages.length)throw new Error('RESPONSE_INVALID');
      identity(report.groupId);
      const sample=(item,index)=>{
        identity(item.assetId);identity(item.deviceId);identity(item.businessPointId);identity(item.pointCode);
        if(!Number.isInteger(item.position)||item.position<0||item.position>index||!Number.isFinite(item.temperature)
          ||typeof item.sampleTime!=='string'||!(/^-?\d+$/).test(item.sampleTime))throw new Error('RESPONSE_INVALID');
      };
      report.steps.forEach((step,index)=>{
        if(step.position!==index||step.raw!==input.messages[index]||typeof step.complete!=='boolean'
          ||(step.meanC!==null&&(!step.complete||!Number.isFinite(step.meanC))))throw new Error('RESPONSE_INVALID');
        if(step.reading!==null)sample(step.reading,index);
        array(step.members,2).forEach(member=>{
          identity(member.assetId);
          if(!['VALID','NOT_SEEN','EXPIRED'].includes(member.status)
            ||(member.status==='NOT_SEEN')!==(member.sample===null))throw new Error('RESPONSE_INVALID');
          if(member.sample!==null){
            sample(member.sample,index);
            if(member.assetId!==member.sample.assetId)throw new Error('RESPONSE_INVALID');
          }
        });
        if(step.output!==null){
          const {groupId,ruleVersion,meanC,targets}=step.output;
          if(groupId!==report.groupId||!Number.isFinite(meanC)||meanC!==step.meanC)throw new Error('RESPONSE_INVALID');
          identity(ruleVersion);
          array(targets,32).forEach(t=>{identity(t.id);revision(t.bindingRevision);});
        }
      });
      return report;
    });
  }
  pointVersions(graph,signal){
    return this.#versions(graph,signal,false);
  }
  // 受管场景的纯审计版本没有目标。发布与启动仍须核对原修订候选及控制准入。
  samplingVersions(graph,signal){
    return this.#versions(graph,signal,true);
  }
  #versions(graph,signal,allowEmptyTargets){
    const path='/api/control/spaces/'+this.space+'/point-rules/'+identity(graph);
    return this.client.checked(this.client.call(path,'GET',null,signal),row=>{
      if(row.graphId!==graph||!['IDLE','RUNNING','PAUSED','STOPPED'].includes(row.instance)
        ||(row.instance==='IDLE')!==(row.run===null))throw new Error('RESPONSE_INVALID');
      revision(row.controlRevision);revision(row.ownerEpoch);
      array(row.actions,7).forEach(identity);
      if(row.run)identity(row.operationId);
      checkRelease(row,this.space);
      checkTransfer(row);
      for(const value of [row.published,row.run]){
        if(value===null)continue;
        identity(value.id);identity(value.version);identity(value.groupId);
        revision(value.graphRevision);revision(value.snapshotRevision);
        if(!digest.test(value.planFingerprint)||!Array.isArray(value.targets)||(!allowEmptyTargets&&!value.targets.length)
          ||!value.targets.every(t=>typeof t==='string'))throw new Error('RESPONSE_INVALID');
        array(value.members,10000).forEach(identity);
        array(value.changes,1).forEach(change=>{
          for(const key of ['added','removed','missing','bindingChanges'])array(change[key],10000).forEach(identity);
        });
      }
      return row;
    });
  }
  admission(phase,input){
    if(!['PUBLISH','START'].includes(phase))throw new Error('INVALID_PHASE');
    const path=`/api/control/spaces/${this.space}/sample-starts/admission/${phase}`;
    return this.client.checked(this.client.call(path,'POST',input,undefined,{timeoutMillis:previewTimeout}),value=>{
      exactFields(value,['phase','graphId','graphRevision','planFingerprint','decision']);
      if(value.phase!==phase||value.graphId!==input.graphId||value.graphRevision!==input.graphRevision
        ||value.planFingerprint!==input.planFingerprint)throw new Error('RESPONSE_INVALID');
      const result=value.decision;
      const lists=['nodeIds','added','removed','missing','bindingChanges'];
      exactFields(result,['code','trafficWarning',...lists]);
      for(const key of lists)array(result[key],10000).forEach(identity);
      if(['PUBLISHABLE','STARTABLE'].includes(result.code)&&lists.some(key=>result[key].length))
        throw new Error('RESPONSE_INVALID');
      if(typeof result.trafficWarning!=='boolean'||!['MEMBERS_CHANGED','SNAPSHOT_MISMATCH','BINDING_MISSING',
        'UNBOUND_INPUT','POINT_PRODUCER_CONFLICT','DEPENDENCY_CYCLE','DIRECT_SOURCE','STALE_DIRECTORY',
        'SCOPE_DENIED','SDK_MISMATCH','CAPABILITY_MISSING',...(phase==='PUBLISH'?['PUBLISHABLE']:['STARTABLE','WAITING_CAPACITY'])]
        .includes(result.code))throw new Error('RESPONSE_INVALID');
      return result;
    });
  }
  scenarioForms(){
    return this.client.checked(this.client.call('/api/workbench/spaces/'+this.space+'/scenario-forms'),checkForms);
  }
  generate(graph,input){
    return this.client.checked(this.client.call(graphPath(this.space,graph)+'/scenario-forms','POST',input,
      undefined,{timeoutMillis:previewTimeout}),result=>checkGenerated(result,input,graphDocument));
  }
  get(graph,savedRevision=null){
    if(savedRevision!==null)revision(savedRevision);
    const path=graphPath(this.space,graph)+(savedRevision===null?'':'/revisions/'+savedRevision);
    return this.client.checked(this.client.call(path),value=>{
      exactFields(value,['graphId','revision','title','graphJson','editorStateJson','analysis'],['templateSource']);
      if(value.templateSource!=null)templateSource(value.templateSource);
      if(value.graphId!==graph||typeof value.title!=='string'||typeof value.graphJson!=='string'||typeof value.editorStateJson!=='string')
        throw new Error('RESPONSE_INVALID');
      revision(value.revision);
      const editor=JSON.parse(value.editorStateJson);
      if(editor===null||typeof editor!=='object'||Array.isArray(editor))throw new Error('RESPONSE_INVALID');
      if(savedRevision!==null&&savedRevision!==value.revision)throw new Error('RESPONSE_INVALID');
      if(Object.hasOwn(editor,'scenarioPlan'))checkScope(editor.scenarioPlan);
      const document=graphDocument(JSON.parse(value.graphJson),editor.scenarioPlan);
      if(document.alarmDelivery&&Object.hasOwn(editor,'publicationPanel'))throw new Error('RESPONSE_INVALID');
      return {...value,graph:document,editor,analysis:parseAnalysis(value.analysis)};
    });
  }
  preview(graph,input,signal){
    return this.client.checked(this.client.call(graphPath(this.space,graph)+'/plan-preview','POST',input,signal,
      {timeoutMillis:previewTimeout}),value=>{
      exactFields(value,['graphId','saveId','revision','inputFingerprint','analysis'],['scenario']);
      if(value.graphId!==graph||value.saveId!==input.saveId||value.revision!==input.expectedRevision||!digest.test(value.inputFingerprint))
        throw new Error('RESPONSE_INVALID');
      parseAnalysis(value.analysis);return checkScenarioPreview(graph,input,value);
    });
  }
  receipt(work,id,expected=null){
    return this.client.checked(work,value=>{
      exactFields(value,['operationId','saveId','graphId','expectedRevision','phase','reason','waitingCode','resultRevision','analysisState']);
      identity(value.operationId);identity(value.graphId);const base=revision(value.expectedRevision);
      if(value.saveId!==id||(expected&&(value.graphId!==expected.graphId||value.expectedRevision!==expected.revision||
          (expected.operationId&&value.operationId!==expected.operationId)))||
          !['PREPARING','ABORTING','ABORTED','COMMITTED'].includes(value.phase)||!statusNames.includes(value.analysisState))
        throw new Error('RESPONSE_INVALID');
      if(value.phase==='COMMITTED' ? revision(value.resultRevision)!==base+1n : value.resultRevision!==null)
        throw new Error('RESPONSE_INVALID');
      nullableIdentity(value.reason);nullableIdentity(value.waitingCode);
      return value;
    });
  }
  save(graph,input,operationId=null){
    return this.receipt(this.client.call(graphPath(this.space,graph)+'/saves','POST',input,undefined,
      {timeoutMillis:saveTimeout,acceptConflict:true}),input.saveId,{graphId:graph,revision:input.expectedRevision,operationId});
  }
  querySave(id,expected=null){return this.receipt(this.client.call(requestPath(this.space,'save',id)),id,expected);}
  advanceSave(id,expected,action){
    if(!['resume','cancel'].includes(action))throw new Error('INVALID_GRAPH_ACTION');
    return this.receipt(this.client.call(requestPath(this.space,'save',id)+'/'+action,'POST',null,undefined,
      {timeoutMillis:advanceSaveTimeout,acceptConflict:true}),id,expected);
  }
}
