import {esc,icon,options,dateTime,empty} from '../app/view.js'
import {actions,describe,key,live,short,timeline} from './timeline.js'
import {policies} from './policy.js'
import {quality,samplingInfo} from './quality.js'
import {command,receipt} from './command.js'
import {checkAudio,rtcCard} from './rtc.js'

const modes={active:'语音服务',transferring:'保持中 / 待接听',held:'本地保持',playing:'提示播放',bridged:'桥接中',ending:'挂机中'}
const title=l=>short(l.callId)+' · '+l.leg
const tab=(name,text,current)=>`<button data-tab="${name}" class="btn ${name===current?'selected':'plain'}" aria-pressed="${name===current}">${text}</button>`
const cmd=(name,txt,disabled=false,cls='')=>`<button data-cmd="${name}" class="btn ${cls}" ${disabled?'disabled':''}>${txt||actions[name]}</button>`

async function request(path,data,ticket){
 const headers={'X-Voice-Console':'1'}
 if(data)Object.assign(headers,{'X-Voice-Operation':ticket,'Content-Type':'application/json'})
 const response=await fetch('api/operations/'+path,{headers,method:data?'POST':'GET',body:data?JSON.stringify(data):undefined,
   mode:'same-origin',cache:'no-store',signal:AbortSignal.timeout(6000)})
 const body=await response.json().catch(()=>null)
 if(!response.ok||!body)throw Error(body?.error||'日常程序暂不可用，请查看运行状态。')
 return path==='command'?receipt(body,data.commandId):body
}

function controls(data,line,prompt,peer){
 const c=line.controls,active=c.mode==='active',playing=!!c.playId,hold=c.mode==='held',bridged=c.mode==='bridged'
 const peers=data.lines.filter(l=>key(l)!==key(line)&&(bridged?l.controls.bridgeId===c.bridgeId:l.controls.mode==='active'))
 const muted=c.muteInput||c.muteOutput
 const select=`<select name="peer" aria-label="选择对端" ${peers.length&&active?'':'disabled'}>${options(peers.length?peers.map(l=>[key(l),title(l)]):[['','无可用对端']],peer)}</select>`
 return `<section class="op-controls panel">
  <div class="op-head"><div class="op-buttons"><strong class="op-live">●　${c.paused?'已暂停':modes[c.mode]}</strong>
  <select aria-label="选择控制的通话腿" name="line">${options(data.lines.map(l=>[key(l),title(l)]),key(line))}</select>
  <small>代次 ${c.generation} · 收包 ${c.received>=0?c.received:'—'} ${c.playId?' · 已发 '+(c.positionMs/1000).toFixed(2)+' 秒':''}</small>${samplingInfo(line,true)}</div>
  <div class="op-buttons">${cmd('hangup','挂断本腿',false,'danger')}${bridged?cmd('all','结束双方',false,'danger'):''}</div></div>
  <div class="op-buttons"><b>提示</b>
   <select aria-label="登记提示" name="clip">${options(data.prompts.map(p=>[p.id,p.label+' · '+(p.durationMs/1000).toFixed(1)+' 秒']),prompt)}</select>
   ${cmd('play',playing?'替换播放':'播放',(!active&&!playing)||muted,'primary')}
   ${cmd(c.paused?'resumePlayback':'pausePlayback',c.paused?'继续':'暂停',!playing)}
   ${playing?cmd('enqueue','排队 '+c.waiting+'/3',c.waiting>=3):''}
   ${cmd('stop','停止',!playing)}
   <small>仅向当前腿播放，旧播报会被中断</small>
  </div>
  <div class="op-buttons"><b>通话</b>
   ${cmd(hold?'resumeCall':'hold','',(!active&&!hold&&!playing)||muted)}
   ${cmd('input',c.muteInput?'恢复输入':'输入静音',!active&&!bridged,c.muteInput?'selected':'')}
   ${cmd('output',c.muteOutput?'恢复输出':'输出静音',!active&&!bridged,c.muteOutput?'selected':'')}
   <small>输入指该腿说话，输出指该腿听到的声音。按键独立处理。</small>
  </div>
  <div class="op-buttons"><b>接续</b>
   ${line.attemptId&&!bridged?cmd('cancelTransfer'):cmd('requestTransfer','',!data.seats||(!active&&!playing)||muted)}
   ${select}${bridged&&line.attemptId?cmd('releaseSeat','结束人工并恢复'):cmd(bridged?'unbridge':'bridge','',!peers.length||(!active&&!bridged)||!!line.attemptId||(!bridged&&muted)||!!(bridged&&peers[0]?.attemptId))}
   <small>${!data.seats?'人工坐席未配置。':''}手动解桥后双方恢复原流程。</small>
  </div>
 </section>`
}

