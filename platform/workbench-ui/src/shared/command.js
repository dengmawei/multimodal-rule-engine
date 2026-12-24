import {readonly, shallowReactive} from 'vue';

/**
 * 页面为每个确认意图持有一个实例，先固定请求 ID、作用对象和修订，再展示确认。
 * submit / verify 由领域适配器注入，负责鉴权、校对回执并返回原操作的结论。
 * 查证接口本身被拒绝或出错不代表原写入失败。关闭弹窗也不重置在途请求。
 */
export function createCommand({requestId, submit, verify, timeoutMs, signal, unconfirmed=false}) {
  if (typeof requestId !== 'string' || !requestId.trim()) throw new Error('REQUEST_ID_REQUIRED');
  const state = shallowReactive({requestId, phase:unconfirmed?'UNCONFIRMED':'READY', message:''});
  let sequence = 0;
  let timer;

  function dispose() {
    sequence++;
    clearTimeout(timer);
    state.phase = 'EXPIRED';
    state.message = '';
    signal?.removeEventListener('abort', dispose);
  }
  if (signal?.aborted) dispose();
  else signal?.addEventListener('abort', dispose, {once:true});

  function run(checking) {
    if (state.phase !== (checking ? 'UNCONFIRMED' : 'READY')) return;
    state.phase = checking ? 'VERIFYING' : 'SUBMITTING';
    state.message = '';
    const ticket = ++sequence;
    function settle(result) {
      if (ticket !== sequence) return;
      ++sequence;
      clearTimeout(timer);
      if (result?.requestId === requestId && ['CONFIRMED', 'REJECTED'].includes(result.phase)) {
        state.phase = result.phase;
        state.message = result.message || '';
      } else {
        state.phase = 'UNCONFIRMED';
      }
    }
    // 超时只结束本次等待。迟到响应不能覆盖此后按原身份查得的结果。
    if (timeoutMs > 0) timer = setTimeout(() => settle(null), timeoutMs);
    try {
      const work = checking ? verify : submit;
      Promise.resolve(work(requestId)).then(settle, () => settle(null));
    } catch {
      settle(null);
    }
  }
  return {state:readonly(state), submit:() => run(false), verify:() => run(true), dispose};
}
