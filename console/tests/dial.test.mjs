import test from 'node:test'
import assert from 'node:assert/strict'
import {BrowserCall} from '../dial/session.js'
import {PhoneDialog,parseSip} from '../dial/sip.js'
import {compress,expand,RtpSender,RtpReceiver} from '../dial/rtp.js'
import {CaptureClock,PlaybackClock} from '../dial/resample.js'

test('采音失败时区分权限和设备错误，释放音频资源且不重复申请',async t=>{
 let requests=0,closed=0
 const expose=(key,value)=>{
   const before=Object.getOwnPropertyDescriptor(globalThis,key)
   Object.defineProperty(globalThis,key,{configurable:true,value})
   t.after(()=>before?Object.defineProperty(globalThis,key,before):delete globalThis[key])
 }
 expose('window',{isSecureContext:true,AudioWorkletNode:true})
 expose('AudioContext',class {async close(){closed++}})
 const mediaDevices={async getUserMedia(){requests++;throw new DOMException('Not supported','NotSupportedError')}}
 const permissions={async query({name}){assert.equal(name,'microphone');return {state:'denied'}}}
 expose('navigator',{mediaDevices,permissions})
 for(const expected of [/麦克风权限被拒绝/,/无法启动音频/]){
   const events=[]
   await new BrowserCall(e=>events.push(e)).start('9989')
   assert.equal(events.length,1)
   assert.equal(events[0].type,'end')
   assert.match(events[0].message,expected)
   permissions.query=async()=>{throw new TypeError('unsupported')}
 }
 assert.equal(requests,2)
 assert.equal(closed,2)
})

const answer='v=0\r\nm=audio 9 X-VOICE-WS/RTP/AVP 0\r\na=ptime:20\r\na=sendrecv\r\n'
function dial(){
 const sent=[],events=[]
 const phone=new PhoneDialog('9989',text=>sent.push(text),e=>events.push(e))
 phone.invite()
 const respond=(code,method='INVITE',body='',id=phone.id)=>{
   const branch=method==='BYE'?phone.byeBranch:phone.initial
   phone.receive([`SIP/2.0 ${code} OK`,'Via: SIP/2.0/WS client.invalid;branch='+branch,'From: '+phone.from,
    'To: '+phone.destination+';tag=abc','Call-ID: '+id,`CSeq: ${method==='BYE'?2:1} ${method}`,
    'Content-Length: '+new TextEncoder().encode(body).length,'',body].join('\r\n'))
 }
 return {phone,sent,events,respond}
}

test('仅允许 9989 与 9988，INVITE 包含 SDP，错误通话标识不启动音频',()=>{
 assert.throws(()=>new PhoneDialog('9901'))
 assert.throws(()=>new PhoneDialog('9988@host'))
 assert.doesNotThrow(()=>new PhoneDialog('9988'))
 const {phone,sent,events,respond}=dial()
 assert.match(sent[0],/^INVITE sip:9989@voice.invalid SIP\/2.0/)
 assert.ok(sent[0].includes('m=audio 9 X-VOICE-WS/RTP/AVP 0 8'))
 respond(200,'INVITE',answer,'other')
 assert.equal(events.length,0)
 respond(200,'INVITE',answer)
 respond(200,'INVITE',answer)
 assert.equal(events.length,1);assert.equal(events[0].pt,0)
 assert.match(sent.at(-1),/^ACK /)
 assert.equal(sent.at(-1),sent.at(-2))
 phone.stop();respond(200,'BYE')
 assert.equal(events.at(-1).type,'end')
})

test('取消等待临时响应。应答抢先时 ACK 后 BYE，不打开播放',()=>{
 const {phone,sent,events,respond}=dial()
 phone.stop()
 assert.equal(sent.length,1)
 respond(100)
 assert.match(sent.at(-1),/^CANCEL /)
 assert.ok(sent.at(-1).includes('branch='+phone.initial))
 respond(200,'CANCEL')
 respond(200,'INVITE',answer)
 assert.deepEqual(sent.map(m=>m.split(' ')[0]),['INVITE','CANCEL','ACK','BYE'])
 assert.equal(events.length,0)
 respond(200,'BYE')
 assert.equal(events.at(-1).type,'end')
})

test('拒接也应答 ACK，错误长度和非私有媒体明确失败',()=>{
 const {sent,events,respond}=dial()
 respond(486)
 assert.match(sent[1],/^ACK /)
 assert.match(events[0].message,/忙/)
 assert.throws(()=>parseSip('SIP/2.0 100 Trying\r\nContent-Length: 0\r\nCSeq: 1 INVITE\r\n\r\nbad'))
 assert.throws(()=>dial().respond(200,'INVITE',answer.replace('X-VOICE-WS/','')))
})

test('RTP 包头、负载、静音与双回绕，采样缺口只增加时间戳',()=>{
 for(const pt of [0,8]){
   const sender=new RtpSender(pt,[42,65535,0xffffff60]),receiver=new RtpReceiver(pt)
   const wave=new Int16Array(160).fill(8000)
   const first=sender.packet(wave)
   assert.equal(first.byteLength,172)
   assert.equal(new Uint8Array(first)[1],128+pt)
   const a=receiver.receive(first)
   assert.equal(a.ssrc,42)
   assert.ok(Math.abs(a.samples[1]*32768-8000)<250)
   const next=receiver.receive(sender.packet(wave,true))
   assert.equal(next.seq,0);assert.equal(next.ts,0)
   assert.ok(Math.abs(next.samples[0])<.001)
   const third=receiver.receive(sender.packet(wave,false,3))
   assert.equal(third.ts,480)
   assert.throws(()=>receiver.receive(first))
   assert.throws(()=>receiver.receive(new ArrayBuffer(160)))
 }
 assert.equal(compress(0,0),255);assert.equal(compress(0,8),213)
 assert.equal(expand(0,0),-32124);assert.equal(expand(213,8),8)
})

