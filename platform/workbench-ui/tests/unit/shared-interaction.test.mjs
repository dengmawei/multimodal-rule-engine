import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createCommand} from '../../src/shared/command.js';
import {diagnosticGroups, displayState, displayValue, readFailure, sameObject} from '../../src/shared/interaction.js';
import {graphDiagnostics} from '../../src/graph/diagnostics.js';
import {sourceKey} from '../../src/graph/form-model.js';

test('对象与继承引用按原身份匹配，保留超出 JS 安全整数范围的修订', () => {
  const item = {id:'cp1de', revision:'9007199254740992', label:'驱动端温度'};
  assert.equal(sameObject(item, {...item, label:'新名称'}), true);
  assert.equal(sameObject(item, {...item, id:'cp2de'}), false);
  assert.equal(sameObject(item, {...item, revision:'9007199254740993'}), false);
  const field = {...item, path:'temp', type:'DOUBLE', unit:'℃', fromPort:'out', toPort:'in'};
  for (const change of [{id:'cp2de'}, {revision:'9007199254740993'}, {fromPort:'other'}, {unit:'K'}]) {
    assert.notEqual(sourceKey(field), sourceKey({...field,...change}));
  }
});

test('未知、失效、读取拒绝与提交拒绝有不同反馈，保留 0 和 false', () => {
  for (const state of [null, undefined, 'UNKNOWN', 'future', 'constructor', '__proto__']) {
    assert.deepEqual(displayState(state), {label:'状态未知', tone:'pending'});
  }
  assert.equal(displayState('NORMAL').tone, 'normal');
  assert.equal(displayState('STALE').label, '已过期');
  assert.equal(displayState('REJECTED').tone, 'error');
  assert.equal(displayState('UNCONFIRMED').tone, 'pending');
  assert.equal(readFailure({status:403}), 'DENIED');
  assert.equal(readFailure({code:'FORBIDDEN'}), 'DENIED');
  assert.equal(readFailure({status:503}), 'FAILED');
  assert.deepEqual([0, false, '', null, undefined].map(displayValue), ['0','false','未提供','未提供','未提供']);
});

test('下游先到仍展示根因，同码不同根因、缺失关联不互相吞并', () => {
  const groups = diagnosticGroups([
    {id:'child', rootId:'root'}, {id:'root', code:'X'},
    {id:'child2', rootId:'root'}, {id:'other', code:'X'}, {id:'another', code:'X'}
  ]);
  assert.equal(groups.length, 3);
  assert.equal(groups[0].primary.id, 'root');
  assert.deepEqual(groups[0].impacts.map(row => row.id), ['child','child2']);
});

test('图诊断沿明确阻断边定位上游，歧义与环不推测根因', () => {
  const graph = {
    nodes:['A','B','C'].map(nodeId => ({nodeId})),
    edges:['AB','BC','CA'].map(edgeId => ({edgeId, from:{nodeId:edgeId[0]}, to:{nodeId:edgeId[1]}}))
  };
  const blocked = graph.edges.map(edge => ({code:'BLOCKED_BY_UPSTREAM', nodeId:edge.to.nodeId, edgeId:edge.edgeId}));
  const root = {code:'INVALID', nodeId:'A'};
  const groups = rows => diagnosticGroups(graphDiagnostics(rows, graph, {}, node => node.nodeId));
  const [first] = groups([blocked[1], root, blocked[0]]);
  assert.equal(first.primary.target.nodeId,'A');
  assert.deepEqual(first.impacts.map(row => row.target.nodeId), ['C','B']);
  assert.equal(groups([root, {...root}, blocked[0]]).length, 3);
  assert.equal(groups(blocked).length, 3);
});

test('同一意图只写一次，查证失败和错配回执保留原请求，迟到结果不覆盖查证', async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const calls = [];
  const delayed = Promise.withResolvers();
  const results = [() => {throw new Error('FORBIDDEN');}, () => ({requestId:'other',phase:'CONFIRMED'}),
    () => ({requestId:'original',phase:'CONFIRMED'})];
  const command = createCommand({
    requestId:'original', timeoutMs:25,
    submit(id) { calls.push(['submit',id]); return delayed.promise; },
    verify(id) { calls.push(['verify',id]); return results.shift()(); }
  });
  command.submit();
  command.submit();
  command.verify();
  assert.equal(command.state.phase, 'SUBMITTING');
  t.mock.timers.tick(25);
  for (const phase of ['UNCONFIRMED','UNCONFIRMED','CONFIRMED']) {
    assert.equal(command.state.phase,'UNCONFIRMED');
    command.submit();
    command.verify();
    await Promise.resolve();
    assert.equal(command.state.phase,phase);
  }
  delayed.resolve({requestId:'original',phase:'REJECTED'});
  await Promise.resolve();
  assert.equal(command.state.phase,'CONFIRMED');
  assert.deepEqual(calls, [['submit','original'], ...Array(3).fill(['verify','original'])]);
});

test('原操作明确拒绝后不重试，结束会话后丢弃迟到回执', async () => {
  const session = new AbortController();
  const submitted = [];
  const submit = requestId => {
    submitted.push(requestId);
    return {requestId, phase:'REJECTED', message:'无写入权限'};
  };
  const first = createCommand({requestId:'a',submit,verify:submit,signal:session.signal});
  first.submit();
  await Promise.resolve();
  assert.equal(first.state.phase,'REJECTED');
  first.submit();
  first.verify();
  const next = createCommand({requestId:'b',submit,verify:submit,signal:session.signal});
  next.submit();
  session.abort();
  await Promise.resolve();
  assert.equal(next.state.phase,'EXPIRED');
  assert.equal(first.state.message,'');
  assert.deepEqual(submitted,['a','b']);
});
