import assert from 'node:assert/strict'
import test from 'node:test'
import {rtcCard,selectedPath} from '../control/rtc.js'

function statistics(type='host',ok=true){
 return new Map([
   ['t',{type:'transport',selectedCandidatePairId:'winner'}],
   ['unused',{type:'candidate-pair',state:'succeeded',localCandidateId:'b'}],
   ['winner',{type:'candidate-pair',state:ok?'succeeded':'failed',localCandidateId:'a',currentRoundTripTime:.013}],
   ['a',{candidateType:type,protocol:'udp'}],['b',{candidateType:'relay',protocol:'udp'}],
   ['rx',{type:'inbound-rtp',kind:'audio',packetsReceived:120,packetsLost:0,concealedSamples:750}],
   ['tx',{type:'outbound-rtp',kind:'audio',packetsSent:133}]])
}

test('只认实际选中的候选对和双向实收',()=>{
 const stats=statistics()
 assert.equal(selectedPath(stats,'all').path,'主机直连')
 assert.throws(()=>selectedPath(stats,'relay'),/没有选中/)
 assert.throws(()=>selectedPath(statistics('host',false),'all'),/选路/)
 assert.equal(selectedPath(statistics('relay'),'relay').path,'TURN 中继')
 assert.equal(selectedPath(statistics('prflx'),'local').path,'对端发现')
 stats.delete('tx')
 assert.throws(()=>selectedPath(stats,'all'),/双向/)
})

test('关闭时隐藏自检，待测和失败不显示成功或泄露不可信文本',()=>{
 assert.equal(rtcCard({}),'')
 assert.match(rtcCard({mode:'relay'}),/仅中继/)
 assert.doesNotMatch(rtcCard({mode:'local'},{error:'<img src=x>'}),/<img|已按序返回/)
 const result=selectedPath(statistics('relay'),'relay')
 const view=rtcCard({mode:'relay'},{result:{...result,codec:'Opus',returned:119}})
 assert.match(view,/TURN 中继/)
 assert.match(view,/掩蔽样本<\/dt><dd>750/)
 assert.match(view,/13 ms/)
})
