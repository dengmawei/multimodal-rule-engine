import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import assert from 'node:assert/strict';

// 管道只传本轮页面保存范围和查证键。Java 异常或回环服务退出均使测试失败。
export function startJourney(mode) {
  const child=spawn('java',['-XX:TieredStopAtLevel=1','-XX:ActiveProcessorCount=3','-Xmx384m',
    '-Dfile.encoding=UTF-8','@target/journey-classes/classpath.args',
    'io.gewu.platform.worker.commit.PumpJourney',mode],{
      cwd:fileURLToPath(new URL('../../../../',import.meta.url))
    });
  let errors='';
  child.stderr.setEncoding('utf8').on('data',s=>errors=(errors+s).slice(-4000));
  const exit=new Promise(resolve=>{
    child.on('error',err=>{errors+=err.message;});
    child.on('close',resolve);
  });
  const lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  async function read() {
    const line=await lines.next();
    if (line.done) throw new Error('联验进程提前退出 '+await exit+'\n'+errors);
    return JSON.parse(line.value);
  }
  return {
    async exchange(data) {
      child.stdin.write(JSON.stringify(data)+'\n');
      return read();
    },
    async finish() {
      const receipts=await read();
      assert.equal(await exit,0,errors);
      return receipts;
    },
    close(){child.stdin.end();}
  };
}

// 目录、运行 API 与时间轴是页面投影，实际提交的点、分母、运行和回执必须与投影一致。
export function bindResults(items,result,confirmed) {
  const [u,ga,gb,h]=items;
  for (const row of items) {
    const {partition}=result[row.graphId];
    assert.equal(row.runScope,partition.runScope.value);
    assert.equal(row.version,partition.version.value);
  }
  assert.deepEqual(u.members.map(m=>m.assetId),result.producers);
  assert.equal(u.sources[0].sourceInstance,result.stream.sourceInstanceId.value);
  u.sources[0].offset=String(result.U.nextPosition-1);
  for (const row of [ga,gb]) {
    for (const frame of [...row.history,row]) {
      const ms=row===ga?12000:frame.elapsedMillis;
      const {valid,expected,expired,point}=result[row.groupId+'-'+ms];
      assert.deepEqual(frame.members.filter(m=>m.state==='EXPIRED').map(m=>m.assetId),expired);
      assert.equal(frame.expectedMembers,expected);
      assert.equal(frame.members.filter(m=>m.state!=='EXPIRED').length,valid);
      const avg=frame.nodes.find(n=>n.nodeId==='mean');
      if (point.kind==='INVALIDATED') assert.equal(avg.reading,undefined);
      else {
        assert.equal(Number(avg.reading.value),point.fields.mean);
        avg.reading.value=String(point.fields.mean);
      }
    }
  }
  assert.equal(result['out-B-15000'],'NO_VALUE');
  assert.equal(result['out-B-20000'],'PUBLISHED');
  assert.equal(Number(h.nodes[0].reading.value),JSON.parse(result['waiting-18000'].fields).mean);
  h.deliveries=[result.deliveries[0],confirmed??result.deliveries[1]];
  return items;
}
