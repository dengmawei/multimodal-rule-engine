<script setup>
import {computed,nextTick,onMounted,onUpdated,ref,shallowRef,toRefs,useId,watch} from 'vue';
import SignalIcon from '../components/SignalIcon.vue';

// 画布只展示调用方提供的图和位置。监控页可按节点身份定位，无需编辑权限或草稿接口。
const props=defineProps({
  graph:{type:Object,required:true},positions:Object,selected:String,zoom:{type:Number,default:1},
  titleOf:Function,issueFor:Function,hasIssue:Function,writable:Boolean,pendingPort:Object
});
const emit=defineEmits(['select','move','drop','cancel']);
const {graph,zoom,writable,pendingPort}=toRefs(props);
const canvas=ref(null),surface=ref(null),moving=shallowRef(null),cursor=shallowRef(null);
const marker=useId();
const nodeWidth=186,nodeHeight=120;
const selection=node=>emit('select',node);
watch(pendingPort,()=>cursor.value=null);
watch([graph,writable],()=>moving.value=null);
function drop(event){
  if(!writable.value)return;
  const rect=canvas.value.getBoundingClientRect();
  emit('drop',event.dataTransfer?.getData('application/x-gewu-package'),
    bounded({x:(event.clientX-rect.left)/zoom.value-24,y:(event.clientY-rect.top)/zoom.value-15}));
}
function locate(id,portId=undefined){
  const node=graph.value.nodes.find(item=>item.nodeId===id);
  if(!node)return false;
  selection(node);
  void nextTick(()=>{
    const card=Array.from(canvas.value?.querySelectorAll('.graph-node')??[])
      .find(element=>element.getAttribute('data-node-id')===id);
    const port=portId&&Array.from(card?.querySelectorAll('[data-port-id]')??[])
      .find(element=>element.getAttribute('data-port-id')===portId);
    (port&&!port.disabled?port:card?.querySelector('button'))?.focus({preventScroll:true});
    (port||card)?.scrollIntoView({block:'nearest',inline:'nearest'});
  });
  return true;
}
function navigate(event,index){
  const last=graph.value.nodes.length-1;
  const next={Home:0,End:last,ArrowRight:index+1,ArrowLeft:index-1}[event.key];
  if(next==null||event.altKey||event.ctrlKey||event.metaKey)return;
  event.preventDefault();
  locate(graph.value.nodes[Math.max(0,Math.min(last,next))].nodeId);
}
defineExpose({locate,defaultPosition,arrange,reset:()=>surface.value?.scrollTo({left:0,top:0})});
function bounded(position){return {x:Math.round(Math.max(12,Math.min(2400,position.x))),
  y:Math.round(Math.max(12,Math.min(2200,position.y)))};}
