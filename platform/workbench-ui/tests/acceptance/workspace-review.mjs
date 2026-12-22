import {createServer} from 'vite';
import {readFile} from 'node:fs/promises';
import {pathToFileURL} from 'node:url';
import {projection} from '../run-fixture.mjs';

// 只读回环样本，仅供 Vue 实机评审。没有上游地址，写入请求一律拒绝。
const snapshot=JSON.parse(await readFile(new URL(
  '../../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json',import.meta.url),'utf8'));
const {spaceId}=snapshot.ref;
const point={...snapshot.template,name:'驱动端温度',type:'FLOAT64'};
const assets=[...snapshot.members,'P103'].map((assetId,index)=>({
  assetId,templateId:'pump',name:'循环泵 '+(index+1),revision:'1',
  points:[{...point,businessPointId:'bp'+assetId.slice(1)+'de',
    binding:snapshot.bindings[assetId]?{...snapshot.bindings[assetId],stream:snapshot.stream.ref}:null}]
}));
const directory={spaceId,writable:false,assets,
  templates:[{templateId:'pump',revision:'1',name:'循环泵',points:[point]}],
  groups:[{groupId:'G1',revision:'3',members:assets.map(row=>row.assetId),snapshots:[snapshot.ref]}]};
const target={space:spaceId,view:'ingress',source:snapshot.stream.ref.sourceInstanceId,
  stream:snapshot.stream.ref.streamId,streamRevision:'1',parserRevision:'3',point:'cp1de'};
export const views={directory:target,asset:{space:spaceId,view:'assets',group:'G1'},home:{space:spaceId,view:'home'}};
export const sampleToken='local-review-'.repeat(3);

export async function startReview(){
  let sequence=0;
  function fixture(req,res,next){
    const path=req.url.split('?')[0];
    function send(value,status=200){
      res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});
      res.end(JSON.stringify(value));
    }
    if(path==='/workbench-runtime.json')return send({pluginOrigin:'http://localhost:49999'});
    if(!path.startsWith('/api/'))return next();
    if(req.method!=='GET'||req.headers.authorization!=='Bearer '+sampleToken||!path.includes('/spaces/'+spaceId+'/'))
      return send({code:'FORBIDDEN'},403);
    if(path.endsWith('/operator-access'))return send({spaceId,actorId:'review-sample',graphWrite:false,manage:false,upload:false});
    if(path.endsWith('/acquisition/catalog'))return send({stream:snapshot.stream,nextAfter:null,
      points:[1,2,3].flatMap(i=>['de','nde'].map(code=>({
        deviceId:'D'+i,acquisitionPointId:'cp'+i+code,fieldPath:'properties.'+code
      })))});
    if(path.endsWith('/assets'))return send(directory);
    if(path.endsWith('/groups/G1/comparison'))return send({before:snapshot,groupRevision:'3',
      members:directory.groups[0].members,added:['P103'],removed:[],missing:['P103'],bindingChanges:['P103']});
    if(path.endsWith('/runs')){
      const data=projection(++sequence);
      for(const row of data.items)row.actions=[];
      return send({...data,spaceId});
    }
    return send({code:'NOT_FOUND'},404);
  }
  const server=await createServer({server:{host:'127.0.0.1',hmr:false,port:0},
    plugins:[{name:'workspace-review',configureServer(vite){vite.middlewares.use(fixture);}}]});
  await server.listen();
  const base='http://127.0.0.1:'+server.httpServer.address().port+'/?';
  return {server,url:view=>base+new URLSearchParams(views[view])};
}

if(import.meta.url===pathToFileURL(process.argv[1]).href){
  const {url}=await startReview();
  for(const name of Object.keys(views))console.log(name,url(name));
  console.log('仅用于本地只读样本的模拟凭据',sampleToken);
}
