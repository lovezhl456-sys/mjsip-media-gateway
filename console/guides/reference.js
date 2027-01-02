import {catalog} from './catalog.js'
import {choices,commandIndex,commandNames,failures,preferred,sample,selectAction} from './commands.js'
import {icon,esc} from '../app/view.js'

const groups=[...new Set(catalog.routes.map(item=>item.group))]
const verbs=[...new Set(catalog.routes.map(item=>item.verb))]
const body={
  '/v1/operations/command':['CallDesk.Command','CallDesk.Target','CallDesk.Result'],
  '/v1/operations/policy':['BufferPolicies.Change','BufferPolicies.Choice','MediaPolicy','BufferPolicies.Effective'],
  '/v1/operations/workspace':['CallDesk.Line','GatewaySession.Controls'],
  '/v1/operations/trace':['TraceHub.Trace','TraceHub.Head','TraceHub.Branch','TraceHub.Event'],
  '/v1/operations/rtc':['RtcProbe.Request'],
  '/v1/playbooks/{operation}':['Rehearsal.Step','Rehearsal.View'],
  '/v1/sessions/{id}/interrupt':['SessionController.InterruptRequest','GenerationChangedEvent'],
  '/v1/sessions/{id}/translation':['SpeechBackend.TranslationCaption'],
  '/v1/sessions/{id}/live-probe':['SpeechBackend.LiveProbeEvent']
}

function models(route){
  const {path,owner,method}=route
  if(owner==='SessionController'&&['get','list','create'].includes(method))
    return [...(method==='create'?['SessionController.CreateSessionRequest']:[]),'SessionSnapshot','SpeechStatus']
  if(owner==='WebSocketConfiguration')return Object.values(catalog.events)
  if(owner==='CallControl'){
    if(method==='accept')return ['CallControl.Claim','CallControl.PairedClaim']
    if(['waiting','incoming'].includes(method))return ['CallControl.Waiting']
    if(['dial','transfer'].includes(method))return ['CallControl.Dial','CallControl.View']
    if(['get','cancel'].includes(method))return ['CallControl.View']
  }
  return body[path]||[]
}

function options(route){
  if(route.owner==='WebSocketConfiguration')return Object.keys(catalog.events)
  if(route.path==='/v1/operations/command')return catalog.actions
  if(route.path==='/v1/playbooks/{operation}')return catalog.operations
  return []
}

const commands='/v1/operations/command'
const entries=catalog.routes.map(route=>{
  const names=models(route),values=options(route)
  const synonyms=route.path===commands?commandIndex:route.owner==='WebSocketConfiguration'?
    '按键 按键收号 收号 数字键 转写 中断 打断 音频帧 媒体连接 语音识别 transcript dtmf':route.path==='/v1/operations/workspace'?
    '指标 音频质量 工作区 采集失败 采样繁忙 静音状态':''
  const index=[synonyms,...Object.values(route),...names,...values,...names.map(name=>catalog.schemas[name])].join(' ').toLowerCase()
  return {route,names,values,index}
})
export function matches(query='',group='',verb=''){
  const terms=query.trim().toLowerCase().split(/\s+/)
  const results=entries.filter(({route,index})=>(!group||route.group===group)&&(!verb||route.verb===verb)&&terms.every(t=>index.includes(t)))
  if(query.trim()&&terms.some(term=>term&&commandNames.includes(term))){
    results.sort((a,b)=>Number(b.route.path===commands)-Number(a.route.path===commands))
  }
  return results
}

const extra={
  create:'同参重试保持 201。使用相同 call_id 更改远端、编码、电话事件、模型采样率或显式会话 ID 会返回 409。先校验参数，再判断能否复用。',
  interrupt:'新代次必须是当前代次加一。外部打断会清空旧音频，不能把迟到的音频改标成新代次。',
  registerWebSocketHandlers:'transcript 兼容期同时提供 session_id 和 sessionId。接收端优先读 session_id。'
}