function positionOf(node,index=graph.value?.nodes.indexOf(node)??0){
  if(moving.value?.nodeId===node.nodeId)return moving.value.position;
  const value=props.positions?.[node.nodeId];
  if(value&&typeof value.x==='number'&&typeof value.y==='number'&&Number.isFinite(value.x)&&Number.isFinite(value.y))return bounded(value);
  return fallback.value[node.nodeId]??{x:30+(index%3)*234,y:38+Math.floor(index/3)*166};
}
const fallback=computed(()=>arrange(graph.value.nodes.map(n=>n.nodeId)));
function defaultPosition(){
  const occupied=graph.value.nodes.map(positionOf);
  const bottoms=occupied.map((point,i)=>point.y+heightOf(graph.value.nodes[i]));
  for(let y=38;y<=Math.max(38,...bottoms)+nodeHeight+46;y+=nodeHeight+46){
    for(const x of [30,264,498]){
      if(!occupied.some((other,i)=>Math.abs(other.x-x)<nodeWidth+8&&other.y<y+nodeHeight+8&&bottoms[i]+8>y))
        return {x,y};
    }
  }
  return {x:30,y:Math.max(...bottoms)+46};
}
const size=computed(()=>{
  const positions=graph.value?.nodes.map(positionOf)??[];
  return {width:Math.max(320,...positions.map(point=>point.x+nodeWidth+30))+'px',
    zoom:zoom.value,height:Math.max(300,...positions.map((point,i)=>point.y+heightOf(graph.value.nodes[i])+45))+'px'};
});
function beginMove(event,node){
  if(event.button!==0||!writable.value)return;
  selection(node);
  const position=positionOf(node);
  moving.value={nodeId:node.nodeId,position,origin:position,x:event.clientX,y:event.clientY,pointer:event.pointerId};
  event.currentTarget.setPointerCapture(event.pointerId);
}
function move(event){
  const drag=moving.value;
  if(drag?.pointer!==event.pointerId)return;
  moving.value={...drag,position:bounded({x:drag.origin.x+(event.clientX-drag.x)/zoom.value,y:drag.origin.y+(event.clientY-drag.y)/zoom.value})};
}
function endMove(event){
  const drag=moving.value;
  if(drag?.pointer!==event.pointerId)return;
  moving.value=null;
  if(!writable.value||event.type==='pointercancel'||(drag.position.x===drag.origin.x&&drag.position.y===drag.origin.y))return;
  emit('move',drag.nodeId,drag.position);
}
// 端口可能换行，用渲染后的画布坐标连接到实际端口。缩放和滚动不改变局部偏移。
const anchors=shallowRef({}),heights=shallowRef(new Map());
const heightOf=node=>Math.max(nodeHeight,heights.value.get(node.nodeId)??0);
function arrange(order){
  const positions={};
  let y=38;
  for(let i=0;i<order.length;i+=3){
    const row=order.slice(i,i+3);
    row.forEach((id,index)=>positions[id]={x:30+index*234,y});
    y+=Math.max(nodeHeight,...row.map(id=>heights.value.get(id)??0))+46;
  }
  return positions;
}
const anchorKey=(node,direction,port)=>JSON.stringify([node,direction,port]);
function measure(){
  const measured=new Map();
  for(const card of canvas.value.querySelectorAll('.graph-node'))measured.set(card.dataset.nodeId,card.offsetHeight);
  if(measured.size!==heights.value.size||[...measured].some(([id,h])=>heights.value.get(id)!==h))
    heights.value=measured;
  const next={};
  for(const port of canvas.value.querySelectorAll('[data-port-id]')){
    const id=port.closest('.graph-node').dataset.nodeId;
    next[anchorKey(id,port.dataset.direction,port.dataset.portId)]=port.offsetTop+port.offsetHeight/2;
  }
  if(JSON.stringify(next)!==JSON.stringify(anchors.value))anchors.value=next;
}
onMounted(measure);
onUpdated(measure);
function line(edge){
  const from=graph.value.nodes.find(n=>n.nodeId===edge.from.nodeId);
  const to=graph.value.nodes.find(n=>n.nodeId===edge.to?.nodeId);
  if(!from||(!to&&edge.to))return '';
  const a=positionOf(from),x=a.x+nodeWidth,y=a.y+(anchors.value[anchorKey(from.nodeId,'OUTPUT',edge.from.portId)]||72);
  const b=to?positionOf(to):cursor.value,end=b.y+(to?anchors.value[anchorKey(to.nodeId,'INPUT',edge.to.portId)]||72:0);
  if(b.x>x+4){
    const bend=(b.x+x)/2;
    return `M${x},${y} C${bend},${y} ${bend},${end} ${b.x},${end}`;
  }
  const mid=to&&Math.abs(a.y-b.y)<nodeHeight
    ?Math.max(a.y+heightOf(from),b.y+heightOf(to))+16:Math.min(y,end)+65;
  return `M${x},${y} h18 V${mid} H${Math.max(2,b.x-18)} V${end} H${b.x}`;
}
function track(event){
  if(!pendingPort.value)return;
  const rect=canvas.value.getBoundingClientRect();
  cursor.value={x:(event.clientX-rect.left)/zoom.value,y:(event.clientY-rect.top)/zoom.value};
}
</script>
<template>
  <div class="graph-surface" ref="surface">
    <div ref="canvas" class="graph-canvas" :style="size" data-testid="graph-canvas" @dragover.prevent="track" @mousemove="track"
        @click.self="emit('cancel')" @keydown.esc="emit('cancel')" @drop.prevent="drop">
      <div v-if="!graph.nodes.length" class="graph-empty">
        <div class="signal-route"><SignalIcon name="run"/><i/><SignalIcon name="node"/><i/><SignalIcon name="box"/></div>
        <h2>从输入算子开始</h2><p>添加数据来源，再连接处理算子和结果输出。</p>
      </div>
      <svg class="connections" width="100%" height="100%" aria-hidden="true">
        <defs><marker :id="marker" orient="auto" markerWidth="6" markerHeight="6" refX="5" refY="3"><path fill="context-stroke" d="M0 0L6 3L0 6Z"/></marker></defs>
        <path v-for="edge in graph.edges" :key="edge.edgeId" :d="line(edge)" class="wire"
          :marker-end="'url(#'+marker+')'" :class="{'broken':issueFor?.(edge)}" />
        <path v-if="pendingPort&&cursor" class="wire drawing" :d="line({from:pendingPort})"/>
      </svg>
      <article v-for="(node,index) in graph.nodes" :key="node.nodeId+'-'+index" class="graph-node"
        :data-node-id="node.nodeId"
        :class="{'graph-node-selected':selected===node.nodeId,'needs-review':hasIssue?.(node)}" data-testid="graph-node"
        :style="{left:positionOf(node,index).x+'px',top:positionOf(node,index).y+'px'}">
        <button class="graph-node-handle" type="button" :title="(titleOf?.(node)||node.operatorType)+' / '+node.nodeId" @click="selection(node)" @keydown="navigate($event,index)" @pointerdown="beginMove($event,node)"
          @pointermove="move" @pointerup="endMove" @pointercancel="endMove">{{ titleOf?.(node) || node.operatorType }}</button>
        <slot :node="node"/>
      </article>
    </div>
  </div>
</template>
