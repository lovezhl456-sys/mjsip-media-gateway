import test from 'node:test'
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {resolve,dirname} from 'node:path'
import {seatStatus,summaryLine} from '../app/status-line.js'
import {facts} from '../trace/facts.js'
import {eligible,monoCaller} from '../trace/retest.js'

test('就绪、忙线、排空、停机、评测冲突、失联分别呈现，过期心跳不得显示接听',()=>{
 const at=Date.now()
 const status=(phase,calls=0,message='')=>seatStatus({seat:{phase,calls,at,message}})
 assert.match(status('ready'),/可接听/)
 assert.match(status('ready',1),/通话中/)
 assert.match(status('busy',0),/席位忙/)
 assert.match(status('stopping',1),/排空/)
 assert.match(status('stopped'),/已停止/)
 assert.match(status('failed',0,'评测占用本机推理'),/评测占用/)
 assert.match(status('stopped',0,'评测已经完成'),/已停止/)
 assert.match(seatStatus({seat:null}),/未连接/)
 assert.match(seatStatus({seat:{phase:'ready',at:at-20000}}),/状态过期/)
 assert.match(summaryLine({seat:{phase:'ready',at,calls:0,components:{ack:{state:'等待恢复'}}}}),/承接语等待恢复/)
})
test('承接语阈值取自当轮，取消与实际收到分开',()=>{
 const q={turn:1,kind:'ack_query',at:4900,index:21,data:{afterMs:2700,quietMs:1030}}
 const skip={turn:1,kind:'ack_skip',at:5400,index:22}
 const c={events:[q,skip]}
 const result=facts(c,{turn:1,events:c.events})
 assert.deepEqual(result.map(r=>[r.label,r.value,r.event]),[['承接语阈值','2700 ms',21],['待播承接语','已取消',22]])
 assert.equal(facts(c,{turn:2,events:[{...q,turn:2,data:{}}]}).length,0)
 assert.equal(facts(c,{turn:1,events:[q,{...skip,kind:'received_ack'}],endAt:4000}).at(-1).label,'承接语实收')
})

test('提示没有放音时按实际结果分开显示，缺证不猜失败原因',()=>{
 for(const [kind,what] of Object.entries({ack_none:'未选出可播提示',ack_late:'超过播放时限',ack_unavailable:'选择不可用'})){
  const e={kind,turn:2,index:7,at:4800}
  const proof=facts({events:[e]},{turn:2,events:[e]})
  assert.deepEqual(proof.map(x=>[x.label,x.value,x.event]),[['待播承接语',what,7]])
 }
 assert.deepEqual(facts({events:[]},{turn:2,events:[{kind:'ack_query'}]}),[])
})

test('链路证据只在同一计时中相减，零值和未采集互相区别',()=>{
 const t={events:[
   {at:102,index:1,kind:'model_timing',data:{http_at_us:1401,first_at_us:47401,upstream_reused:0}},
   {at:209,index:2,kind:'tts_timing',data:{queue_us:0}},
   {at:232,index:3,kind:'preview',data:{reason:'running'}}]}
 const values=facts({events:t.events},t)
 assert.deepEqual(values.map(r=>r.value),['46 ms','新建','正在合成','0 ms'])
 const noOutput=facts({events:[]},{events:[{kind:'model_timing',data:{queue_us:10,first_at_us:500}}]})
 assert.deepEqual(noOutput,[])
})
test('复测入口只对已核对的合成回放开放，杜绝日常、自检和路径串用',()=>{
 const c={source:'archive',id:'XY123',audio:'archive/audio/XY123.wav',audioSha256:'a'.repeat(64),evidence:{script:'synthetic'}}
 assert.ok(eligible(c))
 for (const patch of [{source:'daily'},{source:'check'},{audioSha256:''},{evidence:null},{audio:'../sample.wav'}])assert.equal(eligible({...c,...patch}),false)
 assert.throws(()=>monoCaller(new ArrayBuffer(48)))
})
const file=process.env.ATD_CONSOLE_ARCHIVE
if(file)test('[归档] 全量合成归档导出只保留左轨，逐样本核验右轨没有混入',()=>{
 const {calls}=JSON.parse(readFileSync(file))
 for(const c of calls){
   assert.ok(eligible(c))
   const bytes=readFileSync(resolve(dirname(file),'audio',c.id+'.wav'))
   const out=Buffer.from(monoCaller(bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.length)))
   assert.equal(out.readUInt16LE(22),1)
   assert.equal(out.readUInt32LE(24),8000)
   assert.equal((out.length-44)*2,bytes.length-44)
   for(let i=44,j=44;i<bytes.length;i+=4,j+=2)if(bytes.readInt16LE(i)!==out.readInt16LE(j))assert.fail('左声道发生变化')
 }
})