let Processor
async function playbackProcessor(t){
 const changes=['AudioWorkletProcessor','registerProcessor','sampleRate','currentFrame']
 const saved=changes.map(key=>Object.getOwnPropertyDescriptor(globalThis,key))
 t.after(()=>changes.forEach((key,i)=>{
   if(saved[i])Object.defineProperty(globalThis,key,saved[i])
   else delete globalThis[key]
 }))
 globalThis.AudioWorkletProcessor=class{constructor(){this.port={postMessage(){}}}}
 globalThis.registerProcessor=(_,klass)=>Processor=klass
 globalThis.sampleRate=48000;globalThis.currentFrame=0
 await import('../dial/audio.js')
 return new Processor()
}

test('播放抗抖动，清代次后迟到音频不能重新出声',async t=>{
 const receipts=[]
 const node=await playbackProcessor(t)
 node.channel={postMessage(data){receipts.push(data)}}
 node.event({type:'start'})
 const send=(generation,sound)=>node.event({type:'audio',seq:1,ssrc:2,generation,samples:new Float32Array(160).fill(sound)})
 function render(){
   const wave=new Float32Array(128)
   node.process([[]],[[wave]])
   globalThis.currentFrame+=128
   return Math.max(...wave.map(Math.abs))
 }
 send(1,.25);send(1,.25)
 assert.equal(render(),0)
 send(1,.25)
 assert.ok(render()>.2)
 node.event({type:'clear',generation:2})
 send(1,.75)
 assert.equal(render(),0)
 assert.equal(receipts.filter(e=>e.type==='rendered').length,0)
 assert.equal(receipts.find(e=>e.type==='cleared').discarded,3)
 send(2,0);send(2,0);send(2,0)
 for(let i=0;i<9;i++)assert.equal(render(),0)
 assert.equal(receipts.find(e=>e.type==='rendered').generation,2)
})

test('静音期间补一帧时钟，语音和播放回执不提前，打断立即清除等待',async t=>{
 const node=await playbackProcessor(t)
 const messages=[]
 node.channel={postMessage(data){messages.push(data)}}
 let tick=0
 const read=n=>Array.from({length:n},()=>{node.at=tick++/8;return node.nextSample()})
 const send=(generation,sound)=>node.event({type:'audio',seq:1,ssrc:2,generation,samples:new Float32Array(160).fill(sound)})
 for(const pt of [0,8]){
   const generation=node.generation
   const silence=expand(compress(0,pt),pt)/32768
   for(let i=0;i<3;i++)send(generation,silence)
   read(320)
   const count=node.count,received=messages.length
   assert.deepEqual(read(160),Array(160).fill(0))
   assert.equal(node.count,count)
   assert.equal(messages.length,received)
   send(generation,.25)
   assert.deepEqual(read(160),Array(160).fill(silence))
   assert.deepEqual(read(160),Array(160).fill(.25))
   send(generation,silence)
   assert.deepEqual(read(160),Array(160).fill(silence))
   node.event({type:'clear',generation:generation+1})
 }
 assert.equal(node.refills,2)
 for(let i=0;i<3;i++)send(3,0)
 read(321)
 node.event({type:'clear',generation:4})
 for(let i=0;i<3;i++)send(4,.5)
 assert.equal(read(1)[0],.5)
 assert.equal(node.gaps,0)
})

for(const rate of [44100,48000])test(rate+' Hz 跨处理块时钟、抗混叠和清除后不残留',()=>{
 function signal(hz){
   const clock=new CaptureClock(rate)
   const frames=[]
   for(let i=0;i<rate;i++){
     const buf=clock.push(Math.sin(2*Math.PI*hz*i/rate)*.5)
     if(buf)frames.push(buf)
   }
   assert.equal(frames.length,50)
   return Math.sqrt(frames[35].reduce((s,x)=>s+x*x,0)/160)
 }
 assert.ok(signal(1000)>11000)
 assert.ok(signal(6200)<120)
 const clock=new PlaybackClock(rate)
 let n=0
 const read=()=>{n++;return .4}
 for(let i=0;i<rate;i++)clock.next(read)
 assert.equal(n,8000)
 clock.reset()
 for(let i=0;i<32;i++)assert.equal(clock.next(()=>0),0)
})

test('拨测只接受有效接通、结束与播放消息',async()=>{
 const {callStatus,playbackMessage}=await import('../dial/messages.js')
 assert.equal(callStatus({type:'connected',pt:8,journal:''},1.7).setup,2)
 assert.equal(callStatus({type:'end',message:'完毕',error:false},0).error,false)
 assert.throws(()=>callStatus({type:'connected',pt:12,journal:''},1))
 assert.throws(()=>callStatus({type:'end',error:'false'},0))
 for(const frames of [2,3,4,5])assert.equal(playbackMessage({type:'buffer',frames}).frames,frames)
 assert.equal(playbackMessage({type:'clear',generation:7}).generation,7)
 for(const msg of [null,{type:'unknown'},{type:'buffer',frames:6},{type:'buffer',frames:'3'},
   {type:'clear',generation:0},{type:'clear',generation:1.3}])assert.throws(()=>playbackMessage(msg))
})
