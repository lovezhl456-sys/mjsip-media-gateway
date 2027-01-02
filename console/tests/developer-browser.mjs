// 只服务当前检出的静态文件，任何数据接口或外部请求都会令用例失败。
import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {readFile} from 'node:fs/promises'
import {catalog} from '../guides/catalog.js'

const {chromium}=createRequire(import.meta.url)(process.env.PLAYWRIGHT_MODULE||'playwright')
const browser=await chromium.launch({headless:true,executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH})
const start='http://127.0.0.1:18888/voice-center/'
const media={html:'text/html',js:'text/javascript',css:'text/css',svg:'image/svg+xml'}
try {
  for(const colorScheme of ['light','dark']){
    const page=await browser.newPage({viewport:{width:1366,height:768},colorScheme})
    page.setDefaultTimeout(4500)
    const errors=[],copies=[]
    page.on('pageerror',e=>errors.push(e.message))
    page.on('console',msg=>{if(msg.type()==='error')errors.push(msg.text())})
    await page.exposeFunction('copyTest',value=>{copies.push(value)})
    await page.addInitScript(()=>{
      Object.defineProperty(navigator,'clipboard',{value:{writeText:text=>window.copyTest(text)}})
    })
    await page.route('**/*',async route=>{
      const url=route.request().url()
      const path=url.slice(start.length)||'index.html'
      if(url.startsWith(start)&&/^(?:index\.html|[a-z-]+\/[a-z-]+\.(?:css|js|svg))$/.test(path)){
        const body=await readFile(new URL('../'+path,import.meta.url))
        return route.fulfill({body,contentType:media[path.split('.').pop()]})
      }
      errors.push('意外请求 '+url)
      return route.abort()
    })
    try {
      await page.goto(start+'#developer')
      const search=page.getByRole('searchbox',{name:'搜索接口'})
      await search.waitFor()
      assert.equal(await page.locator('html').getAttribute('data-theme'),colorScheme)
      assert.equal(await page.locator('.dev-endpoint').count(),catalog.routes.length)
      for(const width of [1060,1141,1280,1366,1391,1440,1491,1920]){
        await page.setViewportSize({width,height:850})
        const fit=await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth&&
          document.querySelector('.header').scrollWidth<=document.querySelector('.header').clientWidth)
        assert.ok(fit,'导航溢出 '+width)
      }
      await page.keyboard.press('/')
      assert.ok(await search.evaluate(el=>el===document.activeElement))
      await search.fill('transcript')
      await search.press('Enter')
      const expanded=page.locator('details[open]')
      assert.match(await expanded.innerText(),/session_id.*sessionId/s)
      await expanded.getByRole('button',{name:'复制路径'}).click()
      await page.getByRole('button',{name:'复制链接'}).click()
      await page.reload()
      await search.waitFor()
      assert.equal(await search.inputValue(),'transcript')
      assert.equal(await page.locator('.dev-endpoint').count(),1)
      await search.press('Escape')
      await page.getByRole('button',{name:/通话控制/}).click()
      await page.locator('#api-verb').selectOption('POST')
      assert.equal(await page.locator('.dev-endpoint').count(),3)
      await search.fill('missing-action')
      await page.getByRole('button',{name:'显示全部接口'}).click()
      assert.equal(await page.locator('.dev-endpoint').count(),catalog.routes.length)
      for(const word of ['按键','转写','DTMF']){
        await search.fill(word)
        await search.press('Enter')
        assert.match(await expanded.locator('summary').innerText(),/sessions\/\*\/media/)
      }
      for(const [word,action] of [['静音','setMute'],['转接','requestTransfer'],['暂停播放','pausePlayback'],
          ['桥接','bridge'],['解桥','unbridge'],['挂断','hangup'],['播放暂停','pausePlayback']]){
        await search.fill(word)
        await search.press('Enter')
        assert.match(await expanded.locator('summary').innerText(),/operations\/command/)
        const chosen=expanded.locator('[data-api-action][aria-pressed=true]')
        assert.equal(await chosen.getAttribute('data-api-action'),action)
        assert.equal(await expanded.locator('[data-api-action]').count(),12)
        const json=JSON.parse(await expanded.locator('.dev-wire figure').first().locator('pre code').innerText())
        assert.deepEqual(json,catalog.commands.items[action].request)
        assert.equal(await expanded.locator('.dev-errors dt').count(),4)
      }
      await expanded.locator('[data-api-action=setMute]').click()
      assert.match(await expanded.locator('.dev-sample').innerText(),/input.*output/)
      await expanded.getByRole('button',{name:'复制请求'}).click()
      assert.deepEqual(JSON.parse(copies.pop()),catalog.commands.items.setMute.request)
      for(const width of [1060,1366,1920]){
        await page.setViewportSize({width,height:850})
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth&&
          [...document.querySelectorAll('.dev-wire pre')].every(n=>n.scrollWidth<=n.clientWidth+1)))
      }
      await page.getByRole('link',{name:'快速上手'}).click()
      await page.locator('[data-copy-code]').first().click()
      await page.getByRole('link',{name:'接入插件'}).click()
      await page.locator('[data-copy-code]').first().click()
      await page.getByRole('link',{name:'公开版本'}).click()
      await page.locator('.dev-releases').waitFor()
      assert.ok(await page.locator('.dev-releases article').count()>=3)
      assert.deepEqual(copies,['/v1/sessions/*/media',start+'#developer/api?q=transcript',
        'PYTHON=python3.12 ./scripts/first-call','PYTHON=python3.12 ./scripts/quickstart --plugin'])
      assert.deepEqual(errors,[])
      console.log('开发文档通过',colorScheme)
    }finally{await page.close()}
  }
}finally{await browser.close()}
