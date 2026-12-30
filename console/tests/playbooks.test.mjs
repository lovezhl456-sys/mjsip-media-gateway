import test from 'node:test'
import assert from 'node:assert/strict'
import {fresh,rename,levels,outgoing,incoming,scene,validId,normalize} from '../playbooks/model.js'
import {Session} from '../playbooks/session.js'
import {stepFor} from '../playbooks/simulator.js'
import {analyze} from '../domain/diagnosis.js'
import {timeline} from '../playbooks/evidence.js'

test('重命名同步改入口与所有去向，全图中的返回边不增加节点',()=>{
 const data=fresh('front','前台')
 data.scenes.menu.on.intent_query_order='hours'
 assert.equal(outgoing(data.scenes.menu).length,2)
 rename(data,'menu','entry')
 assert.equal(data.initial,'entry')
 assert.equal(data.scenes.hours.after_sent,'entry')
 assert.deepEqual(incoming(data,'entry'),['hours'])
 assert.deepEqual(levels(data),[['entry'],['hours','goodbye']])
 assert.throws(()=>rename(data,'entry','goodbye'))
 assert.ok(!validId('constructor')&&!validId('resume_previous')&&!validId('x/../y'))
})

test('切换输入方式保留至少一个通道，撤销、重做恢复字段和选中场景',()=>{
 const s=new Session({})
 s.form=fresh('front','前台')
 s.form.scenes.number=scene('collect','menu')
 s.select('number')
 s.change({channel:'keypad'},'',false)
 assert.equal(s.form.scenes.number.keypad_finish,undefined)
 assert.throws(()=>s.change({channel:'spoken_digits'},'',false))
 assert.deepEqual(s.form.scenes.number.accept,['spoken_digits'])
 s.rewind('undo')
 assert.equal(s.form.scenes.number.keypad_finish,'#')
 s.rewind('redo')
 assert.equal(s.selected,'number')
 s.change({field:'digits'},'7')
 s.change({field:'retries'},'3')
 const result=normalize(s.form)
 assert.equal(result.scenes.number.pattern,'^[0-9]{7}$')
 assert.equal(result.scenes.number.retries,3)
 assert.ok(s.dirty&&!s.checked)
})

test('模拟按键与语音分开，提示和回调保留各自的编号',()=>{
 const state={prompt:12,remaining:300,waiting:[{token:3},{token:9}]}
 assert.deepEqual(stepFor('old',state),{type:'result',value:'shipped',reference:3})
 assert.deepEqual(stepFor('missing',state),{type:'result',value:'missing',reference:9})
 assert.equal(stepFor('sent',state).reference,12)
 assert.equal(stepFor('elapse',state).value,'300')
 assert.equal(stepFor('0091#',state).type,'key')
 assert.equal(stepFor('九零七零四二',state).type,'speech')
 assert.throws(()=>stepFor('sent',{prompt:0}))
})

test('诊断按剧本提示归组，独立输入不能记为空答或虚构对端实收',()=>{
 const id='fc699f24-1b4f-40e3-8b2a-f0311af2db2f'
 const pb=(at,event,turn,scene='menu')=>({kind:'playbook',at,turn,data:{book:'service',version:2,scene,event,run:'p-'+id}})
 const data=analyze({id,source:'daily',status:'ended',durationMs:2310,events:[
   pb(0,'answered',0),pb(10,'prompt',1000001),{kind:'first_sent',turn:1000001,at:110},
   pb(1000,'delivered',1000001),{kind:'listen',turn:1,at:1150},{kind:'commit',turn:1,at:1230},
   pb(1230,'prompt',1000003,'collect'),pb(1640,'prompt_revoked',1000003,'collect')]})
 assert.equal(data.playbook.run,id)
 assert.equal(data.turns.length,2)
 assert.equal(data.missing,false)
 assert.equal(data.turns[0].measure,'sent')
 assert.equal(data.turns[0].issue.type,'unheard')
 assert.equal(data.turns[1].issue.type,'interrupted')
 assert.deepEqual(data.turns.map(t=>t.turn),[1,2])
 assert.ok(!timeline([{sequence:1,event:'prompt',scene:'<tag>',target:'<tag>',detail:'<script>'}]).includes('<script>'))
})

test('刷新轨迹不会偷偷推进当前草稿修订号',async()=>{
 const s=new Session({workspace:async()=>({runs:[],revision:14,archiveErrors:1})})
 s.info={runs:[],revision:7}
 await s.reports()
 assert.equal(s.info.revision,7)
 assert.equal(s.info.archiveErrors,1)
})
