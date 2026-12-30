import test from 'node:test'
import assert from 'node:assert/strict'
import {existsSync} from 'node:fs'
import {spawnSync} from 'node:child_process'
import {pages,routes} from '../guides/routes.js'
import {maps,examples} from '../guides/network.js'
import {guideView} from '../guides/guide.js'
import {refresh,heartbeat,state,lookup} from '../app/data.js'
import {eventMeta} from '../domain/events.js'
import {flagList} from '../history/compare.js'

test('部署路径覆盖所有步骤，脚本能通过 Bash 语法检查，文档存在',()=>{
 const reached=new Set()
 for(const [id,route] of Object.entries(routes)){
  assert.equal(new Set(route.ids).size,route.ids.length)
  for(const second of route.ids){
   reached.add(second)
   const p=pages[second],html=guideView({page:'deployment',id,second})
   assert.ok(html.includes('<h2>'+p.title+'</h2>'))
   assert.ok(existsSync(new URL('../../'+p.doc,import.meta.url)),p.doc)
   assert.ok(html.includes('验收标准')&&html.includes('排查与回退'))
   for(const {code} of p.items){
    if(!code||code.startsWith('sip:'))continue
    const r=spawnSync('bash',['-n'],{input:code,encoding:'utf8'})
    assert.equal(r.status,0,r.stderr)
    assert.doesNotMatch(code,/\/Users\/|(?:password|api_key|authorization)\s*=/i)
   }
  }
 }
 assert.deepEqual(reached,new Set(Object.keys(pages)))
})
test('架构图所有节点和四个场景能从链接还原，指向真实部署步骤',()=>{
 for(const [id,map]of Object.entries(maps)){
  assert.equal(map.nodes.length,9)
  assert.equal(new Set(map.nodes.map(n=>n.id)).size,9)
  for(const n of map.nodes){
   const [mode,step]=n.step.split('/')
   assert.ok(routes[mode].ids.includes(step))
   for(const [topic,example] of Object.entries(examples)){
    const html=guideView({page:'architecture',id,second:n.id,topic})
    assert.ok(html.includes(n.owner)&&html.includes('href="#deployment/'+n.step+'"'))
    assert.ok(html.includes(example.events[0][0]))
    assert.ok(!html.includes('undefined'))
   }
  }
 }
})
test('无效路由和查询参数只能回到已知内容',()=>{
 for(const page of ['deployment','architecture']){
  const html=guideView({page,id:'__proto__',second:'<img src=x>',topic:'constructor'})
  assert.equal(html,guideView({page}))
 }
})
test('TEN 诊断能区分观察、延后、未返回和主动撤销',()=>{
 for(const kind of ['ten_hold','ten_unfinished','ten_shadow_hold','ten_resumed','ten_wait','ten_late','ten_unavailable'])
  assert.equal(eventMeta(kind).stage,'atd',kind)
 assert.match(flagList(['tenShadow','tenGuard']),/TEN 对照.*TEN 未完句保护/)
})
test('停机时保留归档和状态，不反复请求已关闭的端口，重启后恢复',async t=>{
 const s={...state},seen=[]
 let phase='stopped'
 t.mock.method(globalThis,'fetch',async path=>{
  seen.push(path)
  const value=path==='seat.json'?{phase,at:Date.now()}:path==='api/live'?{release:'abc'}:{calls:[],total:0}
  return Response.json(value)
 })
 await refresh(s)
 await heartbeat(s)
 await lookup(s,'00000000-0000-0000-0000-000000000000')
 assert.deepEqual(seen,['seat.json','archive/calls.json','seat.json'])
 assert.equal(s.initial,false)
 assert.match(s.errors[0],/已停止/)
 phase='ready'
 await heartbeat(s)
 assert.equal(s.live.release,'abc')
 await refresh(s)
 assert.ok(seen.includes('api/calls?limit=50&offset=0'))
 assert.equal(s.errors.length,0)
})
