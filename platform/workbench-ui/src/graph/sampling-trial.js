import {identity} from '../preview/wire-values.js';
import {assertionVerdict} from './trial-report.js';

const requireValid = condition => { if (!condition) throw new Error('RESPONSE_INVALID'); };
const digest = value => typeof value === 'string' && /^sha256:[a-f0-9]{64}$/.test(value);
const equal = (a,b) => a === b || (a && b && typeof a === 'object' && typeof b === 'object'
  && Array.isArray(a) === Array.isArray(b) && Object.keys(a).length === Object.keys(b).length
  && Object.keys(a).every(k => Object.hasOwn(b,k) && equal(a[k],b[k])));

// 只展示窗口内当前对象和端口的实际值。预热和其他分支即使同名也不能计入断言。
export function observedValues(observations,startMillis,expectation) {
  const values=[];
  for(const row of observations) {
    if(row.nodeId!==expectation.nodeId || row.objectId!==expectation.objectId || row.port!==expectation.port
      || row.atMillis<=startMillis || !['EMITTED','PUBLISHED'].includes(row.status)) continue;
    const fields=JSON.parse(row.fields);
    if(Object.hasOwn(fields,expectation.field)) values.push(fields[expectation.field]);
  }
  return values;
}

// 只消费已保存修订的短样本。缺少任一对象的观察范围时，不能把零次捕获当作符合预期。
export function checkSamplingTrial(graph, input, result) {
  const {fixture,base,candidate,comparison} = result;
  requireValid(result.graphId === graph && equal(result.preview,input.preview)
    && equal(result.simulatedPoints,input.simulatedPoints) && Array.isArray(fixture.rows)
    && fixture.rows.length > 0 && fixture.rows.length <= (candidate ? 32 : 128)
    && ['startMillis','endMillis','captureLimit'].every(k => fixture[k] === input[k]));
  if (!input.preview) {
    const aliases = new Map(input.simulatedPoints.map(p => ['$'+p.name,p.role]));
    const rows = input.rows.map(row => ({...row,values:Object.fromEntries(
      Object.entries(row.values).map(([k,v]) => [aliases.get(k) ?? k,v]))}));
    requireValid(equal(rows,fixture.rows));
  } else {
    requireValid(result.inputMode === 'AUTHORIZED_SAMPLE' && fixture.rows.length <= input.preview.limit
      && fixture.rows.every(row => row.assetId === input.preview.assetId
        && row.sourceNodeId === input.preview.sourceNodeId));
  }
  function check(report,version) {
    const {evidence,complete,assertions,status,coverage} = report;
    const {observations,nodes,processed,total,truncated} = evidence;
    identity(evidence.runScope);
    requireValid(equal(report.version,version) && digest(version.planFingerprint)
      && evidence.planFingerprint === version.planFingerprint && digest(evidence.fixtureDigest)
      && evidence.selectedNodeId === input.selectedNodeId && Array.isArray(nodes)
      && nodes.length > 0 && new Set(nodes).size === nodes.length
      && (!input.selectedNodeId || nodes.at(-1) === input.selectedNodeId)
      && Array.isArray(observations) && observations.length <= input.captureLimit
      && Number.isSafeInteger(total) && total >= observations.length && truncated === (total > observations.length)
      && processed === fixture.rows.length && typeof complete === 'boolean'
      && Array.isArray(coverage) && Array.isArray(assertions) && assertions.length === input.expectations.length);
    for (const row of observations) {
      requireValid(nodes.includes(row.nodeId) && identity(row.objectId) && Number.isSafeInteger(row.atMillis)
        && (row.position === -1 ? row.atMillis > fixture.startMillis && row.atMillis <= fixture.endMillis
          : Number.isSafeInteger(row.position) && fixture.rows[row.position]?.atMillis === row.atMillis));
    }
    if (complete) requireValid(!truncated && (!input.preview || processed === input.preview.limit)
      && nodes.every(id => coverage.some(c => c.nodeId === id && c.observations > 0
        && c.firstMillis > fixture.startMillis && c.lastMillis <= fixture.endMillis)));
    const verdicts = assertions.map(({expectation,observedOccurrences,status},i) => {
      requireValid(equal(expectation,input.expectations[i]));
      const covered = coverage.some(c => c.nodeId === expectation.nodeId && c.objectId === expectation.objectId);
      const values=observedValues(observations,fixture.startMillis,expectation);
      requireValid(values.length===observedOccurrences);
      const verdict=assertionVerdict({...expectation,observedOccurrences,status},complete && covered);
      requireValid(verdict===status && (status!=='PASSED' || expectation.expectedValues==null
        || equal(values,expectation.expectedValues)));
      return verdict;
    });
    const expected = !verdicts.length ? 'NOT_EVALUATED' : verdicts.includes('FAILED') ? 'FAILED'
      : verdicts.every(v => v === 'PASSED') ? 'PASSED' : 'INCONCLUSIVE';
    requireValid(status === expected);
  }
  check(base,input.base);
  if (input.candidate) {
    check(candidate,input.candidate);
    requireValid(candidate.evidence.runScope !== base.evidence.runScope
      && candidate.evidence.fixtureDigest === base.evidence.fixtureDigest
      && (comparison === 'INCONCLUSIVE' || (base.complete && candidate.complete
        && base.status!=='INCONCLUSIVE' && candidate.status!=='INCONCLUSIVE'
        && comparison === (equal(base.evidence.observations,candidate.evidence.observations) ? 'SAME' : 'DIFFERENT'))));
  } else requireValid(candidate === null && comparison === null);
  return result;
}
