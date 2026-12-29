// 离线模拟浏览器原号查询。只向夹具提供 GET，网络、时刻与返回内容全由样本指定。
import assert from 'node:assert/strict';
import {begin,original} from './exchange.mjs';

Date.now=()=>1000;
const folder=process.argv[2];
const url='http://localhost/api/runs/private/commands';
const intent={requestId:'opaque',action:'ACTIVATE',ownerEpoch:'7'};
const headers={Authorization:'Bearer sensitive'};
const submit=begin(folder,'transfer-switch',url,'POST',intent);
submit.end(503,{code:'UNAVAILABLE',message:'sensitive'});
const api={
  async get(path,options) {
    assert.equal(path,url+'/opaque');
    assert.equal(options.maxRedirects,0);
    assert.equal(options.maxRetries,0);
    assert.equal(options.headers.Authorization,headers.Authorization);
    assert.notEqual(options.headers['X-Rehearsal-Id'],submit.headers['X-Rehearsal-Id']);
    return {status:()=>200,json:async()=>({...intent,phase:'CONFIRMED'})};
  }
};
const data=await original(api,folder,'transfer-switch-original',url,headers,intent);
assert.equal(data.phase,'CONFIRMED');
const wrong=begin(folder,'transfer-race',url,'GET',intent);
wrong.end(200,{...intent,phase:'REJECTED',ownerEpoch:'6',reason:'CONTROL_REVISION_CONFLICT'});
const plan=begin(folder,'browser-plan-publish','http://localhost/api/private/scenario-publication?secret=abc','GET');
plan.end(409,{code:'SCENARIO_PUBLICATION_MISMATCH',detail:'sensitive'});
