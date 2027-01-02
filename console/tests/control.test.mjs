import test from 'node:test'
import assert from 'node:assert/strict'
import {directory} from '../playbooks/model.js'
import {policies,policyText} from '../control/policy.js'
import {timeline,summary} from '../control/timeline.js'

test('同一根的转接轨迹区分取消、应答和恢复',()=>{
 const events=[
   {kind:'transfer',leg:'B1',state:'busy'},
   {kind:'sip',leg:'B2',state:'CANCEL',repeat:2,ms:23,fields:{code:200,direction:'in',cseq:1}},
   {kind:'transfer',leg:'B2',state:'cancelled'},
   {kind:'transfer',leg:'B3',state:'bridged'},
   {kind:'transfer',leg:'B3',state:'resume_failed'}
 ]
 assert.equal(summary(events),'B1 坐席忙 → B2 已取消 → B3 已桥接 → B3 恢复失败')
 const html=timeline({head:{started:1,legs:[{leg:'B2',transport:'udp'}]},events},'B2','sip')
 assert.match(html,/收到 200 CANCEL/)
 assert.match(html,/×2/)
 assert.doesNotMatch(html,/恢复成功|已返回语音助手/)
})
test('接通前被拒的来电直接呈现原因，不伪造单通诊断',()=>{
 const row={kind:'sip',leg:'A',state:'INVITE',ms:1,fields:{code:503,direction:'out',cseq:1}}
 const html=timeline({head:{started:1,legs:[{leg:'A',transport:'udp'}]},events:[row]},'','all')
 assert.match(html,/503 服务暂不可用/)
 assert.match(html,/没有关联的单通诊断/)
 assert.doesNotMatch(html,/href="#call/)
})
test('网页缓冲使用包数并呈现默认来源，RTP 显示取整跨度',()=>{
 const ws={route:'9989',profile:'inherit',source:'browser',transport:'ws',requested:3,frames:3,capacity:5,global:3,spanMs:40}
 assert.match(policyText(ws),/3 包起播/)
 const rtp={...ws,transport:'udp',requested:50,spanMs:60,frames:4,global:50,capacity:10,source:'global'}
 assert.match(policyText(rtp),/50 ms，跨度 60 ms/)
 assert.match(policies([ws,rtp]),/max="5"/)
 assert.match(policies([ws,rtp]),/max="140"/)
})
test('分机模板保留前导零并只跳到登记场景',()=>{
 const {scenes}=directory('demo','模板')
 assert.equal(scenes.extension.keypad_finish,'full')
 assert.equal(scenes.extension.on.match_0066,'consult')
 assert.ok(Object.values(scenes.extension.on).every(id=>Object.hasOwn(scenes,id)))
})
test('回退轨迹能定位失败腿、步骤和名额，不把已离开的一端标成恢复',()=>{
 const events=[
  {kind:'bridge',state:'rollback',leg:'A',ref:'12345678',ms:10,fields:{step:'bind_second',reason:'leg_gone',restored:false,failedRoot:'abcdef12',failedLeg:'B1'}},
  {kind:'session',state:'media_quarantined',leg:'A',ms:15,fields:{}},
  {kind:'observer',state:'observer_failed',leg:'A',ms:12,fields:{stage:'interrupt',count:2,generation:8}}
 ]
 const html=timeline({head:{started:1,legs:[{leg:'A',transport:'udp'}]},events},'','all')
 assert.match(html,/绑定第二腿 · 通话已离开 · 失败腿 abcdef12 \/ B1/)
 assert.match(html,/媒体名额已隔离/)
 assert.match(html,/打断 · 代次 8 · 累计 2 次/)
 assert.doesNotMatch(html,/两端已恢复|媒体名额已归还/)
})

test('提示失败按命令、步骤和代次区分已恢复与结束',()=>{
 const row={kind:'command',leg:'A',state:'failed',ms:1,ref:'abcd-efgh',fields:{
   action:'stop',step:'resume',before:2,generation:4,recovery:'restored'}}
 const view=()=>timeline({head:{started:1,legs:[{leg:'A',transport:'udp'}]},events:[row]},'','all')
 assert.match(view(),/通知恢复 · 已恢复通话 · 代次 2 → 4 · 编号/)
 row.fields.recovery='ending'
 assert.match(view(),/通话正在结束/)
 assert.doesNotMatch(view(),/已恢复通话/)
})

test('控制台构造的 12 种动作和接口示例一致，拒收错误命令的回执',async()=>{
 const {catalog}=await import('../guides/catalog.js')
 const {command,receipt}=await import('../control/command.js')
 for(const [action,{request,success}] of Object.entries(catalog.commands.items)){
   const line={...request.target,attemptId:request.attemptId,controls:{
     revision:request.target.expectedRevision,generation:request.target.generation,
     playId:request.playId||'',bridgeId:request.bridgeId||'',muteInput:false,muteOutput:false}}
   const peer=request.peer&&{...request.peer,controls:{
     revision:request.peer.expectedRevision,generation:request.peer.generation}}
   const body=command(action==='setMute'?'output':action,line,
     {id:request.commandId,expiresAt:request.expiresAt,clip:request.clip,peer})
   assert.deepEqual(body,request,action)
   assert.equal(receipt(success,body.commandId).state,success.state)
   assert.throws(()=>receipt(success,'different'))
   assert.throws(()=>receipt({...success,state:'failed'},body.commandId))
 }
 const line={callId:'a',leg:'A',controls:{revision:2,generation:4,bridgeId:'pair',muteInput:true}}
 const choice={id:'id',expiresAt:12,clip:'hold'}
 assert.equal(command('bridge',line,choice),null)
 assert.equal(command('input',line,choice).muted,false)
 assert.equal(command('all',line,choice).scope,'all')
 assert.equal(command('enqueue',line,choice).mode,'enqueue')
 assert.equal(command('releaseSeat',line,choice).scope,'releaseSeat')
 assert.equal(command('unavailable',line,choice),null)
})
