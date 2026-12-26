import {readFileSync} from 'node:fs';
// 当前头来自 TransferProjectionTest。接管上界、旧段和回退评估按《准入与切换样例》补入。
const heads=JSON.parse(readFileSync(new URL('./transfer-heads.json',import.meta.url)));
const digest='sha256:'+'a'.repeat(64);
const keys=['p0','p1'].map(partitionId=>({stageId:'pressure',partitionId,frameDigest:digest}));

export function handover({confirmed=false,incompatible=false}={}){
  const delivery={outputId:'pressure-52',targetId:'A',bindingVersion:'7',effectId:'effect-52',
    attemptId:'original-52',payloadDigest:digest,state:confirmed?'ACKNOWLEDGED':'UNKNOWN',
    receiptId:confirmed?'receipt-52':null};
  return {
    version:'V4',latestVersion:'V4',ownerEpoch:'2',controlRevision:'4',instance:'RUNNING',
    actions:['ROLLBACK'],deliveries:[],delivery:'NONE',commit:'COMMITTED',changes:[],
    ROLLBACK:{from:'V4',to:'V3',affected:incompatible?['pressure']:[],
      differences:incompatible?['P061 来源绑定已变更，原贡献无法还原']:['移除独立 HTTP 目标 B，保留目标 A 和原测点绑定']},
    transfer:{deliveries:[],partitions:[
      {...heads[0],acceptedNextPosition:'55'},
      {...heads[1],acceptedNextPosition:'38'}
    ],segments:[
      {...keys[0],version:'V3',epoch:'1',commitSeq:'52',nextPosition:'53',deliveries:[delivery]},
      {...keys[1],version:'V3',epoch:'1',commitSeq:'37',nextPosition:'38',deliveries:[]}
    ]}
  };
}
