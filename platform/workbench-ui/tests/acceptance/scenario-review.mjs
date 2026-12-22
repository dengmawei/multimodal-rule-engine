import {createServer} from 'vite';
import {pathToFileURL} from 'node:url';

// 本机 F2 样本只在内存模拟目录、回执和草稿，不能访问真实上游。
export const token='local-scenario-review-'.repeat(2);
export const spaceId='plant-a', templateId='pump.temperature.mean';
export function sample(options={}){
  return {phase:'ACTIVE',write:true,status:200,posts:[],queries:[],graphs:new Map(),...options};
}

function definition(revision){
  return {revision,inputs:[
    {id:'driveTemperature',label:'驱动端温度',type:'FLOAT64 · ℃',requirement:'每台泵提供一个温度测点'},
    {id:'pumpGroup',label:'泵组成员',type:'集合',requirement:'按机组关联，成员到齐后计算'}
  ],parameters:[
    {id:'validForMillis',label:'读数有效期',type:'INT64',defaultValue:revision==='1'?'15 000 ms':'30 000 ms',constraint:'取值范围 1 000 至 60 000 ms'}
  ],outputs:[
    {id:'meanC',label:'机组均温',type:'FLOAT64 · ℃',description:'每台泵等权，逐次输出均值'}
  ]};
}

const nodes=['测点输入','成员关联','集合均值'].map((operatorType,i)=>({
  nodeId:'n'+i,packageDigest:'sha256:'+String(i+1).repeat(64),catalogGeneration:'2',operatorType,configJson:'{}'
}));
function instance(graphId,input){
  const {title,templateRevision}=input;
  const graph=structuredClone(nodes);
  graph[1].configJson=JSON.stringify({validForMillis:templateRevision==='1'?15000:30000});
  const edges=[0,1].map(i=>({edgeId:'line'+i,from:{nodeId:'n'+i,portId:'out'},to:{nodeId:'n'+(i+1),portId:'in'}}));
  const analysis={status:'PARTIAL',diagnostics:[],nodes:graph.map((node,i)=>({...node,validationAttempt:'sample',
    normalizedConfigJson:node.configJson,ports:[...(i?[{direction:'INPUT',portId:'in'}]:[]),{direction:'OUTPUT',portId:'out'}]}))};
  return {graphId,revision:'0',title,templateSource:{templateId,templateRevision},analysis,
    graphJson:JSON.stringify({nodes:graph,edges}),editorStateJson:'{}'};
}

async function readBody(req){
  const chunks=[];
  for await(const chunk of req)chunks.push(chunk);
  return JSON.parse(Buffer.concat(chunks));
}

