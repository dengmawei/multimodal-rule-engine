import {createApp,h,ref} from 'vue';
import RuleViews from '../../../src/shared/RuleViews.vue';
import IsolatedTrial from '../../../src/preview/IsolatedTrial.vue';
import {WorkbenchApi} from '../../../src/api/workbench-api.js';
import {openSavedTrial} from '../../../src/preview/saved-trial.js';
import {createTrialSession} from '../../../src/preview/trial-session.js';
import '../../../src/style.css';

// FE19 和图预览投影接入前的独立宿主。字段和上下游取自本轮受控三节点图。
window.startTrial=async(bearer,approved)=>{
  const owner=new AbortController();
  const client=new WorkbenchApi({origin:location.origin,bearer,scope:owner.signal});
  const alarm=approved.unit==='event';
  const material={...approved,inputs:(alarm?['U01']:['P101','P102']).map(id=>({
    businessPointId:id,deviceId:id,fieldPath:alarm?'/meanTemperature':'/value',type:'DECIMAL',unit:'℃',
    from:{nodeId:'n0',portId:'out'},to:{nodeId:'n1',portId:'in'}
  })),output:{nodeId:'n1',portId:'out'},downstream:[{nodeId:'n2',portId:'in'}]};
  const base={space:'plant',graphId:'g',revision:'1',localRevision:7};
  const context={base,authorized:true,saved:true};
  const service=await openSavedTrial({client,context,material,signal:owner.signal});
  const denied=ref(false),tab=ref('trial');
  const session=createTrialSession({service,signal:owner.signal,onDenied:()=>{
    owner.abort();
    denied.value=true;
  }});
  session.update(context);
  if(!session.replace(material.steps))throw Error('unavailable sample');
  const binding=material.plan.graph;
  createApp({render:()=>denied.value?h('p',{role:'alert'},'授权已撤回'):
    h(RuleViews,{binding,modelValue:tab.value,'onUpdate:modelValue':v=>tab.value=v},{
      trial:()=>h(IsolatedTrial,{session})
    })
  }).mount('#app');
  window.addEventListener('pagehide',()=>owner.abort(),{once:true});
  delete window.startTrial;
};
