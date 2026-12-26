import {chromium} from '@playwright/test';
import {readFile,writeFile} from 'node:fs/promises';
import {resolve,join} from 'node:path';
import {pathToFileURL} from 'node:url';
import assert from 'node:assert/strict';
import {cases,review} from './matrix.mjs';

// 只播放本轮索引中已经验过摘要的本地 WebM。按摘要合并跨页连续录像，保留引用路径。
const folder=resolve(process.argv[2]);
const checkOnly=process.argv[3]==='--check';
assert.ok(process.argv.length===(checkOnly?4:3),'参数为归档路径及可选的 --check');
const read=async path=>JSON.parse(await readFile(path,'utf8'));
const index=await read(join(folder,'index.json'));
assert.deepEqual(await review(folder,index.candidate,index.manifest),[]);
const browser=await chromium.launch({channel:'chrome'});
const checked={};
try {
  const page=await browser.newPage();
  for(const {id} of cases) {
    const dir=join(folder,id);
    const {files}=await read(join(dir,'record.json'));
    for(const {file,sha256} of Object.values(files).filter(r=>r.file.endsWith('.webm'))) {
      if(!checked[sha256]) {
        await page.goto(pathToFileURL(join(dir,file)).href);
        const video=page.locator('video');
        await video.waitFor();
        await page.waitForFunction(()=>document.querySelector('video').readyState>=2);
        const info=await video.evaluate(async el=>{
          el.pause();
          if(!Number.isFinite(el.duration)) el.currentTime=1e7;
          const wait=()=>new Promise((ok,bad)=>{
            const timer=setTimeout(()=>bad(new Error('无法定位录像')),15000);
            el.onseeked=()=>{clearTimeout(timer);ok();};
          });
          if(el.seeking) await wait();
          const duration=el.duration;
          for(const ratio of [.25,.8]) {
            el.currentTime=duration*ratio;
            if(el.seeking) await wait();
            if(el.error || el.readyState<2) throw new Error('录像解码失败');
          }
          return {duration,width:el.videoWidth,height:el.videoHeight};
        });
        assert.ok(Number.isFinite(info.duration) && info.duration>0 && info.width && info.height,file);
        checked[sha256]={...info,paths:[]};
      }
      checked[sha256].paths.push(id+'/'+file);
    }
  }
  const report=join(folder,'playback.json');
  // 复核只读取首轮播放清单，禁止用复测覆盖取证时的浏览器版本和定位结果。
  if(checkOnly) assert.deepEqual(checked,(await read(report)).checked);
  else await writeFile(report,JSON.stringify({chrome:browser.version(),checked},null,2)+'\n');
  console.log('Chrome decoded',Object.keys(checked).length,'videos');
} finally {
  await browser.close();
}
