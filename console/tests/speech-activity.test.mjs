import test from 'node:test'
import assert from 'node:assert/strict'
import {voiceSpans} from '../trace/timeline.js'
import {eventMeta} from '../domain/events.js'

test('在无轮号的开口和带轮号的结束之间还原真实音频区间',()=>{
 const events=[{kind:'vad_start',at:160,data:{lagMs:40},turn:0},
  {kind:'asr_partial',at:220},{kind:'vad_end',at:470,data:{lagMs:60},turn:2}]
 assert.deepEqual(voiceSpans(events,100,510),[{a:120,b:410,stage:'vad',turn:2,label:'上行人声'}])
 assert.equal(voiceSpans(events,170,350)[0].a,170)
 assert.equal(voiceSpans(events,410,550).length,0)
 assert.deepEqual(voiceSpans(events.slice(0,2),0,510),[])
 assert.deepEqual(voiceSpans([],0,510),[])
 assert.equal(eventMeta('vad_end').stage,'vad')
 assert.equal(eventMeta('speaker_other').stage,'atd')
})
