import test from 'node:test'
import assert from 'node:assert/strict'
import {quality,mediaCapabilities} from '../control/quality.js'
import {policies} from '../control/policy.js'

const features={nativeReady:true,extended:true,adaptive:true}
const leg={leg:'A',transport:'udp',live:false}
const trace={head:{id:'c',started:1000,legs:[leg]},events:[]}
const audio={payloadType:115,clockRate:48000,pcmRate:16000,adaptive:1,targetMs:50,plcMs:20,rtcpReports:0}
test('未接通或历史来电不伪造实测',()=>{
 const view=quality({media:features},trace)
 assert.match(view,/没有音频快照/)
 assert.doesNotMatch(view,/实际.*0 ms|NaN|undefined/)
 assert.match(mediaCapabilities({nativeReady:false,extended:false}),/基础电话模式/)
})
test('有在通记录优先展示当前腿，结束后显示快照，区分 PLC、纠错和样本口径',()=>{
 const event={state:'quality',leg:'A',fields:{audio,acoustic:{mode:2,ready:1,frames:180,tinySpeech:65,tinyBlocks:140,webrtcSpeech:78,webrtcFrames:180}}}
 const archived=quality({media:features},{...trace,events:[event]})
 assert.match(archived,/Opus · PT 115/)
 assert.match(archived,/48 kHz.*16 kHz/)
 assert.match(archived,/65 \/ 140/)
 assert.match(archived,/发端丢包估计<\/dt><dd>—/)
 const live=quality({media:features,lines:[{callId:'c',leg:'A',audio:{...audio,targetMs:90}}]},{...trace,events:[event]})
 assert.match(live,/90 ms/)
 assert.doesNotMatch(live,/50 ms|65 \/ 140/)
})
test('过期报告保留最后观测值，发端不再采用旧档位',()=>{
 const a={...audio,rtcpReports:1,reportedLossPermille:117,remoteLossPct:0,reportAgeMs:31000}
 const view=quality({media:features,lines:[{callId:'c',leg:'A',audio:a}]},trace)
 assert.match(view,/最近报告丢包率<\/dt><dd>11\.7%/)
 assert.match(view,/发端丢包估计<\/dt><dd>—/)
})
test('有序网页连接不提供 UDP 参数，声学设置仍可单独选择',()=>{
 const common={source:'route',profile:'local',route:'9989',frames:3,capacity:5,requested:3,spanMs:40,global:3,
 settings:{pacing:'inherit',codecs:'inherit',frontend:'balanced'},
 effective:{pacing:'fixed',codecs:'g711',frontend:'balanced'}}
 const ws=policies([{...common,transport:'ws'}],features)
 assert.match(ws,/name="frontend"/)
 assert.doesNotMatch(ws,/name="codecs"|name="pacing"/)
 const sip=policies([{...common,transport:'udp'}],features)
 assert.match(sip,/name="codecs"/)
 assert.match(sip,/优先宽带/)
 assert.match(sip,/name="pacing"/)
})

test('拆包、时钟、双讲和处理长尾保留单位与未知值',()=>{
 const a={...audio,packetHintMs:30,rxPacketMs:30,txPacketMs:20,arrived:100,
   packets30Ms:100,mediaRefreshes:2,mediaHolds:1,mediaMoves:1,mediaRefreshRejected:1,
   mediaReceive:1,mediaSend:1,clockPpm:-450,clockAdjustMs:-8,playoutPeakUs:30789,playoutP99Us:318,
   playoutOver20Ms:1,rxExcessMaxUs:73500,tickGapMaxUs:24000,tickGaps:0,targetReturns:0,partialLossMs:10}
 const b={mode:2,ready:1,echoAligned:221,echoSecondary:87,echoProtected:27,echoReductionTenthsDb:298,
   echoDelaySamples:1928,echoOtherSamples:-1,fusionFrames:330,noiseFloor:12,nearThreshold:21,weakSupported:25,
   nsEnabled:1,nsWide:103,nsProcessed:103,nsPeakUs:612}
 const archived={state:'quality',leg:'A',fields:{audio:a,acoustic:b}}
 const view=quality({media:features},{...trace,events:[archived]})
 for(const text of ['30 ms × 100','-450 ppm','241 ms','29.8 dB','宽带降噪','73.5 ms','弱声保留','超 20 ms','半帧缺口 10 ms'])
   assert(view.includes(text),text)
 assert.match(view,/第二路径延迟<\/dt><dd>—/)
 assert.match(view,/最近一次恢复用时<\/dt><dd>—/)
 assert.doesNotMatch(view,/NaN|undefined|-1 ms/)
})
test('不为有序网页连接或固定缓冲生成虚假的自适应时钟结论',()=>{
 for(const audio of [{wsSkipped:0,arrived:42},{targetMs:60,adaptive:0,clockPpm:240}]){
   const view=quality({lines:[{callId:'c',leg:'A',audio}]},trace)
   assert.doesNotMatch(view,/累计时钟调整|240 ppm|NaN|undefined/)
 }
})

test('在通采样分别显示有效时间及失败原因，空值与零分开',()=>{
 const current={callId:'c',leg:'A',audio,acoustic:{},audioStatus:'ok',audioAt:1000,acousticStatus:'failed',acousticAt:700}
 const previous=quality({lines:[current]},trace)
 assert.match(previous,/声学 采样失败，上次成功/)
 assert.match(previous,/50 ms/)
 const partial=quality({lines:[{...current,audio:{},audioAt:0,audioStatus:'busy',acousticStatus:'pending',acousticAt:0}]},trace)
 assert.match(partial,/媒体 采样繁忙，暂无有效值/)
 assert.match(partial,/声学 正在采样，暂无有效值/)
 assert.doesNotMatch(partial,/传统固定缓冲|RTP 时钟|NaN|undefined/)
})