export async function startReview(state){
  async function fixture(req,res,next){
    const path=req.url.split('?')[0];
    function send(json,status=200){
      res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});
      res.end(JSON.stringify(json));
    }
    if(path==='/workbench-runtime.json')return send({pluginOrigin:'http://localhost:59999'});
    if(!path.startsWith('/api/'))return next();
    if(req.headers.authorization!=='Bearer '+token||!path.includes('/spaces/'+spaceId+'/'))
      return send({code:'FORBIDDEN'},403);
    if(path.endsWith('/operator-access'))return send({spaceId,actorId:'inspector',upload:false,manage:false,graphWrite:state.write});
    if(path.endsWith('/catalog'))return send({items:nodes.map(n=>({
      operationId:n.nodeId,packageId:n.nodeId,packageVersion:'1.0',packageDigest:n.packageDigest,operatorType:n.operatorType,
      displayName:n.operatorType,catalogGeneration:'2',state:'AVAILABLE'
    })),nextAfter:null});
    if(path.endsWith('/graph-directory'))return send({items:[...state.graphs.values()].map(({graphId,title,revision})=>
      ({graphId,title,revision,analysisState:'PARTIAL'})),nextAfter:null});
    const base='/api/workbench/spaces/'+spaceId;
    if(path===base+'/scenario-templates'){
      if(state.status!==200)return send({code:state.status===403?'FORBIDDEN':'UNAVAILABLE'},state.status);
      const item={templateId,name:'泵组驱动端均温',state:state.phase,currentRevision:'2',revisions:[definition('2'),definition('1')]};
      return send({spaceId,items:[item,{...item,name:'泵组驱动端均温',templateId:'pump.temperature.legacy',state:'DISABLED'}]});
    }
    if(path===base+'/scenario-drafts'){
      if(req.method!=='POST')return send({code:'INVALID_METHOD'},405);
      const body=await readBody(req);
      state.posts.push(body);
      if(body.templateId!==templateId||!['1','2'].includes(body.templateRevision))
        return send({code:'TEMPLATE_REVISION_NOT_FOUND'},404);
      if(state.phase==='DISABLED')return send({code:'TEMPLATE_DISABLED'},409);
      if(!state.write||state.forbidden)return send({code:'GRAPH_WRITE_FORBIDDEN'},403);
      const graphId='draft-'+state.posts.length;
      const draft=instance(graphId,body);
      if(body.copyFrom){
        const original=state.graphs.get(body.copyFrom.graphId);
        if(original?.revision!==body.copyFrom.revision||original.templateSource.templateRevision!==body.templateRevision)
          return send({code:'GRAPH_REVISION_CONFLICT'},409);
        draft.graphJson=original.graphJson;
        draft.editorStateJson=original.editorStateJson;
      }
      state.graphs.set(graphId,draft);
      state.receipt={spaceId,requestId:body.requestId,templateId,templateRevision:body.templateRevision,
        copyFrom:body.copyFrom??null,graphId,resultRevision:'0'};
      return state.lost?send({code:'RESULT_UNKNOWN'},504):send(state.receipt);
    }
    if(path.startsWith(base+'/scenario-draft-requests/')){
      state.queries.push(path.split('/').at(-1));
      if(state.queries.at(-1)!==state.receipt?.requestId)return send({code:'NOT_FOUND'},404);
      return send(state.mismatch?{...state.receipt,templateRevision:'2'}:state.receipt);
    }
    if(path.startsWith(base+'/graphs/')){
      const graphId=path.split('/')[6];
      const draft=state.graphs.get(graphId);
      if(draft&&path.endsWith('/saves')&&state.write){
        const {title,graphJson,editorStateJson,saveId,expectedRevision}=await readBody(req);
        if(expectedRevision!==draft.revision)return send({code:'GRAPH_REVISION_CONFLICT'},409);
        const resultRevision=String(Number(expectedRevision)+1);
        Object.assign(draft,{title,graphJson,editorStateJson,revision:resultRevision});
        return send({graphId,saveId,expectedRevision,resultRevision,operationId:'save',phase:'COMMITTED',
          analysisState:'PARTIAL',reason:null,waitingCode:null});
      }
      if(path.split('/').length!==7)return send({code:'NOT_FOUND'},404);
      if(draft)return send(state.wrongSource?{...draft,templateSource:{templateId,templateRevision:'2'}}:draft);
    }
    return send({code:'NOT_FOUND'},404);
  }

  const server=await createServer({base:'/factory/',server:{host:'127.0.0.1',port:0,hmr:false},
    plugins:[{name:'scenario-review',configureServer(vite){
      vite.middlewares.use('/factory',(req,res,next)=>fixture(req,res,next).catch(next));
    }}]});
  await server.listen();
  const origin='http://127.0.0.1:'+server.httpServer.address().port+'/factory/';
  return {server,origin};
}

if(import.meta.url===pathToFileURL(process.argv[1]).href){
  const {origin}=await startReview(sample());
  console.log('内存样本',origin+'?space='+spaceId+'&view=scenarios&scenario='+templateId+'&templateRevision=1');
  console.log('仅用于本地样本的模拟凭据',token);
}
