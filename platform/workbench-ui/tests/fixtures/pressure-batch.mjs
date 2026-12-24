import {readFileSync} from 'node:fs';

export function pumps() {
  const csv=readFileSync(new URL('../../../build-support/local-integration/pump-samples/v1/pumps.csv',import.meta.url),'utf8');
  const stream=JSON.parse(readFileSync(new URL('../../../contract-json/src/test/resources/source-catalog/v1/local/stream.json',import.meta.url)));
  const spec=(pointCode,name)=>({pointCode,name,type:'FLOAT64',unit:'MPa',templatePointId:'pump.'+pointCode});
  const pair={templateId:'pair',revision:'1',name:'进出口测量',points:[spec('inlet','入口压力'),spec('outlet','出口压力')]};
  const direct={templateId:'direct',revision:'1',name:'直报压差',points:[spec('delta','直报压差')]};
  const groups=['G1','G2'].map(groupId=>({groupId,revision:'1',members:[],snapshots:[]}));
  const assets=csv.trim().split(/\r?\n/).slice(1).map(line=>{
    const [assetId,group,inlet,outlet,delta]=line.split(',');
    groups.find(g=>g.groupId===group).members.push(assetId);
    const template=delta?direct:pair;
    return {assetId,templateId:template.templateId,name:'循环泵 '+assetId,revision:outlet?'3':'2',
      points:template.points.map(p=>{
        const id={inlet,outlet,delta}[p.pointCode];
        return {...p,businessPointId:assetId+'.'+p.pointCode,binding:id?{acquisitionPointId:id,
          deviceId:id.split('.')[0],fieldPath:'properties.'+p.pointCode,stream:stream.ref,bindingRevision:'1'}:null};
      })};
  });
  const points=stream.fields.map(f=>({deviceId:'D061',acquisitionPointId:'D061.'+f.pointCode,fieldPath:f.fieldPath}));
  return {catalog:{stream,points,nextAfter:null},data:{spaceId:stream.ref.spaceId,writable:true,templates:[pair,direct],assets,groups}};
}

export function templates() {
  const version=(revision,defaultValue)=>({revision,inputs:[],outputs:[],parameters:[{
    id:'validForMillis',label:'读数有效期',type:'INT64',constraint:'按整秒核对',defaultValue,
    range:{nodeId:'associate',unit:'ms',min:'15000',max:'30000'}}]});
  return [{templateId:'temperature',name:'机组均温',state:'ACTIVE',currentRevision:'2',
    revisions:[version('1','15000'),version('2','30000')]}];
}
