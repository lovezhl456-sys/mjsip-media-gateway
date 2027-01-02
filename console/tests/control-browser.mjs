// 独立控制台验证。所有文件和请求均在浏览器内拦截，无需启动网关或访问日常通话。
import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {readFile} from 'node:fs/promises'

const {chromium}=createRequire(import.meta.url)(process.env.PLAYWRIGHT_MODULE||'playwright')
const browser=await chromium.launch({headless:true,executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH})
const html=`<!doctype html><meta charset="utf-8"><main></main><script type="module">
import {attach} from './control/desk.js'
window.setInterval=fn=>{window.tick=fn;return 1}
attach(document.querySelector('main'),{toast(){},launchTest(){},onLines(){}},new URLSearchParams())
</script>`
const head=(id,state)=>({id,state,started:123456,instance:'lab',count:1,legs:[{leg:'A',transport:'udp',live:false}]})
const calls=[head('refused','sip_503'),head('answered','released')]
const workspace={calls,lines:[],prompts:[],health:{},media:{nativeReady:true,extended:true,adaptive:true}}
const evidence={kind:'buffer',state:'quality',leg:'A',ms:10,fields:{audio:{payloadType:8,clockRate:8000,pcmRate:8000,targetMs:20}}}
let pending=0,reads=0,release,started
const blocked=new Promise(resolve=>{release=resolve})
const busy=new Promise(resolve=>{started=resolve})
try {
 const page=await browser.newPage()
 page.setDefaultTimeout(4000)
 const errors=[]
 page.on('pageerror',e=>errors.push(e.message))
 await page.route('**/*',async route=>{
   const url=new URL(route.request().url()),path=url.pathname.slice(1)
   if(!path)return route.fulfill({body:html,contentType:'text/html'})
   if(/^(control|playbooks|app|domain)\/[a-z-]+\.js$/.test(path))
     return route.fulfill({body:await readFile(new URL('../'+path,import.meta.url)),contentType:'text/javascript'})
   if(path==='api/operations/workspace'){
     reads++
     if(reads===2){pending++;started();await blocked;pending--}
     return route.fulfill({json:{...workspace,now:Date.now()}})
   }
   if(path==='api/operations/trace'){
     const head=calls.find(c=>c.id===url.searchParams.get('id'))
     return route.fulfill({json:{head,events:head.id==='answered'?[evidence]:[]}})
   }
   return route.abort()
 })
 await page.goto('http://127.0.0.1:18888/#control')
 await page.locator('[data-tab=quality]').click()
 await busy
 assert.equal(pending,1)
 // 人为让自动刷新落在切换页签的网络等待中。
 await page.evaluate(()=>window.tick())
 assert.equal(reads,2,'后台轮询不应取消用户的选择')
 release()
 await page.locator('.aq-card').waitFor()
 assert.match(page.url(),/tab=quality/)
 assert.match(await page.locator('.aq-card').innerText(),/PCMA/)
 await page.locator('[data-call=refused]').click()
 await page.locator('.aq-card .op-info').waitFor()
 await page.evaluate(()=>window.tick())
 assert.match(await page.locator('.aq-card').innerText(),/没有音频快照/)
 assert.match(page.url(),/call=refused/)
 assert.deepEqual(errors,[])
 console.log('PASS 自动刷新与手动切换交错、默认有媒体的来电、手动查看未接通腿')
} finally {release();await browser.close()}
