// 仅在联验浏览器中挂载实际输出组件。
export async function mount(targets,scopeRevision) {
    const {createApp,h,reactive,ref}=await import('vue');
    const {default:Panel}=await import('/src/graph/outputs/OutputPanel.vue');
    const selected=ref('point');
    const calc={nodeId:'calc',operatorType:'field.arithmetic',catalogGeneration:'1'};
    const nodes=targets.map(({id})=>({nodeId:id,operatorType:'gewu.result.publish',configJson:'{}'}));
    const edges=nodes.map(({nodeId})=>({from:{nodeId:'calc',portId:'row'},to:{nodeId,portId:'result'}}));
    const fields=['dp','mid'].map(path=>({path,type:'FLOAT64',unit:'MPa'}));
    const context=reactive({graph:{nodes:[calc,...nodes],edges},graphId:'pressure',spaceId:'plant',
      revision:'1',objectId:'G1',ruleVersion:'V1',intents:{},
      analysis:{nodes:[{...calc,ports:[{direction:'OUTPUT',portId:'row',fields,guidance:{kinds:['ROW']}}]}]},
      targets:targets.map(t=>({...t,label:t.id,authorized:true,...(t.pointScope&&{
        scopeRevision,candidates:t.pointScope.members.map(m=>({...m,status:'MISSING',canCreate:true,compatible:true}))
      })}))});
    createApp({render:()=>h(Panel,{context,selected:selected.value,writable:true,onSelect:id=>selected.value=id,
      onChange:patch=>{
        const id=patch.binding.nodeId;
        context.graph.nodes.find(n=>n.nodeId===id).configJson=patch.configJson;
        if(patch.intent)context.intents[id]=patch.intent;
      }})}).mount('main');
    window.draft=()=>({outputs:nodes.map(n=>JSON.parse(n.configJson)),intent:context.intents.point});
}
