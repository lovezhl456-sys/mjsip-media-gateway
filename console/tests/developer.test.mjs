import test from 'node:test'
import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {catalog} from '../guides/catalog.js'
import {matches} from '../guides/reference.js'
import {developerView} from '../guides/developer.js'
import {releases} from '../guides/releases.js'

test('接口索引、请求字段和动作均来自同一份源码清单',async()=>{
  const data=JSON.parse(await readFile(new URL('../../docs/reference/api.json',import.meta.url),'utf8'))
  assert.deepEqual(catalog.routes.map(e=>[e.verb,e.path]),data.routes.map(e=>[e.verb,e.path]))
  assert.equal(matches('transcript session_id sessionId','','WS').length,1)
  assert.deepEqual(matches('session_parameters_conflict remote_rtp_address','媒体会话','POST')
    .map(i=>i.route.path),['/v1/sessions'])
  assert.equal(matches('requestTransfer')[0].route.path,'/v1/operations/command')
  assert.equal(matches('restore','业务剧本')[0].route.path,'/v1/playbooks/{operation}')
  assert.equal(matches('session_id','业务剧本','WS').length,0)
  for(const {names} of matches())for(const name of names)assert.ok(catalog.schemas[name],name)
})
test('教程与版本视图不混入本机提交和本机目录',()=>{
  assert.match(developerView('provider'),/quickstart --plugin/)
  assert.match(developerView('start'),/first-call/)
  const versions=developerView('releases')
  for(const entry of releases){
    assert.ok(versions.includes('/commit/'+entry.commit))
    assert.ok(versions.includes('/releases/tag/'+entry.tag))
    assert.ok(versions.includes('/tree/'+entry.tag))
  }
  assert.doesNotMatch(versions,/\/Users\/|@users\.noreply|localhost/)
  assert.match(developerView('unknown'),/api-query/)
})

test('中文检索对应实际命令，12 条请求和回执逐个对照',async()=>{
  const {preferred}=await import('../guides/commands.js')
  const {commands}=JSON.parse(await readFile(new URL('../../docs/reference/api.json',import.meta.url),'utf8'))
  assert.deepEqual(catalog.commands,commands)
  assert.deepEqual(Object.keys(commands.items).sort(),catalog.actions.slice().sort())
  assert.equal(Object.keys(commands.items).length,12)
  for(const [name,item] of Object.entries(commands.items)){
    assert.equal(matches(item.label)[0].route.path,'/v1/operations/command')
    assert.equal(preferred(item.label),name)
    assert.equal(preferred(name),name)
    assert.equal(item.request.action,name)
    assert.ok(Number.isInteger(item.request.target.expectedRevision))
    assert.equal(item.request.commandId,item.success.commandId)
    assert.equal(item.success.error,'')
  }
  for(const query of ['静音','暂停播放','转接','挂断','桥接','setMute input output','解除静音']){
    assert.equal(matches(query)[0].route.path,'/v1/operations/command')
  }
  for(const query of ['按键','按键收号','转写','DTMF']){
    assert.equal(matches(query)[0]?.route.path,'/v1/sessions/*/media',query)
    assert.ok(matches(query,'','WS').some(x=>x.route.owner==='WebSocketConfiguration'))
  }
  for(const [query,action] of [['播放暂停','pausePlayback'],['播放提示音','play'],['排队播放','play'],
    ['静音输出','setMute'],['取消保持','resumeCall'],['请求转接','requestTransfer'],['取消转人工','cancelTransfer']]){
    assert.equal(matches(query)[0]?.route.path,'/v1/operations/command',query)
    assert.equal(preferred(query),action,query)
  }
  assert.equal(matches('打断')[0].route.path,'/v1/sessions/{id}/interrupt')
  assert.deepEqual(commands.errors.map(e=>e.code),[400,422,409,500])
})
