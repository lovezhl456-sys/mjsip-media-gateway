import test from 'node:test'
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {analyze,summarize} from '../domain/diagnosis.js'
import {eventMeta} from '../domain/events.js'
import {aggregate,revision} from '../app/data.js'
import {report} from '../app/storage.js'
import {defaultFilters,filtered} from '../history/filter.js'
import {historyView} from '../history/table.js'
import {bounds,spans} from '../trace/timeline.js'
import {comparison,matched} from '../history/compare.js'

const e=(kind,at,turn=1,other={})=>({kind,at,turn,...other})
const timed=[e('listen',150),e('asr_request',670),e('draft',670),
  e('model_request',680),e('last_voice',1280,1,{data:{speechEndAt:900}}),
  e('asr_final',1290),e('commit',1330,1,{text:'示例问题'}),e('llm_first',1495),
  e('tts_request',1570),e('tts_audio',2070),e('first_sent',2180),
  e('first_content',2200),e('sentence_sent',2400,1,{text:'已发分句'})]
const raw=(events,other={})=>({id:'internal',source:'daily',status:'closed',startedAt:1788888000000,events,...other})
const issue=(events,opts={})=>analyze(raw(events,opts)).issue.type

test('识别独立判轮与检测断开可追踪，不掩盖实际送音',()=>{
 const events=[e('dual_turn',0,0),e('atd_disconnected',710),e('asr_fallback',710),
   e('asr_open',770),e('asr_end_stable',1280),e('turn_end',1280),...timed]
 for(const key of ['dual_turn','asr_only','asr_open','asr_no_takeover','asr_fallback','asr_end_stable','asr_end_safe','asr_confirm','atd_disconnected']){
  assert.notEqual(eventMeta(key).name,key)
  assert.equal(eventMeta(key).stage,'atd')
 }
 const c=analyze(raw(events))
 assert.equal(c.issue.type,'unheard')
 assert.equal(c.peek.wait,1280)
 assert.equal(c.peek.answer,'已发分句')
})
test('日常电话只认发出，使用真实近端末声而非迟到回调',()=>{
 const c=analyze(raw(timed))
 assert.equal(c.peek.question,'示例问题')
 assert.equal(c.peek.answer,'已发分句')
 assert.equal(c.peek.measure,'sent')
 assert.equal(c.peek.wait,1280)
 assert.equal(c.peek.dominant.key,'synth')
 assert.equal(c.issue.type,'unheard')
 assert.deepEqual(c.peek.parts.map(p=>p.ms),[430,240,500,110])
 assert.equal(summarize([c]).median,null)
 assert.equal(summarize([c]).sentMedian,1280)
 assert.equal(spans(c.peek).find(p=>p.stage==='llm').a,680)
 assert.equal(c.events.find(x=>x.kind==='last_voice').observedAt,1280)
})
test('实收独立计时，附和与承接语不能充当正文',()=>{
 const c=analyze(raw(timed,{source:'check',capture:{startAt:200,endAt:885,replyAt:2310,receivedAt:2310}}))
 assert.equal(c.peek.wait,1425)
 assert.equal(c.peek.parts.at(-1).ms,130)
 assert.equal(summarize([c]).sentMedian,1295)
 assert.equal(summarize([c]).median,1425)
 assert.equal(issue([e('commit',30),e('ack_sent',300)]),'cue')
 assert.equal(issue([e('listen',30),e('atd_backchannel',90)]),'short')
 const d=analyze(raw([e('commit',30),e('ack_sent',300),e('empty',700),e('commit',900,2),e('first_sent',1400,2)]))
 assert.equal(d.focus,1);assert.equal(d.issue.type,'empty');assert.match(d.issue.detail,/恢复/)
})
test('首答前的催促不会把尚未播出的答复误写成已听到，也不能掩盖新的正式问题',()=>{
 const trace=analyze(raw([e('listen',10),e('pending_ready',70),e('pending_address',120)]))
 assert.equal(trace.issue.type,'short')
 assert.equal(trace.issue.at,120)
 assert.match(trace.issue.headline,/首答前/)
 assert.equal(trace.turns[0].deliveredAt,null)
 assert.notEqual(issue([e('listen',10),e('pending_address',120),e('commit',200)]),'short')
})
test('取消、录音截断、未证实的交付与明确异常不能混为一类',()=>{
 assert.equal(issue([e('commit',10),e('queue_cleared',200)]),'interrupted')
 assert.equal(issue([e('commit',10),e('model_timing',200,1,{data:{status:499}})]),'interrupted')
 assert.equal(issue([e('commit',10),e('reply_failed',20)]),'failure')
 assert.equal(issue([e('listen',10),e('empty_asr',20)]),'failure')
 assert.equal(issue([e('commit',10),e('synthesis_failed',20)]),'failure')
 assert.equal(issue([e('commit',10),e('silent',20)]),'silence')
 assert.equal(issue([e('commit',10),e('tts_audio',20)]),'withheld')
 assert.equal(issue([e('commit',10)],{dropped:2}),'unknown')
 assert.equal(issue([e('commit',10)],{status:'live'}),'live')
 assert.equal(issue([...timed,e('failed',2500,0)]),'lateFail')
 assert.equal(issue([e('sip_invite',10,0),e('failed',30,0)],{status:'failed'}),'failure')
 assert.equal(issue([],{source:'ledger',status:'unknown'}),'billing')
})
test('重叠预生成和缺失事件均能还原实际等待总量，不累计并发时间',()=>{
 for(const events of [timed,timed.filter(x=>x.kind!=='tts_audio'),timed.filter(x=>x.kind!=='commit'),
     [...timed.filter(x=>x.kind!=='tts_request'),e('tts_request',720)]]){
   const t=analyze(raw(events),1000).peek
   assert.equal(t.issue.type,'slow');assert.equal(t.wait,1280)
   assert.equal(t.parts.reduce((s,item)=>s+item.ms,0),t.wait)
   assert.ok(t.parts.every(p=>p.at>=t.endAt&&p.to<=t.deliveredAt))
   const b=bounds({events},t,false);assert.ok(b.from<=t.startAt&&b.to>t.deliveredAt)
 }
 const early=analyze(raw([...timed.filter(x=>x.kind!=='first_sent'),e('first_sent',850)]))
 assert.equal(early.wait,null);assert.equal(early.issue.type,'interrupted')
})
test('标记、搜索和筛选定位到问题轮；导出没有问题、分句或文字属性',()=>{
 const c=analyze(raw([...timed,e('commit',3000,2,{text:'后续问题<img onerror=alert(1)>'}),e('empty',3050,2)]))
 const s={calls:[c],notes:{internal:{star:true,note:'本机复核'}},errors:[],live:null,threshold:2000,total:1,offset:1}
 const f={...defaultFilters(),query:'示例'}
 assert.equal(filtered(s,f).items[0].t.turn,1)
 assert.equal(filtered(s,{...f,query:'后续',subset:'missing'}).items[0].t.turn,2)
 assert.equal(filtered(s,{...f,query:'复核',subset:'star'}).rows.length,1)
 assert.equal(filtered(s,{...f,query:'不存在'}).rows.length,0)
 assert.doesNotMatch(historyView(s,{...f,query:''}),/<img onerror=/)
 assert.doesNotMatch(JSON.stringify(report(c,2000)),/后续|已发分句|复核|示例/)
})
test('待写与 MySQL 合并不重复，旧账本不推断对话。短通话完成可观察',()=>{
 const done=raw(timed,{ledgerId:'prior'})
 const s={archive:[],rows:[done,raw([],{id:'ledger-prior',source:'ledger'})],live:{pending:[done]}}
 aggregate(s);assert.equal(s.calls.length,1)
 assert.notEqual(revision({release:'a',saved:0}),revision({release:'a',saved:1}))
 assert.notEqual(revision(s.live),revision({pending:[]}))
})
test('同题对比只接受同一个非空匹配键，不允许同一通与自身比',()=>{
 const calls=['a','b','c','d'].map((id,i)=>analyze(raw(timed,{id,source:'archive',matchKey:['x','x','y',null][i]})))
 assert.equal(matched(calls).length,1)
 assert.equal(comparison(calls,'a','c').right.id,'b')
 assert.equal(comparison(calls,'a','a').right.id,'b')
})
const fixture=process.env.ATD_CONSOLE_ARCHIVE
if(fixture)test('[归档] 本机合成通话逐轮核对，空答和下一问前尚未就绪的合成可区分',()=>{
 const calls=JSON.parse(readFileSync(fixture)).calls.map(c=>analyze(c))
 const all=calls.flatMap(c=>c.turns)
 assert.equal(all.length,88)
 assert.equal(all.filter(t=>t.issue.type==='empty').length,1)
 assert.equal(all.filter(t=>t.truncated).length,9)
 assert.match(calls.find(c=>c.id==='LunaStartS22basePCMU').issue.detail,/184 ms/)
 assert.equal(matched(calls).length,17)
 assert.equal(summarize(calls).missing,2)
 assert.equal(all.filter(t=>t.issue.type==='short').length,8)
 for(const t of all.filter(t=>t.wait!==null)){
   const sum=t.parts.reduce((n,p)=>n+p.ms,0)
   assert.ok(Math.abs(sum-t.wait)<0.001)
 }
})

