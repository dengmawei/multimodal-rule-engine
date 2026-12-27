import {pathToFileURL} from 'node:url';
import {createServer} from 'vite';
import {index,message} from '../fixtures/window-sources.mjs';

// 独立入口只在回环地址提供固定响应。未命中路径返回错误，整个评审服务拒绝写请求。
export async function startReview(port=0){
  const home=message(index.pages.home);
  const {graph:{spaceId,graphId,graphRevision},runId,eventId,startMillis}=home.data.context;
  const control='/api/control/spaces/'+spaceId+'/runs';
  const {targetId,bindingRevision,effectId,attemptId}=message(index.delivery.lookup).data;
  const attemptPath=`${control}/${runId}/targets/${targetId}/bindings/${bindingRevision}/effects/${effectId}/attempts/${attemptId}`;
  const eventPath=`${control}/${runId}/events/${eventId}/windows/${startMillis}/COMPLETE`;
  const draftPath=`/api/workbench/spaces/${spaceId}/graphs/${graphId}/revisions/${graphRevision}`;
  const responses=new Map([
    [control+'/alerts',home],
    [draftPath,message(index.pages.window)],
    [eventPath,message(index.pages.diagnostic)],
    [attemptPath,message(index.delivery.after)],
    ['/review-history.json',index.trialEvidence.outputs.map(message)]
  ]);
  let sequence=0;
  const requests=[];
  function fixture(req,res,next){
    const path=req.url.split('?')[0];
    function send(data,status=200){
      res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});
      res.end(JSON.stringify(data));
    }
    if(path==='/workbench-runtime.json')return send({pluginOrigin:'http://localhost:59999'});
    if(!path.startsWith('/api/')&&path!=='/review-history.json')return next();
    requests.push({method:req.method,path:req.url});
    if(req.method!=='GET')return send({code:'READ_ONLY'},405);
    if(path.startsWith('/api/')&&req.headers.authorization!=='Bearer '+'R'.repeat(40))
      return send({code:'UNAUTHENTICATED'},401);
    if(path.endsWith('/operator-access'))return send({spaceId:path.split('/')[4],
      actorId:'offline-review',graphWrite:false,upload:false,manage:false});
    if(path===control)return send({spaceId,sequence:String(++sequence),observedAt:new Date().toISOString(),fresh:true,items:[]});
    if(path.endsWith('/catalog')||path.endsWith('/graph-directory'))return send({items:[],nextAfter:null});
    if(responses.has(req.url))return send(responses.get(req.url));
    return send({code:'NOT_FOUND'},404);
  }
  const server=await createServer({cacheDir:'node_modules/.vite-window-review',
    server:{host:'127.0.0.1',port,strictPort:true,hmr:false},
    plugins:[{name:'window-review',configureServer(vite){vite.middlewares.use(fixture);},
      transformIndexHtml:{order:'pre',handler:html=>html.replace('/src/main.js','/tests/fixtures/window-review.js')}}]});
  await server.listen();
  const origin='http://127.0.0.1:'+server.httpServer.address().port+'/';
  return {server,origin,requests,responses,attemptPath,eventPath,draftPath,control};
}
if(import.meta.url===pathToFileURL(process.argv[1]).href){
  const {origin}=await startReview(Number(process.env.WINDOW_REVIEW_PORT||5317));
  console.log('离线评审',origin,origin+'#window',origin+'#diagnostic');
}
