/** 按需执行的真实浏览器拨测。只使用脚本生成的数字静音，但仍占用 9989 并可能触发正式模型。 */
import assert from 'node:assert/strict'
import {mkdtemp,rm,writeFile} from 'node:fs/promises'
import {createRequire} from 'node:module'
import {join} from 'node:path'
import {tmpdir} from 'node:os'
import {setTimeout as pause} from 'node:timers/promises'

const url=new URL(process.env.VOICE_TEST_URL||'http://127.0.0.1:8080/voice-center/')
assert.equal(url.hostname,'127.0.0.1')
assert.equal(url.protocol,'http:')
assert.equal(url.pathname,'/voice-center/')
assert.ok(!url.search&&!url.hash&&!url.username&&!url.password)
assert.ok(process.argv.includes('--allow-synthetic-call'),'先确认本机空闲、自己的测试环境和文字模型用量，再加 --allow-synthetic-call')
const {chromium}=createRequire(import.meta.url)(process.env.PLAYWRIGHT_MODULE||'playwright')
const folder=await mkdtemp(join(tmpdir(),'voice-test-mic-'))
const input=join(folder,'silence.wav')
const wav=Buffer.alloc(44+48000*2*24)
wav.write('RIFF');wav.writeUInt32LE(wav.length-8,4);wav.write('WAVEfmt ',8)
wav.writeUInt32LE(16,16);wav.writeUInt16LE(1,20);wav.writeUInt16LE(1,22)
wav.writeUInt32LE(48000,24);wav.writeUInt32LE(96000,28);wav.writeUInt16LE(2,32)
wav.writeUInt16LE(16,34);wav.write('data',36);wav.writeUInt32LE(wav.length-44,40)
let browser
try{
 await writeFile(input,wav)
 browser=await chromium.launch({headless:true,executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH,
   args:['--mute-audio','--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--use-file-for-fake-audio-capture='+input]})
 const errors=[],sockets=[]
 const playbook=process.argv.includes('--playbook-demo')
 const page=await browser.newPage({viewport:{width:1280,height:800},permissions:['microphone']})
 page.setDefaultTimeout(9000)
 page.on('pageerror',e=>errors.push(e.message))
 page.on('websocket',ws=>{
   const call={sent:0,received:0,sip:[],bad:0,keys:0,voiced:0}
   sockets.push(call)
   if(!ws.url().endsWith('/voice-center/voice-test/ws'))call.bad++
   for(const direction of ['sent','received'])ws.on('frame'+direction,({payload})=>{
     if(typeof payload==='string'){
       if(!payload.startsWith('{'))call.sip.push(payload.split(' ')[0])
       else if(direction==='sent'&&JSON.parse(payload).type==='keypad')call.keys++
     }else{
       if(payload.length!==172||payload[0]!==128||(payload[1]&127)!==0)call.bad++
       if(direction==='received'&&new Set(payload.subarray(12)).size>5)call.voiced++
       call[direction]++
     }
   })
 })
 if(playbook){
   const state=await page.request.get(new URL('api/playbooks/workspace',url).href,{headers:{'X-Voice-Console':'1'}})
   assert.equal(state.status(),200)
   const {demo,bindings}=await state.json()
   assert.ok(demo&&bindings['9988']==='service@1','仅使用随包模拟业务和初始测试绑定')
   url.hash='playbooks'
 }
 await page.goto(url.href)
 const panel=page.locator('#voice-dialog')
 const button=page.getByRole('button',{name:'语音测试'})
 const dial=panel.getByRole('button',{name:'拨打',exact:true})
 if(playbook){
   await page.getByRole('button',{name:'试拨 9988'}).click()
   assert.equal(await panel.getByLabel('内部分机').inputValue(),'9988')
   await dial.click()
   await panel.getByText('通话中',{exact:true}).waitFor()
   async function speechAfter(mark){
     const timeout=Date.now()+18000
     while(Date.now()<timeout&&sockets[0].voiced<mark+15)await pause(100)
     assert.ok(sockets[0].voiced>=mark+15,'未收到足够的非静音下行 RTP')
   }
   await speechAfter(0)
   await panel.getByRole('button',{name:'按键 1',exact:true}).click()
   await pause(600)
   await speechAfter(sockets[0].voiced)
   for(const digit of '907042#'){
     await page.keyboard.press(digit)
     await pause(120)
   }
   await pause(600)
   await speechAfter(sockets[0].voiced)
   await pause(4500)
   await panel.getByRole('button',{name:'挂断',exact:true}).click()
   await panel.getByText('通话结束',{exact:true}).waitFor()
   assert.equal(sockets.length,1)
   assert.equal(sockets[0].keys,8)
   assert.equal(sockets[0].bad,0)
   assert.ok(['INVITE','ACK','BYE'].every(method=>sockets[0].sip.includes(method)))
   await pause(1100)
   await panel.getByRole('link',{name:'查看通话诊断'}).click()
   await page.getByRole('link',{name:'查看剧本轨迹'}).click()
   await page.locator('.pb-report').first().waitFor()
   const trace=await page.locator('.pb-report').first().innerText()
   assert.match(trace,/已发货/)
   assert.doesNotMatch(trace,/907042/)
   assert.deepEqual(errors,[])
   console.log(JSON.stringify({flows:['playbook','keypad','query','receipt','diagnostics','report'],sockets}))
 }else{
 await button.click()
 await panel.getByLabel('内部分机').fill('1000')
 await dial.click()
 assert.equal(sockets.length,0)
 assert.equal(await panel.getByLabel('内部分机').evaluate(el=>el.validity.valid),false)
 await panel.getByLabel('内部分机').fill('9989')
 await dial.click()
 await panel.getByText('通话中',{exact:true}).waitFor()
 await panel.getByRole('button',{name:'静音',exact:true}).click()
 await panel.getByRole('button',{name:'取消静音'}).click()
 await panel.getByRole('button',{name:'收起通话'}).click()
 await page.getByRole('link',{name:'系统架构',exact:true}).first().click()
 await page.locator('.parallel-graph').waitFor()
 await pause(700)
 assert.equal(sockets.length,1)
 assert.ok(sockets[0].received>20&&sockets[0].sent>20)
 await button.click()
 await panel.getByRole('button',{name:'挂断'}).click()
 await panel.getByText('通话结束',{exact:true}).waitFor()
 assert.equal(sockets[0].bad,0)
 assert.ok(['INVITE','ACK','BYE'].every(method=>sockets[0].sip.includes(method)))
 assert.equal(await panel.locator('[data-vt=micCount]').textContent(),sockets[0].sent+' 包')
 assert.equal(await panel.locator('[data-vt=remoteCount]').textContent(),sockets[0].received+' 包')
 await pause(650)
 await dial.click()
 await panel.getByText('通话中',{exact:true}).waitFor()
 await page.reload()
 await pause(900)
 await button.click()
 await dial.click()
 await panel.getByText('通话中',{exact:true}).waitFor()
 await page.keyboard.press('Escape')
 await page.locator('#bar .vt-end').click()
 await pause(500)
 assert.equal(sockets.length,3)
 assert.ok(sockets.every(s=>s.bad===0))
 assert.deepEqual(errors,[])
 console.log(JSON.stringify({flows:['invalid','dial','mute','resume','minimize','switch','hangup','redial','reload','release'],sockets}))
 }
}finally{
 await browser?.close()
 await rm(folder,{recursive:true,force:true})
}
