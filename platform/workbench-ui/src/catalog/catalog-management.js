import {identity,revision} from '../preview/wire-values.js';
import {versionActions} from './package-reference.js';
const kinds=['disable','revalidate','remove'];
const digest=value=>{if(typeof value!=='string'||!/^sha256:[0-9a-f]{64}$/.test(value))throw new Error('RESPONSE_INVALID');return value;};
const queryPart={disable:'action-requests',revalidate:'revalidation-requests',remove:'removal-requests'};
/** 页面只跟踪请求；目录代次、操作状态及释放事实始终由服务端裁决。 */
export class CatalogManagement {
  constructor(api,space,requestId=()=>crypto.randomUUID()){identity(space);this.api=api;this.space=space;this.requestId=requestId;this.current=null;}
  base(kind){return `/api/${kind==='revalidate'?'t05':'t08'}/spaces/${this.space}`;}
  async decide(action,item,reason,actor,attempt){
    if(this.current&&['SUBMITTING','UNKNOWN','QUERYING'].includes(this.current.phase))throw new Error('QUERY_ORIGINAL_FIRST');
    if(!versionActions(item).includes(action)||!reason.trim()||reason.length>512)throw new Error('INVALID_ACTION');
    identity(actor);identity(attempt);digest(item.packageDigest);revision(item.catalogGeneration);
    const requestId=identity(this.requestId());
    const body={requestId,expectedGeneration:item.catalogGeneration,reason};
    this.current={kind:'version',action,requestId,item:{...item},body,actor,attempt,phase:'SUBMITTING',receipt:null,error:null};
    await this.sendDecision(this.current,false);
  }
  async retryDecision(){
    const row=this.current;
    if(row?.kind!=='version'||row.phase!=='UNKNOWN')throw new Error('INVALID_ACTION');
    // 版本接口按主体和原请求去重，未提供按 ID 查询。仅明确重试时重放原意图，拒绝也不能否定首次提交。
    row.phase='SUBMITTING';
    await this.sendDecision(row,true);
  }
  async sendDecision(row,retry){
    const path=this.base(row.kind)+'/catalog/'+row.item.packageDigest+'/versions/'+row.action;
    await this.perform(row,()=>this.api.call(path,'POST',row.body),retry);
  }
  async submit(kind,item,reason,previousAttemptId=null){
    if(this.current&&['SUBMITTING','UNKNOWN','QUERYING'].includes(this.current.phase))throw new Error('QUERY_ORIGINAL_FIRST');
    if(!kinds.includes(kind)||!reason.trim()||reason.length>512)throw new Error('REASON_REQUIRED');
    identity(item.operationId);digest(item.packageDigest);revision(item.catalogGeneration);
    if(kind==='revalidate')identity(previousAttemptId);
    const requestId=this.requestId();identity(requestId);
    this.current={kind,requestId,item:{...item},previousAttemptId,phase:'SUBMITTING',receipt:null,error:null};
    const body={requestId,expectedGeneration:item.catalogGeneration,reason,...(kind==='revalidate'?{previousAttemptId}:{})};
    const path=kind==='revalidate'?`/installations/${item.operationId}/revalidate`:`/catalog/${item.packageDigest}/${kind}`;
    await this.perform(this.current,()=>this.api.call(this.base(kind)+path,'POST',body));
  }
  async restore(kind,requestId){
    if(!kinds.includes(kind))throw new Error('INVALID_ACTION');identity(requestId);
    if(this.current&&['SUBMITTING','QUERYING'].includes(this.current.phase))throw new Error('QUERY_ORIGINAL_FIRST');
    // 手工查询也不能抹去未知写入的固定代次、摘要与 attempt；同一请求继续按原绑定核验。
    if(this.current?.phase==='UNKNOWN'){
      if(this.current.kind!==kind||this.current.requestId!==requestId)throw new Error('QUERY_ORIGINAL_FIRST');
      await this.query();return;
    }
    if(this.current?.kind===kind&&this.current?.requestId===requestId){await this.query();return;}
    this.current={kind,requestId,item:null,phase:'UNKNOWN',receipt:null,error:null};await this.query();
  }
  async query(){
    const row=this.current;if(!row||['SUBMITTING','QUERYING'].includes(row.phase))return;
    if(row.kind==='version')throw new Error('INVALID_ACTION');
    row.phase='QUERYING';await this.perform(row,()=>this.api.call(`${this.base(row.kind)}/${queryPart[row.kind]}/${row.requestId}`,'GET'),true);
  }
  async perform(row,work,query=false){
    try{const result=await work();this.check(row,result);row.receipt=result;row.phase='CONFIRMED';row.error=null;}
    // 查询拒绝或暂不可见不证明此前写入没有提交；仍保留原请求，不能换 ID 重发。
    catch(error){row.error=error.code??'RESPONSE_INVALID';row.phase=!query&&error.status>=400&&error.status<500&&error.status!==408?'REJECTED':'UNKNOWN';}
  }
  check(row,value){
    if(row.kind==='version'){
      // 上架、推荐和限制沿用原代次。线上的 long 如有精度损失，只能标为结果未知。
      const generation=value.catalogGeneration;
      if(typeof generation!=='string'&&!Number.isSafeInteger(generation))throw new Error();
      if(value.requestId!==row.requestId||value.action!==row.action||value.actorId!==row.actor
        ||value.digest!==row.item.packageDigest||value.operatorType!==row.item.operatorType
        ||String(generation)!==row.item.catalogGeneration||value.validationAttemptId!==row.attempt
        ||value.reason!==row.body.reason)throw new Error();
      return;
    }
    identity(value.operationId);identity(value.requestId);revision(value.acceptedGeneration);
    if(value.requestId!==row.requestId)throw new Error();
    if(row.item&&BigInt(value.acceptedGeneration)!==BigInt(row.item.catalogGeneration)+1n)throw new Error();
    // 服务端阶段可推进，但原回执的责任身份与接纳代次不可漂移。
    if(row.receipt)for(const key of ['operationId','requestId','spaceId','packageDigest','catalogOperationId','expectedGeneration','acceptedGeneration','previousAttemptId','action']){
      if(value[key]!==row.receipt[key])throw new Error();
    }
    if(row.kind==='revalidate'){
      identity(value.previousAttemptId);if(value.action!=='REVALIDATION_ACCEPTED'||row.item&&value.operationId!==row.item.operationId)throw new Error();
      if(row.previousAttemptId&&value.previousAttemptId!==row.previousAttemptId)throw new Error();
    }else{
      identity(value.spaceId);digest(value.packageDigest);revision(value.expectedGeneration);
      if(BigInt(value.acceptedGeneration)!==BigInt(value.expectedGeneration)+1n)throw new Error();
      if(value.spaceId!==this.space||row.item&&value.packageDigest!==row.item.packageDigest)throw new Error();
      if(row.item&&value.expectedGeneration!==row.item.catalogGeneration)throw new Error();
      if(row.kind==='disable'&&(value.action!=='DISABLE'||value.status!=='SUCCEEDED'))throw new Error();
      if(row.kind==='remove'){
        identity(value.catalogOperationId);if(row.item&&value.catalogOperationId!==row.item.operationId)throw new Error();
        if(!['DRAINING','DELETING','REMOVED'].includes(value.status))throw new Error();
      }
    }
  }
  async resources(operation){identity(operation);const value=await this.api.call(`/api/t05/spaces/${this.space}/installations/${operation}/resources`);
    if(value.operationId!==operation||typeof value.resourcesReleased!=='boolean')throw new Error('RESPONSE_INVALID');
    revision(value.catalogGeneration);if(value.attemptId!==null)identity(value.attemptId);return value;}
  async history(operation,after=null){identity(operation);if(after!==null)identity(after);
    const value=await this.api.call(`/api/t05/spaces/${this.space}/installations/${operation}/attempts?limit=20${after===null?'':`&after=${encodeURIComponent(after)}`}`);
    if(!Array.isArray(value.items)||value.items.length>20)throw new Error('RESPONSE_INVALID');
    if(value.nextAfter!==null)identity(value.nextAfter);for(const row of value.items){identity(row.attemptId);if(typeof row.resourcesReleased!=='boolean')throw new Error('RESPONSE_INVALID');}return value;}
  report(operation,attempt){identity(operation);identity(attempt);return this.api.call(`/api/t05/spaces/${this.space}/installations/${operation}/attempts/${attempt}/report`);}
}