test('首段准备的描述以提交前后为界，独立展示上游等待与授权',()=>{
 const c=analyze(raw(timed.map(x=>x.kind==='llm_first'?{...x,at:3280}:x.at>=1570?{...x,at:x.at+1900}:x)))
 assert.equal(c.issue.type,'slow')
 assert.match(c.issue.detail,/早 650 ms/)
 assert.match(c.issue.detail,/1.95 s/)
 assert.match(c.issue.detail,/190 ms/)
})

if(fixture)test('[归档] 同题追问比基线慢 876 毫秒，区分提前 6 毫秒提交和提交后多等 882 毫秒',async()=>{
 const {baselineFor,pairedText}=await import('../domain/explanation.js')
 const calls=JSON.parse(readFileSync(fixture)).calls.map(c=>analyze(c))
 const current=calls.find(c=>c.id==='LunaNewH05AallPCMA')
 const proof=baselineFor({calls},current,current.turns[1])
 assert.equal(proof.first,'LunaTalkOldH05AbasePCMA')
 assert.equal(proof.turn,2)
 assert.match(proof.text,/晚 876 ms.*缩短 6 ms.*增加 882 ms/)
 assert.equal(pairedText({wait:1100,measure:'sent'},{wait:1300,measure:'heard'}),'')
})

test('多条件筛选不得把第二轮的慢答归给第一轮空答',()=>{
 const c=analyze(raw([...timed,e('commit',3000,2),e('empty',3200,2)]),1000)
 const s={calls:[c],notes:{}}
 const f={...defaultFilters(),kind:'empty'}
 const view=filtered(s,f)
 assert.equal(view.items[0].t.turn,2)
 assert.equal(view.groups.slow.length,0)
 assert.equal(view.groups.missing.length,1)
 assert.equal(view.base[0].turns.length,1)
 assert.equal(c.turns.length,2)
})
