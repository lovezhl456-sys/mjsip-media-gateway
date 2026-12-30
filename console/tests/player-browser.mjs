// 独立无头验收。用现有 Playwright，所有 HTML 与 WAV 经浏览器路由从内存提供。
import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {createRequire} from 'node:module'
import {join} from 'node:path'

const {chromium} = createRequire(import.meta.url)(process.env.PLAYWRIGHT_MODULE || 'playwright')
const browser = await chromium.launch({
  headless: true, executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH, args: ['--mute-audio']
})

function wav(channels = 2) {
  const rate = 8000, count = 4 * rate, bytes = 2 * count * channels
  const data = Buffer.alloc(44 + bytes)
  data.write('RIFF'); data.writeUInt32LE(36 + bytes,4); data.write('WAVEfmt ',8)
  data.writeUInt32LE(16,16); data.writeUInt16LE(1,20); data.writeUInt16LE(channels,22)
  data.writeUInt32LE(rate,24); data.writeUInt32LE(rate * channels * 2,28)
  data.writeUInt16LE(channels * 2,32); data.writeUInt16LE(16,34)
  data.write('data',36); data.writeUInt32LE(bytes,40)
  for (let i=0; i<count; i++) {
    const t = i / rate % 2
    const lane = t>.2 && t<.8 ? 0 : t>1.1 && t<1.8 ? 1 : -1
    if (lane<0 || lane>=channels) continue
    data.writeInt16LE(Math.round(Math.sin(i*.23) * (1000 + (i*11)%15000)),44 + 2*(i*channels + lane))
  }
  return data
}

const html = `<!doctype html><meta charset="utf-8">
<link rel="stylesheet" href="./player/player.css">
<style>
html{--ink:#19233a;--muted:#607189;--line:#dce2ec;--bg:#f5f7fa;--panel:#fff;--accent:#505bd2;--teal:#087c6e}
html[data-theme=dark]{--ink:#e2e7fa;--muted:#a3b2ca;--line:#394155;--bg:#111828;--panel:#1c2436;--accent:#9ca9ff;--teal:#47d6c2}
body{background:var(--bg);font:14px system-ui;padding:12px}
#box{background:var(--panel);padding:16px;width:480px;border-radius:10px}
</style>
<div id="box"><div id="root"></div></div><script type="module">
import {mountPlayer} from './player/player.js'
window.contexts=[]; window.gains=[]
window.AudioContext=class extends AudioContext {
  constructor(){super();this.meter=this.createAnalyser();this.meter.fftSize=512;contexts.push(this)}
  createGain(){const node=super.createGain();node.connect(this.meter);gains.push(node);return node}
  createBufferSource(){this.latest=super.createBufferSource();return this.latest}
}
window.mount=audio=>{
  window.events={ms:[],turn:[]}
  window.api=mountPlayer(document.getElementById('root'),{audio,turns:[
    {turn:1,startAt:200,endAt:800,ackAt:870,ackEndAt:1000,replyAt:1100,replyEndAt:1800},
    {turn:2,startAt:2200,endAt:2800,replyAt:3100,replyEndAt:3800}
  ]},{onTime:t=>events.ms.push(t),onSelect:n=>events.turn.push(n)})
}
mount('archive/audio/fixture.wav')
</script>`