function callList(data,selected){
 return `<aside class="op-rail panel"><div class="op-head"><h3>近期来电</h3><span>${data.calls.length}</span></div>
 <div class="op-history">${data.calls.map(h=>`<button data-call="${esc(h.id)}" aria-current="${h.id===selected}">
 <strong>${dateTime(h.started)}<span class="${live(h)?'op-live':''}">${live(h)?'在通':h.legs.length+' 腿'}</span></strong>
 <small>${esc(short(h.id))}　${esc(describe(h.state))}${h.lost?' · 缺口':''}</small></button>`).join('')||'<p>开始通话后会显示信令。</p>'}</div>
 </aside>`
}

export function attach(root,{toast,launchTest,onLines},params){
 let current=params.get('call'),tabId=['buffers','quality'].includes(params.get('tab'))?params.get('tab'):'calls',data,detail,filter='all',leg='',lineId='',clip='',peer=''
 let stopped=false,pending=false,requestId=0,reading=0,timer,expire=0,pinned=!!current
 let probe=null,checkState={}
 const zone=document.createElement('div')
 zone.className='op-root'
 root.replaceChildren(zone)
 zone.innerHTML=empty('正在连接日常程序','读取在通电话和近期信令…')
 const findLine=()=>data.lines.find(l=>key(l)===lineId)
 function paint(){
   const selected=document.activeElement
   const focus=zone.contains(selected)?['name','data-cmd','data-tab','data-leg','data-filter','data-call','data-rtc'].find(k=>selected.hasAttribute(k)):null
   const previous=['.op-scroll','.op-history','.op-legs'].map(selector=>{
     const panel=zone.querySelector(selector)
     return {selector,top:panel?.scrollTop||0,left:panel?.scrollLeft||0}
   })
   const line=findLine()
   const h=data.health
   zone.innerHTML=`<div class="heading"><div class="op-buttons"><h1>通话控制</h1>${tab('calls','转接与信令',tabId)}${tab('quality','音频质量',tabId)}${tab('buffers','媒体缓冲',tabId)}</div>
    <div class="op-buttons"><small>${data.lines.length} 条可控通话腿</small><button class="btn" data-reload>${icon('refresh',15)}刷新</button></div></div>
    ${h.writeError||h.missed?`<div class="notice warn">${h.writeError?'本机存储写入异常。':''}本次启动有 ${h.missed} 条采集缺口。</div>`:''}
    ${tabId==='buffers'?policies(data.policies,data.media):tabId==='quality'?`<div class="op-grid">${callList(data,current)}<div class="op-body">${quality(data,detail,rtcCard(data.media?.rtc,checkState))}</div></div>`:`<div class="op-grid">
      ${callList(data,current)}<div class="op-body">
       ${line?controls(data,line,clip,peer):`<section class="op-prompt panel"><div><h3>${data.lines.length?'正在查看历史记录':'当前没有可控制的电话'}</h3>
       <p>${data.lines.length?'切换到正在通话的线路后可以操作。':'可拨 9988 体验剧本，收起通话窗口后在此控制。'}</p></div>
       <button class="btn" data-start>${data.lines.length?'查看在通电话':'试拨 9988'}</button></section>`}
       <section class="panel op-timeline">${detail?timeline(detail,leg,filter):empty('暂无关联信令',current?'早期电话或超过保留上限的记录可能没有信令。':'接通后将按时间展示各次尝试、桥接和媒体回执。')}</section>
      </div></div>`}`
   for(const {selector,top,left} of previous)zone.querySelector(selector)?.scrollTo(left,top)
   const next=focus&&zone.querySelector('['+focus+'="'+CSS.escape(selected.getAttribute(focus))+'"]')
   if(next instanceof HTMLElement)next.focus({preventScroll:true})
 }
 async function refresh(background=false){
   // 手动切换可以取代旧请求，后台轮询必须等当前读完，不能让页面停在旧页签。
   if(stopped||pending||background&&(reading||document.hidden||tabId==='buffers'||zone.querySelector('select:focus')))return
   const id=++requestId
   reading=id
   try{
     const next=await request('workspace')
     if(stopped||id!==requestId)return
     const selected=next.calls.find(h=>h.id===current||h.legs.some(l=>l.journal===current))
     const active=!pinned&&next.lines.length&&!live(selected||{legs:[]})?next.lines[0].callId:null
     const recent=!pinned&&tabId==='quality'&&!active?next.calls.find(h=>live(h)||h.state==='released'):null
     const call=active||recent?.id||selected?.id||current||next.calls[0]?.id
     const liveLines=next.lines.filter(l=>l.callId===call)
     let view=detail
     const head=next.calls.find(h=>h.id===call)
     if(!head)view=null
     else if(tabId!=='buffers'&&(detail?.head.id!==call||detail?.head.count!==head.count||live(head)||!background))
       view=await request('trace?id='+encodeURIComponent(call))
     if(stopped||id!==requestId)return
     if(background&&view===detail&&!next.lines.length&&!data?.lines.length&&data?.calls.length===next.calls.length&&data?.calls[0]?.id===next.calls[0]?.id&&zone.querySelector('.op-grid'))return
     current=call
     if(!liveLines.some(l=>key(l)===lineId))lineId=liveLines.length?key(liveLines[0]):''
     data=next;detail=view;expire=next.now-Date.now()
     onLines(data.lines.length)
     paint()
   }catch(error){
     if(!stopped&&id===requestId)zone.innerHTML=empty('暂时无法连接通话控制',esc(error.message),'<button class="btn" data-reload>重新连接</button> <a class="text" href="#status">查看运行状态</a>')
   }finally{
     if(reading===id)reading=0
   }
 }
 function remember(){
   const query=new URLSearchParams()
   if(pinned&&current)query.set('call',current)
   if(tabId!=='calls')query.set('tab',tabId)
   history.replaceState(history.state,'','#control'+(query.size?'?'+query:''))
 }
 function choose(id,k=''){
   current=id;pinned=true;lineId=k;leg='';filter='all';detail=null;peer=''
   remember()
   refresh()
 }
 async function change(path,body){
   if(pending||stopped)return
   pending=true;requestId++
   zone.setAttribute('aria-busy','true')
   try{
     const reply=await request(path,body,data.ticket)
     if(!stopped)toast(path==='policy'?'已保存，下次接入时生效':actions[body.action]+' · '+describe(reply.state))
   }catch(error){if(!stopped)toast(error.message)}
   finally{pending=false;zone.removeAttribute('aria-busy');await refresh()}
 }
 async function runCheck(){
   if(probe){probe.abort();return}
   const ticket=data.ticket
   const controller=probe=new AbortController()
   const progress=status=>{
     checkState={running:true,status}
     if(!stopped&&tabId==='quality')paint()
   }
   progress('正在启动合成音…')
   try{
     const result=await checkAudio(body=>request('rtc',body,ticket),data.media.rtc.mode,controller.signal,progress)
     checkState={result}
   }catch(error){
     checkState=controller.signal.aborted?{status:'已取消自检。'}:{error:error.message||'浏览器没有完成连接。'}
   }finally{
     probe=null
     if(!stopped&&tabId==='quality')paint()
   }
 }
 function selectedValue(name){
   const select=zone.querySelector('[name='+name+']')
   return select instanceof HTMLSelectElement?select.value:''
 }
 function execute(name){
   const line=findLine()
   if(!line)return
   if((name==='hangup'||name==='all')&&!window.confirm(name==='all'?'结束桥接双方的电话？':'挂断 '+title(line)+' 这条通话腿？'))return
   const body=command(name,line,{id:crypto.randomUUID(),expiresAt:Date.now()+expire+10000,
     clip:selectedValue('clip'),peer:data.lines.find(l=>key(l)===selectedValue('peer'))})
   if(!body)return
   change('command',body)
 }
 zone.onclick=e=>{
   if(!(e.target instanceof Element))return
   const button=e.target.closest('button')
   if(!button||button.disabled||pending)return
   const d=button.dataset
   if(d.reload!=null)refresh()
   else if(d.rtc!=null)runCheck()
   else if(d.tab){if(d.tab!=='quality')probe?.abort();tabId=d.tab;remember();refresh()}
   else if(d.start!=null){if(data.lines.length)choose(data.lines[0].callId);else launchTest('9988')}
   else if(d.call)choose(d.call)
   else if(d.leg!=null){leg=leg===d.leg?'':d.leg;paint()}
   else if(d.filter){filter=d.filter;paint()}
   else if(d.cmd)execute(d.cmd)
 }
 zone.onchange=e=>{
   const a=e.target
   if(!(a instanceof HTMLInputElement||a instanceof HTMLSelectElement))return
   if(a.name==='profile'){
     const input=a.form?.elements.namedItem('value')
     if(!(input instanceof HTMLInputElement))return
     input.disabled=a.value!=='custom'
     if(!input.disabled)input.focus()
   }else if(a.name==='line')choose(a.value.split('/')[0],a.value)
   else if(a.name==='clip')clip=a.value
   else if(a.name==='peer')peer=a.value
   if(a.tagName==='SELECT')a.blur()
 }
 zone.onsubmit=e=>{
   e.preventDefault()
   const f=e.target
   if(!(f instanceof HTMLFormElement))return
   const fields=new FormData(f)
   const p=data.policies[f.dataset.rule],profile=fields.get('profile')
   change('policy',{revision:p.revision,choice:{route:p.route,transport:p.transport,profile,
     value:profile==='custom'?Number(fields.get('value')):null,
     settings:{pacing:fields.get('pacing')||'inherit',codecs:fields.get('codecs')||'inherit',
       frontend:fields.get('frontend')||'inherit'}}})
 }
 refresh()
 timer=setInterval(()=>refresh(true),1350)
 return ()=>{stopped=true;probe?.abort();clearInterval(timer);zone.remove()}
}
