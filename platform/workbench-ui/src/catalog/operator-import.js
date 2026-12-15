import {identity} from '../preview/wire-values.js';

// 一份文件对应两项独立责任。网络超时后查询原操作，上传接纳身份丢失时仅重放原幂等请求。
export class OperatorImport {
  constructor(api,space,actor){
    this.api=api;
    this.space=identity(space);
    this.actor=identity(actor);
    this.requestId=crypto.randomUUID();
    this.installId=crypto.randomUUID();
    this.phase='SELECT';
  }
  async select(file){
    if(!file||!file.size||file.size>64*1024*1024||!file.name.toLowerCase().endsWith('.zip'))throw new Error('请选择不超过 64 MiB 的非空 ZIP 算子包。');
    const bytes=await crypto.subtle.digest('SHA-256',await file.arrayBuffer());
    this.file=file;
    this.digest='sha256:'+Array.from(new Uint8Array(bytes),v=>v.toString(16).padStart(2,'0')).join('');
    this.phase='READY';
  }
  async upload(){
    if(!this.operation){
      this.phase='REQUEST';
      const receipt=await this.api.call('/api/t02/uploads','POST',{
        identity:{spaceId:this.space,actorId:this.actor,action:'PACKAGE_UPLOAD',requestId:this.requestId},
        expectedDigest:this.digest,expectedSize:String(this.file.size)
      });
      if(receipt.spaceId!==this.space)throw new Error('RESPONSE_INVALID');
      this.uploadId=identity(receipt.uploadId);
      this.operation=identity(receipt.operationId);
    }
    this.phase='CONTENT';
    this.accept(await this.api.call(this.path+'/content','PUT',this.file,undefined,{timeoutMillis:90000}));
  }
  get path(){return '/api/t02/spaces/'+this.space+'/operations/'+this.operation;}
  accept(result){
    if(result.spaceId!==this.space||result.operationId!==this.operation||result.uploadId!==this.uploadId)throw new Error('RESPONSE_INVALID');
    if(result.status==='SUCCEEDED'){
      if(result.packageDigest!==this.digest)throw new Error('RESPONSE_INVALID');
      this.phase='UPLOADED';
    }else if(result.status==='FAILED')this.phase='FAILED';
    else if(result.status==='ACCEPTED')this.phase='RETRY_CONTENT';
    else if(result.status==='RUNNING')this.phase='CHECK_STORAGE';
    else throw new Error('RESPONSE_INVALID');
    this.detail=result.diagnostics?.[0]?.code;
  }
  installed(result){
    if(result.spaceId!==this.space||result.packageDigest!==this.digest)throw new Error('RESPONSE_INVALID');
    if(this.installOperation&&result.operationId!==this.installOperation)throw new Error('RESPONSE_INVALID');
    this.installOperation=identity(result.operationId);
    this.detail=result.diagnostics?.[0]?.code;
    this.phase=result.packageState==='AVAILABLE'?'AVAILABLE':
      ['VALIDATING','UPLOADED'].includes(result.packageState)?'INSTALLING':'FAILED';
  }
  async install(){
    this.phase='INSTALLING';
    try{
      this.installed(await this.api.call('/api/t05/spaces/'+this.space+'/installations','POST',{
        requestId:this.installId,sourceOperationId:this.operation,packageDigest:this.digest
      }));
    }catch(e){
      if(e.status>=400&&e.status<500)this.phase='UPLOADED';
      throw e;
    }
  }
  async query(){
    if(this.phase==='INSTALLING'){
      this.installed(await this.api.call('/api/t05/spaces/'+this.space+'/requests/'+this.installId));
    }else this.accept(await this.api.call(this.path));
  }
  async reconcile(){
    if(this.phase!=='CHECK_STORAGE')return;
    this.accept(await this.api.call(this.path+'/reconcile','POST'));
  }
}
