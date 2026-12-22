import {identity,revision,exactFields,canonicalWireValue} from '../preview/wire-values.js';
import {selectionLabels} from '../catalog/package-reference.js';

export class ApiError extends Error {
  constructor(code,status=0) { super(code); this.code=code; this.status=status; }
}
const digest=value=>{if(typeof value!=='string'||!/^sha256:[0-9a-f]{64}$/.test(value)) throw new Error('RESPONSE_INVALID');return value;};
const text=value=>{if(typeof value!=='string'||value.length>4096)throw new Error('RESPONSE_INVALID');return value;};

/** 隔离账户凭据仅在当前页面内存中使用，不进入地址、Cookie 或本地存储。 */
export class WorkbenchApi {
  #bearer;
  constructor({origin,bearer,fetch=globalThis.fetch.bind(globalThis),base='/',scope=undefined,onDenied=undefined}) {
    const url=new URL(origin);
    if(!['http:','https:'].includes(url.protocol)||url.origin!==origin)throw new ApiError('MANAGEMENT_ORIGIN_INVALID');
    if(typeof bearer!=='string'||!/^[A-Za-z0-9_-]{32,256}$/.test(bearer))throw new ApiError('TEST_CREDENTIAL_REQUIRED');
    if(!/^\/(?:[a-zA-Z0-9._~-]+\/)*$/.test(base)||new URL(base,origin).pathname!==base)
      throw new ApiError('MANAGEMENT_BASE_INVALID');
    this.origin=origin; this.#bearer=bearer; this.fetch=fetch;
    this.base=base.slice(0,-1); this.scope=scope; this.onDenied=onDenied;
  }
  async call(path,method='GET',body=null,signal=undefined,{timeoutMillis=15000,acceptConflict=false,parse=JSON.parse}={}) {
    // 切换空间只取消读取。已提交的写入可能已生效，预览创建迟到时仍须按原身份查证和关闭。
    const cleanup=(method==='GET'&&path.includes('/preview-session-requests/'))||
      (method==='POST'&&path.includes('/preview-sessions/')&&path.endsWith('/close'));
    if(this.scope?.aborted&&!cleanup)throw new ApiError('SESSION_ENDED');
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),timeoutMillis);
    const signals=[controller.signal];
    if(signal)signals.push(signal);
    if(this.scope&&method==='GET'&&!cleanup)signals.push(this.scope);
    try {
      const response=await this.fetch(this.origin+this.base+path,{method,headers:{Authorization:`Bearer ${this.#bearer}`,'Content-Type':body instanceof Blob?'application/octet-stream':'application/json','Accept':'application/json'},
        credentials:'omit',redirect:'error',cache:'no-store',signal:AbortSignal.any(signals),...(body===null?{}:{body:body instanceof Blob?body:JSON.stringify(body)})});
      if(!this.scope?.aborted&&(response.status===401||response.status===403))this.onDenied?.(response.status,path);
      const chunks=[];let length=0; const reader=response.body?.getReader();
      // 网关可返回 HTML 或空的 5xx 响应，原请求可能已经由上游接纳。
      const unexpectedPayload=response.status>=500?'RESULT_UNKNOWN':'RESPONSE_INVALID';
      if(!reader)throw new ApiError(unexpectedPayload,response.status);
      try {
        for(;;) { const chunk=await reader.read(); if(chunk.done)break; length+=chunk.value.length;
          if(length>1048576)throw new ApiError('RESPONSE_LIMIT'); chunks.push(chunk.value); }
      } finally { await reader.cancel().catch(()=>{}); reader.releaseLock(); }
      const bytes=new Uint8Array(length);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
      let value;try {value=parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes));}catch {throw new ApiError(unexpectedPayload,response.status);}
      if(!response.ok&&!(acceptConflict&&response.status===409&&value?.phase==='ABORTED'))
        throw new ApiError(typeof value?.code==='string'&&/^[A-Z][A-Z0-9_]{0,63}$/.test(value.code)?value.code:response.status>=500?'RESULT_UNKNOWN':'REQUEST_REJECTED',response.status);
      if(this.scope?.aborted&&method==='GET'&&!cleanup)throw new ApiError('SESSION_ENDED');
      return value;
    } catch(error) { if(error instanceof ApiError)throw error; throw new ApiError('RESULT_UNKNOWN'); }
    finally {clearTimeout(timer);}
  }
  async checked(work,check) {const value=await work;try{return check(value);}catch{throw new ApiError('RESPONSE_INVALID');}}
  catalog(space,after=null) {
    identity(space);if(after!==null)identity(after);
    return this.checked(this.call(`/api/t05/spaces/${space}/catalog?limit=20${after===null?'':`&after=${encodeURIComponent(after)}`}`),value=>{
      exactFields(value,['items','nextAfter']);if(!Array.isArray(value.items)||value.items.length>20)throw new Error();
      if(value.nextAfter!==null)identity(value.nextAfter);
      for(const item of value.items) {
        exactFields(item,['operationId','packageDigest','state','catalogGeneration','packageId','packageVersion','operatorType'],['displayName','selection']);
        if(item.selection!=null&&(typeof item.selection!=='string'||!Object.hasOwn(selectionLabels,item.selection)))throw new Error();
        identity(item.operationId);digest(item.packageDigest);revision(item.catalogGeneration);
        // 曾发布的包在重验期间仍可出现在目录；仅 AVAILABLE 能建立新的预览会话。
        if(!['AVAILABLE','DISABLED','UPLOADED','VALIDATING','REJECTED','REMOVING','REMOVED'].includes(item.state))throw new Error();
        for(const key of ['packageId','packageVersion','operatorType'])if(!text(item[key]).trim())throw new Error();
        if(item.displayName!=null)text(item.displayName);
      }return value;
    });
  }
  catalogSelection(space,item) {
    identity(space);identity(item.operationId);digest(item.packageDigest);
    return this.checked(this.call(`/api/t05/spaces/${space}/installations/${item.operationId}`),value=>{
      if(value.spaceId!==space||value.operationId!==item.operationId||value.packageDigest!==item.packageDigest||
          !['AVAILABLE','DISABLED','UPLOADED','VALIDATING','REJECTED','REMOVING','REMOVED'].includes(value.packageState))throw new Error();
      revision(value.catalogGeneration);
      if(BigInt(value.catalogGeneration)<BigInt(item.catalogGeneration))throw new Error();
      return {...item,state:value.packageState,catalogGeneration:value.catalogGeneration};
    });
  }
  access(space) {
    return this.checked(this.call(`/api/t05/spaces/${identity(space)}/operator-access`),value=>{
      exactFields(value,['spaceId','actorId','upload','manage','graphWrite']);
      identity(value.actorId);
      if(value.spaceId!==space||[value.upload,value.manage,value.graphWrite].some(x=>typeof x!=='boolean'))throw new Error();
      return value;
    });
  }
  configurationSchema(session) {
    const path=`/api/workbench/spaces/${identity(session.spaceId)}/preview-sessions/${identity(session.sessionId)}`;
    return this.checked(this.call(path+'/configuration-schema'),value=>{
      exactFields(value,['sessionId','pageInstanceId','packageDigest','schemaJson']);
      for(const key of ['sessionId','pageInstanceId','packageDigest'])if(value[key]!==session[key])throw new Error();
      if(typeof value.schemaJson!=='string'||value.schemaJson.length>32768)throw new Error();
      return value.schemaJson;
    });
  }
  descriptor(space,packageDigest) {
    identity(space);digest(packageDigest);
    return this.checked(this.call(`/api/t05/spaces/${space}/catalog/${packageDigest}/descriptor`),value=>{
      if(value.packageFormatVersion!=='1.1-candidate'||value.compatibility?.frontendBridgeMajor!==1||value.frontend?.mode!=='iframe')throw new Error();
      text(value.operatorType);text(value.packageId);text(value.packageVersion);text(value.frontend.entry);
      const entry=value.frontend.entry;
      if(!entry.startsWith('frontend/')||/[\\:%?#]/.test(entry)||entry.split('/').some(part=>!part||part==='.'||part==='..'))throw new Error();
      if(!Array.isArray(value.frontend.requestedCapabilities)||value.frontend.requestedCapabilities.length>32)throw new Error();
      value.frontend.requestedCapabilities.forEach(identity);return value;
    });
  }
  session(work,space,expected={}) {
    return this.checked(work,value=>{
      exactFields(value,['sessionId','requestId','spaceId','pageInstanceId','nodeId','packageDigest','catalogGeneration','deadlineMillis','sessionRevision',
        'phase','readOnly','contextKind','persistedGraphRevision','resourceAccess'],['resourceBase','pendingCode','closeReason']);
      for(const key of ['sessionId','requestId','spaceId','pageInstanceId','nodeId'])identity(value[key]);
      digest(value.packageDigest);for(const key of ['catalogGeneration','deadlineMillis','sessionRevision'])revision(value[key]);
      if(value.spaceId!==space||Object.entries(expected).some(([key,field])=>value[key]!==field)||value.contextKind!=='PACKAGE_PREVIEW'
          ||value.persistedGraphRevision!==null||typeof value.readOnly!=='boolean'
          ||!['PREPARING','ACTIVE','CLOSING','CLOSED'].includes(value.phase)||!['READY','UNKNOWN','CLOSING','CLOSED'].includes(value.resourceAccess))throw new Error();
      if(value.resourceAccess==='READY') {if(value.phase!=='ACTIVE'||typeof value.resourceBase!=='string')throw new Error();}
      else if(value.resourceBase!=null)throw new Error();
      return value;
    });
  }
  createSession(space,body) {
    identity(space);identity(body.requestId);digest(body.packageDigest);revision(body.expectedGeneration);
    return this.session(this.call(`/api/workbench/spaces/${space}/preview-sessions`,'POST',body),space,
      {requestId:body.requestId,packageDigest:body.packageDigest,catalogGeneration:body.expectedGeneration});
  }
  queryRequest(space,requestId) {identity(space);identity(requestId);return this.session(this.call(`/api/workbench/spaces/${space}/preview-session-requests/${requestId}`),space,{requestId});}
  querySession(space,sessionId) {identity(space);identity(sessionId);return this.session(this.call(`/api/workbench/spaces/${space}/preview-sessions/${sessionId}`),space,{sessionId});}
  prepareSession(space,sessionId) {identity(space);identity(sessionId);return this.session(this.call(`/api/workbench/spaces/${space}/preview-sessions/${sessionId}/prepare`,'POST'),space,{sessionId});}
  closeSession(space,sessionId) {identity(space);identity(sessionId);return this.session(this.call(`/api/workbench/spaces/${space}/preview-sessions/${sessionId}/close`,'POST'),space,{sessionId});}
  validateConfiguration(session,snapshot,{requestId,signal=undefined}) {
    for(const key of ['spaceId','sessionId','pageInstanceId','nodeId'])identity(session[key]);identity(requestId);digest(session.packageDigest);
    revision(snapshot.editRevision);revision(snapshot.contextRevision);
    const body={requestId,pageInstanceId:session.pageInstanceId,nodeId:session.nodeId,packageDigest:session.packageDigest,
      editRevision:snapshot.editRevision,contextRevision:snapshot.contextRevision,configJson:canonicalWireValue(snapshot.config)};
    return this.checked(this.call(`/api/workbench/spaces/${session.spaceId}/preview-sessions/${session.sessionId}/configuration-checks`,'POST',body,signal),value=>{
      exactFields(value,['requestId','sessionId','pageInstanceId','nodeId','packageDigest','editRevision','contextRevision','configDigest','profile','status','keyword','instancePointer','schemaPointer']);
      for(const [key,expected] of Object.entries(body))if(key!=='configJson'&&value[key]!==expected)throw new Error();
      if(value.sessionId!==session.sessionId||value.profile!=='wp01-preview-schema-1'||!['VALID','INVALID'].includes(value.status))throw new Error();
      digest(value.configDigest);for(const key of ['keyword','instancePointer','schemaPointer'])text(value[key]);
      if(value.status==='VALID'&&(value.keyword||value.instancePointer||value.schemaPointer))throw new Error();
      if(value.status==='INVALID'&&!/^[A-Za-z][A-Za-z0-9]{0,63}$/.test(value.keyword))throw new Error();
      return value;
    });
  }
}
