import {identity} from '../preview/wire-values.js';
import {configForPage} from '../graph/configuration-wire.js';
import guides from './group-temperature-guide.json' with {type:'json'};

export const stateLabels={
  AVAILABLE:'可用',DISABLED:'已禁用',UPLOADED:'等待重验',VALIDATING:'验证中',
  REJECTED:'验证未通过',REMOVING:'移除中',REMOVED:'已移除'
};
export const selectionLabels={PENDING_REVIEW:'待审核',LISTED:'已上架',RECOMMENDED:'推荐版本',RESTRICTED:'禁止新引用'};

// 版本策略由包服务按空间和代次决定。未受管的旧包没有 selection，仍按安装状态判断。
export function versionActions(item){
  if(item?.state!=='AVAILABLE')return [];
  if(item.selection==='PENDING_REVIEW')return ['LIST'];
  if(item.selection==='LISTED')return ['RECOMMEND','RESTRICT'];
  return item.selection==='RECOMMENDED'?['RESTRICT']:[];
}

export function restriction(item){
  if(!item)return '目录中未找到原摘要，请加载更多或刷新目录';
  if(item.state!=='AVAILABLE')return stateLabels[item.state]||'状态未知';
  if(item.selection!=null&&!['LISTED','RECOMMENDED'].includes(item.selection))return selectionLabels[item.selection]||'上架状态未知';
  return '';
}

export function sameBinding(node,item){
  return item&&node.packageDigest===item.packageDigest&&node.operatorType===item.operatorType
    &&node.catalogGeneration===item.catalogGeneration;
}

export function mismatch(original,current){
  if(!current)return restriction(null);
  if(original.packageDigest!==current.packageDigest)return '包摘要不符';
  if(original.operatorType!==current.operatorType)return '算子类型不符';
  if(original.packageId&&original.packageId!==current.packageId)return '包标识不符';
  if(original.packageVersion&&original.packageVersion!==current.packageVersion)return '包版本不符';
  if(original.catalogGeneration!==current.catalogGeneration)return '目录代次已变更为 '+current.catalogGeneration;
  if(original.operationId&&original.operationId!==current.operationId)return '安装记录不符';
  if(original.selection!=null&&current.state==='AVAILABLE'&&current.selection==null)return '上架状态待核对';
  return restriction(current);
}

// 同一摘要的清单还要匹配目录身份。包内注释只提供展示信息，不能授予权限或作为动态连线依据。
export function checkDescriptor(item,descriptor){
  if(['packageId','packageVersion','operatorType'].some(key=>item[key]!==descriptor[key])
    ||(descriptor.packageDigest!=null&&item.packageDigest!==descriptor.packageDigest))
    throw new Error('包声明与目录身份不符，请刷新目录核对原包。');
  return descriptor;
}

export function declaration(descriptor,digest=''){
  const annotations=descriptor.annotations??{};
  // 老版目录不返回 definition.json。离线说明只补充完全匹配的原包，不按名称、类型或推荐版兜底。
  const candidate=guides[digest];
  const guide=candidate&&['packageId','packageVersion','operatorType'].every(key=>candidate[key]===descriptor[key])
    ?candidate:null;
  const result={description:descriptor.description||guide?.description,
    condition:annotations['gewu:applicability']??guide?.condition,ports:guide?.ports??null,example:guide?.example??null,warning:''};
  try{
    if(annotations['gewu:ports']!=null){
      const ports=JSON.parse(annotations['gewu:ports']);
      if(!Array.isArray(ports)||ports.length>256)throw new Error();
      const known=new Set();
      for(const port of ports){
        identity(port.portId);
        if(!['INPUT','OUTPUT'].includes(port.direction)||known.has(port.portId)
          ||(port.description!=null&&typeof port.description!=='string'))throw new Error();
        known.add(port.portId);
      }
      result.ports=ports;
    }
    if(annotations['gewu:example']!=null)result.example=configForPage(annotations['gewu:example']);
  }catch{result.warning='部分端口或示例声明无法无损读取，请向发布者核对。';}
  return result;
}

// 点选、拖入、重新绑定和确认带入均重读原页。翻页边界变化时拒绝本次选择，不追随同名包或推荐版。
export async function verifyReference(api,space,item){
  const page=await api.catalog(space,item.pageAfter??null);
  const current=page.items.find(row=>row.operationId===item.operationId);
  const reason=mismatch(item,current);
  if(reason)throw new Error(reason);
  checkDescriptor(item,await api.descriptor(space,item.packageDigest));
}
