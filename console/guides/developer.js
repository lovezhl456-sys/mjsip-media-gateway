import {esc,icon} from '../app/view.js'
import {catalog} from './catalog.js'
import {releases} from './releases.js'
import {reference,bindReference} from './reference.js'

const tabs={start:'快速上手',api:'接口参考',provider:'接入插件',releases:'公开版本'}
const base='https://github.com/lovezhl456-sys/mjsip-media-gateway'
function snippet(title,command){
  return `<figure class="guide-command"><figcaption>${esc(title)}
    <button type="button" class="btn" data-copy-code>${icon('copy',14)}复制</button></figcaption>
    <pre><code>${esc(command)}</code></pre></figure>`
}

function start(){
  return `<div class="dev-read">
    <article class="panel dev-prose">
      <h2>接通第一通电话</h2>
      <p>用临时分机 9901 发送两段不同音调，检查接听、双向音频、打断和挂断。命令只在独立项目的终端运行，不占用日常分机。</p>
      <h3>首次从源码运行</h3>
      <p>在包含 first-call 脚本的工程里，准备 JDK 21、Maven 3.9、Python 3.12、Git、Bash 和 tar。首次下载公开依赖需要联网。</p>
      ${snippet('在网关根目录运行','PYTHON=python3.12 ./scripts/first-call')}
      <h3>已有匹配的网关 JAR</h3>
      <p>使用现有制品直接回环。没有云端调用，也不需要模型凭据、音频设备或数据库。</p>
      ${snippet('使用已有制品','./scripts/quickstart --jar target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar')}
      <h3>在哪一步排查</h3>
      <dl class="dev-fields">
        <dt>下载依赖</dt><dd>先核对终端的 Maven 和 JDK 版本，再查看日志中失败的仓库地址。缓存目录默认为 .m2/repository。</dd>
        <dt>呼叫超时</dt><dd>查看日志末尾的服务就绪状态。确认本机回环地址可以使用临时 TCP 和 UDP 端口。</dd>
        <dt>没有音调</dt><dd>先验证默认分机。若只有插件失败，检查回调采样率、打断代次和实际输出。</dd>
      </dl>
    </article>
    <aside class="panel dev-prose">
      <h2>通过条件</h2><p>脚本自动识别声音。以下为期望值。</p>
      <ol class="dev-steps">
        <li><b>收到 500 Hz 音调</b><p>echo500 至少 8 帧</p></li>
        <li><b>打断当前播放</b><p>generation 从 1 增至 2</p></li>
        <li><b>收到 1,000 Hz 音调</b><p>echo1000 至少 8 帧</p></li>
        <li><b>关闭并释放</b><p>remaining 为 0</p></li>
      </ol>
      <p>达到帧数阈值后即停止计数，不能由此推算丢包率。</p>
      <a class="text" href="#developer/api?q=interrupt">查看打断接口 ${icon('next',14)}</a>
    </aside></div>`
}

function provider(){
  const config='gateway:\n  routing:\n    routes:\n      "9907":\n        backend: demo-echo\n        options:\n          profile: echo'
  return `<div class="dev-read"><article class="panel dev-prose">
    <h2>为一个号码绑定独立后端</h2>
    <p>先在 <a class="text" href="#developer/start">9901 完成默认回环</a>。下面的命令从当前网关编译独立的示例 JAR，在临时进程创建 9907，结束后自动回收。</p>
    ${snippet('一条命令验证插件','PYTHON=python3.12 ./scripts/quickstart --plugin')}
    <h3>注册与绑定</h3>
    <p>参考 examples/echo-provider。实现 <code>SpeechBackendProvider</code> 并通过 Spring 自动配置注册。<code>id()</code> 返回稳定名称。<code>bind(Route)</code> 在接收通话前校验分机选项。</p>
    ${snippet('示例路由 · 仅用于隔离分机',config)}
    <h3>处理本通音频</h3>
    <p>每次 <code>open(Call)</code> 新建后端。<code>accept</code> 只做快速处理，沿用采样率和代次。<code>interrupt</code> 取消旧任务。<code>close</code> 释放单通资源。需要确认实际发送时检查媒体发送回执。</p>
    </article><aside class="panel dev-prose">
      <h2>接入检查</h2>
      <ol class="dev-steps">
        <li><b>名称唯一</b><p>使用小写字母开头，不占用内置模式名称。</p></li>
        <li><b>单一路由</b><p>mode 和 backend 二选一。插件选项只放在 options 中。</p></li>
        <li><b>取消与回收</b><p>两段音调均接收，providerClosed 为 1，会话清零。</p></li>
      </ol>
      <h3>处理保持与接入失败</h3>
      <p>切代回调在返回前同步调用一次。保持和恢复只切换本通状态。通知失败后可能以新代次再次恢复。控制台按命令号查失败阶段，再按新代次查首帧。</p>
      <p>指标查询与关闭可能并发，返回只读快照。单独注册 TtsProvider 不会接管播放。</p>
      <a class="text" href="#developer/api?q=静音">核对呼控参数和错误回执</a>
      <h3>仅观察输入时</h3>
      <p>选择 ASR、EOU 或 TEN 旁路。每个观察者最多积压 16 帧，拥堵时丢最旧帧。需要完整音频时使用主后端。</p>
    </aside></div>`
}

