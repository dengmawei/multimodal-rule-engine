import {defineConfig} from 'vite';
import vue from '@vitejs/plugin-vue';

export default defineConfig({
  base:'./',
  plugins:[vue(),{name:'local-public-runtime',configureServer(server){
    if(!process.env.GEWU_PLUGIN_ORIGIN)return;
    const pluginOrigin=new URL(process.env.GEWU_PLUGIN_ORIGIN).origin;
    server.middlewares.use('/workbench-runtime.json',(_req,res)=>{
      res.setHeader('Content-Type','application/json');res.setHeader('Cache-Control','no-store');res.end(JSON.stringify({pluginOrigin}));
    });
  }}],
  server:{proxy:process.env.GEWU_WORKBENCH_URL?Object.fromEntries(['/api/t02','/api/t05','/api/workbench'].map(path=>[path,{target:process.env.GEWU_WORKBENCH_URL,changeOrigin:false}])):undefined},
  build:{sourcemap:false},
});