const errors=[], reads=[]
try {
  const page=await browser.newPage({viewport:{width:1200,height:500}, deviceScaleFactor:2})
  page.setDefaultTimeout(5000)
  page.on('pageerror',e=>errors.push(e.message))
  page.on('console',m=>{if (m.type()==='error') errors.push(m.text())})
  await page.route('**/*',async route=>{
    const path=new URL(route.request().url()).pathname.replace('/voice-center/','')
    if (path==='') return route.fulfill({body:html,contentType:'text/html'})
    if (/^player\/(?:audio\.js|timeline\.js|player\.js|player\.css)$/.test(path)) {
      const body=await readFile(new URL('../'+path,import.meta.url))
      return route.fulfill({body,contentType:path.endsWith('css')?'text/css':'text/javascript'})
    }
    if (path.endsWith('.wav')) {
      reads.push([path,route.request().headers()['x-voice-console']])
      const body=path.endsWith('bad.wav')?Buffer.from('invalid'):wav(path.endsWith('mono.wav')?1:2)
      return route.fulfill({body,contentType:'audio/wav'})
    }
    return route.abort()
  })
  await page.goto('http://127.0.0.1:8080/voice-center/')
  const ready=()=>page.locator('.ap-track[aria-disabled=false]').waitFor()
  const ms=()=>page.evaluate(()=>events.ms.at(-1))
  const play=page.locator('.ap-play')
  await ready()
  assert.equal(await page.evaluate(()=>contexts.length),0)
  assert.equal(await ms(),0)
  for (const [width,theme] of [[480,'light'],[960,'dark']]) {
    await page.evaluate(([w,t])=>{box.style.width=w+'px';document.documentElement.dataset.theme=t},[width,theme])
    await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))))
    const size=await page.locator('.atd-player').evaluate(el=>[el.scrollWidth,el.clientWidth,el.clientHeight])
    assert.equal(size[0],size[1])
    assert.ok(size[2]>=180&&size[2]<=210)
    const lanes=await page.locator('canvas').evaluateAll(items=>items.map(c=>[.1,.5,1.4].map(t=>{
      const {data}=c.getContext('2d').getImageData(Math.floor(t/4*c.width),0,10,c.height)
      return data.some((v,i)=>i%4===3 && v>0)
    })))
    assert.deepEqual(lanes,[[false,true,false],[false,false,true]])
    await page.evaluate(()=>api.seek(4000))
    assert.equal(await page.locator('.atd-player').evaluate(el=>el.scrollWidth),width)
    await page.evaluate(()=>api.seek(0))
    if (process.env.PLAYER_SHOTS) await page.locator('#box').screenshot({
      path:join(process.env.PLAYER_SHOTS,'player-'+theme+'.png')
    })
    console.log('layout',width,theme,size)
  }
  await page.locator('[data-cue=endAt]').click()
  assert.equal(await ms(),800)
  await play.click()
  await page.waitForFunction(()=>events.ms.at(-1)>850)
  for (const [key,expected] of [['left',[1,0]],['right',[0,1]],['mix',[.5,.5]]]) {
    await page.locator('button[data-mode='+key+']').click()
    assert.deepEqual(await page.evaluate(()=>gains.map(n=>n.gain.value)),expected)
    assert.equal(await play.getAttribute('aria-label'),'暂停')
  }
  // 在仅左路、仅右路有信号的区间检查音频图的实际波形，防止界面切换而输出不变。
  const level=async (mode,at)=>{
    await page.locator('button[data-mode='+mode+']').click()
    await page.evaluate(offset=>api.seek(offset,true),at)
    await page.waitForFunction(offset=>events.ms.at(-1)>offset+90,at)
    return page.evaluate(()=>{
      const samples=new Float32Array(512)
      contexts.at(-1).meter.getFloatTimeDomainData(samples)
      return Math.max(...samples.map(Math.abs))
    })
  }
  for (const [mode,at,audible] of [
    ['left',280,true],['right',280,false],['right',1200,true],['left',1200,false],['mix',1200,true]
  ]) {
    const signal=await level(mode,at)
    assert.equal(signal>.01,audible,mode+' '+at+' ms '+signal)
  }
  await page.locator('.ap-speed').selectOption('2')
  assert.equal(await page.evaluate(()=>contexts.at(-1).latest.playbackRate.value),2)
  await play.click()
  assert.equal(await play.getAttribute('aria-label'),'播放')
  await page.locator('.ap-turn').selectOption('2')
  assert.equal(await ms(),2200)
  assert.deepEqual(await page.evaluate(()=>events.turn),[2])
  assert.ok(await page.locator('[data-cue=ackAt]').isDisabled())
  await page.locator('.ap-range').selectOption('question')
  await page.locator('.ap-replay').click()
  await page.waitForFunction(()=>events.ms.at(-1)===2800 && document.querySelector('.ap-play').ariaLabel==='播放')
  await page.locator('.ap-loop').click()
  const begin=await page.evaluate(()=>events.ms.length)
  await page.locator('.ap-replay').click()
  await page.waitForFunction(first=>{
    const times=events.ms.slice(first)
    return times.filter((t,i)=>i>0 && times[i-1]-t>300).length>=2
  },begin)
  assert.ok(await page.evaluate(first=>events.ms.slice(first).every(t=>t>=2200&&t<=2800),begin))
  await play.click()
  assert.ok(await ms()>=2200&&await ms()<=2800)
  await page.locator('.ap-loop').click()
  const slider=page.getByRole('slider')
  await slider.press('Home')
  await slider.press('ArrowRight')
  assert.equal(await ms(),250)
  const rect=await slider.boundingBox()
  for (const select of [false,true]) {
    if (select) await page.keyboard.down('Shift')
    await page.mouse.move(rect.x+rect.width*.25,rect.y+12)
    await page.mouse.down()
    await page.mouse.move(rect.x+rect.width*.5,rect.y+15,{steps:6})
    await page.mouse.up()
    if (select) await page.keyboard.up('Shift')
    assert.ok(Math.abs(await ms()-(select?1000:2000))<12)
  }
  assert.equal(await page.locator('.ap-range').inputValue(),'custom')
  await page.evaluate(()=>api.focusTurn({turn:2,startAt:3100,endAt:3450,range:true}))
  await page.locator('.ap-replay').click()
  await page.waitForFunction(()=>events.ms.at(-1)===3450)
  await page.evaluate(()=>api.seek(1000,true))
  await page.waitForFunction(()=>events.ms.at(-1)>1050&&events.ms.at(-1)<2000)
  await page.evaluate(()=>api.dispose())
  await page.waitForFunction(()=>contexts.every(c=>c.state==='closed'))
  assert.equal(await page.locator('.atd-player').count(),0)
  const recording='api/recording/12345678-abcd-1234-abcd-123456789abc.wav'
  await page.evaluate(path=>{mount(path);api.seek(1234)},recording)
  await ready()
  assert.equal(await ms(),1234)
  assert.deepEqual(reads.at(-1),[recording,'1'])
  for (const path of ['archive/audio/mono.wav','archive/audio/bad.wav','https://example.invalid/file.wav']) {
    await page.evaluate(path=>mount(path),path)
    await page.locator('.ap-failed').waitFor()
    assert.ok(await play.isDisabled())
  }
  assert.equal(reads.length,4)
  await page.evaluate(path=>{
    mount('archive/audio/bad.wav')
    const stale=api
    mount(path)
    api.seek(1300)
    stale.seek(2500,true)
    stale.dispose()
  },recording)
  await ready()
  assert.equal(await ms(),1300)
  assert.equal(await play.getAttribute('aria-label'),'播放')
  assert.ok(await page.evaluate(()=>contexts.every(c=>c.state==='closed')))
  assert.deepEqual(errors,[])
  console.log('OK - stereo, time, turn, rate, loop, keyboard, drag, dispose, protected GET and decode failures')
} finally {
  await browser.close()
}