function detail({route:r,names,values},query){
  const selected=r.path===commands?preferred(query):null
  const note=['SessionController','WebSocketConfiguration'].includes(r.owner)?extra[r.method]:''
  const method=esc(r.verb)
  return `<details class="dev-endpoint">
    <summary><span class="dev-verb dev-${method}">${method}</span>
      <div><code>${esc(r.path)}</code><p>${esc(r.summary.split('。')[0])}</p></div>
      <span class="dev-type">${esc(r.group)}</span>${icon('next',16)}</summary>
    <section>
      <p>${esc(r.summary)}</p>
      <dl class="dev-fields">
        <dt>适用范围</dt><dd>${esc(r.access)}</dd>
        ${r.condition?`<dt>注册条件</dt><dd><code>${esc(r.condition)}</code></dd>`:''}
        <dt>参数</dt><dd>${esc(r.params||'没有额外声明的绑定参数')}</dd>
        <dt>返回</dt><dd><code>${esc(r.result)}</code></dd>
        <dt>处理方法</dt><dd><code>${esc(r.owner+'.'+r.method)}</code></dd>
        ${values.length?`<dt>${r.verb==='WS'?'控制事件':'可用动作'}</dt><dd class="dev-options${selected?' dev-choices':''}">${selected?choices(selected):values.map(v=>`<code>${esc(v)}</code>`).join('')}</dd>`:''}
      </dl>
      ${selected?`<div data-api-sample>${sample(selected)}</div>${failures()}`:''}
      ${note?`<p class="dev-note">${esc(note)}</p>`:''}
      ${names.map(name=>`<div class="dev-model"><b>${esc(name)}</b><code>${esc(catalog.schemas[name])}</code></div>`).join('')}
      <button type="button" class="btn" data-copy-text="${esc(r.path)}">${icon('copy',15)}复制路径</button>
    </section>
  </details>`
}

export function reference(){
  const side=['',...groups].map(g=>`<button type="button" data-api-group="${esc(g)}"><span>${esc(g||'全部接口')}</span><span>${matches('',g).length}</span></button>`).join('')
  return `<div class="dev-layout">
    <aside class="dev-index panel" aria-label="接口分组">
      <h2>按用途查找</h2>${side}
      <div class="dev-keys">${icon('info',16)}<p>按 <kbd>/</kbd> 搜索，回车展开第一条。复制链接可保留筛选条件。</p></div>
    </aside>
    <div class="dev-results panel">
      <div class="dev-bar">
        <label>${icon('search',18)}<input type="search" id="api-query" autocomplete="off" aria-label="搜索接口" placeholder="搜索路径、字段、动作或中文说明"></label>
        <select aria-label="请求方式" id="api-verb">${['',...verbs].map(v=>`<option value="${v}">${v||'全部方式'}</option>`).join('')}</select>
        <button class="btn" type="button" data-reset>重置</button>
      </div>
      <div class="dev-count"><span role="status" aria-live="polite"></span><span>按源码列出，实际可用范围取决于配置与授权</span></div>
      <div id="api-list"></div>
    </div>
  </div>`
}

export function bindReference(root){
  const input=root.querySelector('#api-query'),verb=root.querySelector('#api-verb')
  const params=new URLSearchParams(location.hash.split('?')[1])
  let group=groups.includes(params.get('group'))?params.get('group'):''
  input.value=params.get('q')||''
  verb.value=verbs.includes(params.get('verb'))?params.get('verb'):''
  const list=root.querySelector('#api-list')
  function render(save=true){
    const result=matches(input.value,group,verb.value)
    root.querySelectorAll('[data-api-group]').forEach(b=>b.setAttribute('aria-pressed',String(b.dataset.apiGroup===group)))
    root.querySelector('.dev-count [role=status]').textContent='找到 '+result.length+' 项'
    list.innerHTML=result.length?result.map(item=>detail(item,input.value)).join(''):`<div class="dev-empty"><h2>没有匹配的接口</h2><p>换一个字段名，或清除分组和请求方式。</p><button class="btn" data-reset>显示全部接口</button></div>`
    if(!save)return
    const query=new URLSearchParams()
    if(input.value)query.set('q',input.value)
    if(group)query.set('group',group)
    if(verb.value)query.set('verb',verb.value)
    history.replaceState(history.state,'','#developer/api'+(query.size?'?'+query:''))
  }
  root.addEventListener('click',e=>{
    const choice=e.target.closest('[data-api-action]')
    if(choice){selectAction(root,choice);return}
    const b=e.target.closest('[data-api-group],[data-reset]')
    if(!b)return
    group=b.dataset.apiGroup||''
    if(b.hasAttribute('data-reset')){input.value='';verb.value='';input.focus()}
    render()
    window.scrollTo(0,0)
  })
  input.addEventListener('input',e=>{if(!e.isComposing)render()})
  input.addEventListener('compositionend',()=>render())
  input.addEventListener('keydown',e=>{
    if(e.isComposing)return
    if(e.key==='Escape'&&input.value){e.preventDefault();input.value='';render()}
    if(e.key==='Enter'){
      // 聚焦到 summary 后，浏览器的默认回车动作会再次切换已展开的条目。
      e.preventDefault()
      const first=list.querySelector('details')
      if(first){first.open=true;first.querySelector('summary').focus()}
    }
  })
  verb.addEventListener('change',()=>render())
  render(false)
}
