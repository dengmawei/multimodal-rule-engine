import {createServer} from 'vite';
import {pathToFileURL} from 'node:url';
import {windowFixture} from '../fixtures/window-panel.mjs';

export async function startPanel(port=0){
  const server=await createServer({cacheDir:'node_modules/.vite-window-panel',
    server:{host:'127.0.0.1',port,strictPort:true,hmr:false},
    plugins:[{name:'window-panel',transformIndexHtml:{order:'pre',handler:html=>
      html.replace('/src/main.js','/tests/fixtures/window-panel.js')
        .replace('<body>','<body><p style="text-align:center">离线组件评审 · 固定草稿与计划响应 · 仅内存应用</p>')
        .replace('</head>','<style>#app{max-width:1030px;padding:18px;margin:auto}</style></head>')},
      configureServer(vite){
        vite.middlewares.use('/fixture.json',(_,res)=>{
          res.setHeader('Content-Type','application/json');
          res.end(JSON.stringify(windowFixture()));
        });
      }}]});
  await server.listen();
  return {server,origin:'http://127.0.0.1:'+server.httpServer.address().port+'/'};
}
if(import.meta.url===pathToFileURL(process.argv[1]).href){
  const {origin}=await startPanel(5331);
  console.log('窗口组件演算',origin);
}
