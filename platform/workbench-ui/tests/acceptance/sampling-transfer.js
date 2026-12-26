export async function mount(row){
    const {createApp,h}=await import('vue');
    const {workspaceKey}=await import('/src/shell/workspace.js');
    const {RunApi,checkTransfer}=await import('/src/run/diagnostics.js');
    const {default:controls}=await import('/src/run/RunControls.vue');
    checkTransfer(row);
    const client={base:'local',call:async (path,method,body)=>{
      const result=await fetch(path,{method,headers:{'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined});
      return result.json();
    }};
    const monitor={api:new RunApi(client,'plant'),phase:'LIVE',resume(){}};
    const app=createApp({render:()=>h(controls,{row,monitor})});
    app.provide(workspaceKey,{space:'plant',signal:new AbortController().signal,client,access:{actorId:'operator'}});
    app.mount('main');
}
