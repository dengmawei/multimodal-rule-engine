import test from 'node:test';
import assert from 'node:assert/strict';
import {verifyPluginRequests} from '../acceptance/plugin-request-audit.mjs';
test('proof inspects complete headers, not the filtered browser convenience projection',async()=>{
  for(const header of ['cookie','authorization'])await assert.rejects(verifyPluginRequests([{headers:()=>({}),allHeaders:async()=>({[header]:'private'})}]),/PLUGIN_CREDENTIAL_PRESENT/);
});
test('empty or unreadable request capture cannot prove absence',async()=>{
  await assert.rejects(verifyPluginRequests([]),/NO_PLUGIN_REQUESTS/);
  await assert.rejects(verifyPluginRequests([{allHeaders:async()=>{throw new Error('unavailable');}}]));
  assert.equal(await verifyPluginRequests([{allHeaders:async()=>({accept:'text/html'})}]),1);
});