function versions(){
  const link=(path,label)=>`<a class="text" href="${base}/${path}" target="_blank" rel="noreferrer">${esc(label)} ${icon('external',13)}</a>`
  return `<section class="panel dev-prose dev-releases"><h2>公开版本记录</h2>
    <p>按公开标签整理，列出每段历史的作者和共同作者。<a class="text" href="#status">本机运行状态</a> 单独核对。</p>
    ${releases.map(item=>`<article>
      <div class="dev-release-id"><b>${esc(item.tag)}</b><time>${esc(item.date)}</time></div>
      <div><h3>${esc(item.title.split(' · ').slice(1).join(' · ')||item.title)}</h3>
      ${Object.entries(item.highlights).map(([kind,text])=>`<p><b>${({feature:'功能',fix:'修复',migration:'使用与迁移'})[kind]}</b>　${esc(text)}</p>`).join('')}
      <p>贡献者　${esc(item.contributors.join('、'))}　·　${esc(Object.entries(item.categories).map(([key,n])=>key+' '+n).join('、'))}</p>
      <div class="actions">${link('releases/tag/'+item.tag,'发布说明')}${link('tree/'+item.tag,'查看源码')}${link('commit/'+item.commit,item.commit.slice(0,12))}</div>
      </div></article>`).join('')}
  </section>`
}

export function developerView(section){
  const current=Object.hasOwn(tabs,section)?section:'api'
  const ws=catalog.routes.filter(r=>r.verb==='WS').length
  const content={api:reference,start,provider,releases:versions}[current]()
  return `<section class="guide dev-docs">
    <div class="heading"><div><h1>开发文档</h1>
      <p>${catalog.routes.length-ws} 个 HTTP 接口　·　${ws} 个 WebSocket 地址　·　${Object.keys(catalog.events).length} 类控制消息</p>
    </div><div class="actions">
      <button type="button" class="btn" data-copy-url>${icon('link',16)}复制链接</button>
      <a class="btn" href="#deployment">${icon('book',16)}部署指南</a>
      <a class="btn" href="#architecture">${icon('network',16)}系统架构</a>
    </div></div>
    <div class="guide-tools"><div class="guide-switch" role="group" aria-label="文档栏目">
      ${Object.entries(tabs).map(([key,name])=>`<a href="#developer/${key}"${current===key?' aria-current="page"':''}>${name}</a>`).join('')}
    </div><span class="guide-hint">${icon('info',16)}只读说明，示例不会在此页面执行</span></div>${content}
  </section>`
}

export function mount(main,section,toast){
  main.innerHTML=developerView(section)
  const root=main.querySelector('.dev-docs')
  if(root.querySelector('#api-query'))bindReference(root)
  root.addEventListener('click',async event=>{
    const button=event.target.closest('[data-copy-url],[data-copy-code],[data-copy-text]')
    if(!button)return
    const value=button.hasAttribute('data-copy-url')?location.href:
      button.dataset.copyText||button.closest('figure')?.querySelector('code')?.textContent
    if(!value)return
    try{await navigator.clipboard.writeText(value);toast('已复制')}
    catch{toast('无法自动复制，请选择文字手动复制')}
  })
}
