import {state as s,aggregate,refresh,heartbeat,lookup,revision,getJSON} from './data.js'
import {read,save,download,report} from './storage.js'
import {icon,esc,empty,tool,callLink} from './view.js'
import {statusView} from './status.js'
import {seatStatus,summaryLine} from './status-line.js'
import {defaultFilters,filtered} from '../history/filter.js'
import {historyView,advanced} from '../history/table.js'
import {analysisView} from '../history/analysis.js'
import {comparison,compareView} from '../history/compare.js'
import {inspectCall} from '../trace/session.js'
import {exportCaller} from '../trace/retest.js'
import {slowLimits} from '../domain/diagnosis.js'

const bar=document.getElementById('bar'),main=document.getElementById('main'),modalRoot=document.getElementById('dialog')
if(!(modalRoot instanceof HTMLDialogElement))throw Error('缺少通用对话框')
const dialog=modalRoot
const pages=[['history','calls','通话记录'],['analysis','chart','诊断分析'],['compare','compare','同题对比'],['control','phone','通话控制'],['playbooks','flow','业务剧本'],['status','activity','运行状态'],['deployment','book','部署指南'],['architecture','network','系统架构'],['developer','terminal','开发文档']]
const isGuide=page=>page==='deployment'||page==='architecture'||page==='developer'
let guide,dial,studio,desk,controlledLines=0
function showPlaybookSeat(seat){
 if(screen!=='playbooks'&&screen!=='control')return
 s.seat=seat
 const pill=bar.querySelector('#seat')
 if(pill)pill.innerHTML=seatStatus({seat:screen==='control'&&controlledLines&&seat?.phase==='ready'?{...seat,calls:controlledLines}:seat})
}
function dialButton(label=''){
 return `<button class="btn vt-launch" type="button" data-action="dial" aria-label="语音测试" title="语音测试">${icon('phone',16)}<span>${label||'语音测试'}</span></button>
   <button class="btn square vt-end" data-action="hangup" type="button" title="挂断" aria-label="挂断" ${label?'':'hidden'}>${icon('hangup')}</button>`
}
function updateDial(busy,label){
 const lane=bar.querySelector('.vt-launch span')
 if(lane)lane.textContent=busy?label:'语音测试'
 const hangup=bar.querySelector('.vt-end')
 if(hangup instanceof HTMLElement)hangup.hidden=!busy
}
async function launchTest(number){
 try{
   const {createPanel}=await import('../dial/panel.js')
   dial??=createPanel(document.getElementById('voice-dialog'),updateDial)
   dial.open(number)
 }catch{toast('语音测试加载失败，请刷新页面后重试')}
}
const filters=defaultFilters()
let detail=null,compare=null,screen='history',ticket=0,noticeTimer,lastListY=0,lastCall=null,updating=false
let dark=read('theme',matchMedia('(prefers-color-scheme: dark)').matches?'dark':'light')==='dark'
function header(){
 document.documentElement.dataset.theme=dark?'dark':'light'
 const selected=screen==='call'?'history':screen
 bar.innerHTML=`<div class="header">
   <a class="logo" href="#history"><img src="app/mark.svg" alt="">语音中控</a>
   <nav>${pages.map(([key,ico,name])=>`<a href="#${key}" class="${key===selected?'active':''}" ${key===selected?'aria-current="page"':''}>${icon(ico,17)}${name}</a>`).join('')}</nav>
   <div class="actions"><div id="seat">${isGuide(screen)?'<a class="status" href="#status">9989 状态</a>':seatStatus(s)}</div>
     ${dialButton(dial?.label())}
     ${tool('help','help',isGuide(screen)?'指南说明':'诊断说明','','','plain')}
     ${tool('theme',dark?'sun':'moon',dark?'切换浅色模式':'切换深色模式','','','plain')}
     <a class="btn square plain" href="/" title="总导航" aria-label="总导航">${icon('home')}</a>
   </div></div>`
}
function toast(message){
 const tip=document.getElementById('toast')
 tip.hidden=false;tip.textContent=message
 clearTimeout(noticeTimer)
 noticeTimer=setTimeout(()=>tip.hidden=true,3000)
}
function modal(title,html){
 dialog.innerHTML=`<div class="panel-title"><h2 id="dialog-title">${esc(title)}</h2>${tool('dismiss','close','关闭','','','plain')}</div>${html}`
 dialog.showModal()
}
function help(){
 if(screen==='developer'){
   modal('使用开发文档','<p>接口参考来自网关源码。按 / 搜索地址、中文说明、命令或字段，按回车展开第一条，按 Esc 清除搜索。复制链接会保留当前筛选。</p><p>快速上手和插件示例仅供复制到独立工程运行。本页不会拨号或更改日常线路。</p>')
   return
 }
 if(screen==='control'){
   modal('通话控制与信令','<p>在左侧选择来电。A 是主叫，B1、B2 是每次转接尝试。没有媒体的尝试也保留 SIP 响应。发送回执只能证明本端已发出，网页播放另看设备渲染记录。</p><h3>保持、静音与桥接</h3><p>保持会中断当前语音。暂停仅适用于登记提示。输入静音阻止该腿语音送入识别或对端，按键独立处理。输出静音阻止向该腿播放。录音沿用线路原有设置。两条独立来电解桥后都恢复原流程。</p><h3>媒体缓冲</h3><p>按线路和传输方式选择。保存只影响新通话，选择继承可以恢复原配置。</p>')
   return
 }
 if(screen==='playbooks'){
   modal('业务剧本','<p>选场景调整话术和分支，校验后保存草稿。模拟对话只在内存重演，需点“已播完”模拟最后一帧送达，测试打断可直接输入新内容。</p><h3>测试分机</h3><p>发布或回退只影响之后接入的来电。可通过语音测试拨 9988，用 1 查订单，按 907042# 体验已发货结果，用 2 模拟预约。收号时星号返回，零是数字。已发送的请求需另行核对回执。</p>')
   return
 }
 if(isGuide(screen)){
   modal('使用指南与架构图','<p>部署指南按使用方式区分步骤，核对标记只保存在本浏览器。复制命令后，请在对应工程和终端核对权限与环境。</p><h3>查看组件</h3><p>先看并行调用链，再选组件查看处理条件、相邻组件与源码。通过查找组件定位类名或端口。向下看同一阶段各路在做什么，点击阶段名回到图上。使用 Tab 移动，按回车选择。页面链接会保留当前步骤、节点和场景。</p>')
   return
 }
 modal('如何定位一通电话',`<p>在通话记录里选“慢回答”或“未获正文”，再点一行即可看到对应轮次、证据和建议。有录音时可从问题处复听。按 / 聚焦搜索，Esc 返回列表。</p>
 <h3>正文等待如何计时</h3><p>从来电人最后有声到第一段正文。接收端有明确的正文证据时按实收计时，否则只能按 Java 发出计时。承接语单列。分段图切分同一段实际时间，全链路时序保留并行工作，不将两者相加。灰色表示证据不足。</p>
 <h3>筛选与诊断</h3><p>卡片按来源、日期、搜索和更多筛选统计。慢回答、未获正文、打断可同时出现在一通电话。列表优先显示符合条件的重点轮次。慢回答筛查线在「筛选」中调整，仅供排查。</p>
 <h3>数据范围</h3><p>日常电话不录音，仅展示经遮盖的正式转写和已发分句。中控自检、合成实拨和固定回放来自合成语料，辅助转写可能有误。旧记录从「仅账本」查看。标记、备注只保存在当前浏览器，导出不含对话、备注或音频。</p>`)
}
function locationInfo(){
 const [path,query]=location.hash.slice(1).split('?')
 const [page,id,second]=path.split('/')
 const params=new URLSearchParams(query)
 return {page:page||'history',id,second,topic:params.get('scene'),turn:Number(params.get('turn'))}
}
function rows(){return filtered(s,filters).rows}
function goBack(){
 if(history.state?.origin)history.back()
 else location.hash='history'
}
function openCall(link){
 const origin=location.hash||'#history'
 if(screen==='history')lastListY=window.scrollY
 history.pushState({origin},'',link)
 render(true)
}
async function render(move=false){
 const current=++ticket
 const loc=locationInfo(),last=screen
 detail?.dispose();detail=null;compare=null
 screen=loc.page==='call'||pages.some(([key])=>key===loc.page)?loc.page:'history'
 document.title='语音中控 · '+(pages.find(([key])=>key===screen)?.[2]||'单通诊断')
 header()
 if(dialog.open)dialog.close()
 studio?.detach()
 desk?.();desk=null;controlledLines=0
 if(screen==='control'){
   try{
     const {attach}=await import('../control/desk.js')
     if(ticket!==current)return
     getJSON('seat.json').then(showPlaybookSeat).catch(()=>showPlaybookSeat(null))
     desk=attach(main,{toast,launchTest,onLines(n){controlledLines=n;showPlaybookSeat(s.seat)}},new URLSearchParams(location.hash.split('?')[1]))
     if(move)window.scrollTo(0,0)
   }catch{
     if(ticket===current)main.innerHTML=empty('通话控制暂不可用','请检查站点资源。')
   }
   return
 }
 if(screen==='playbooks'){
   try{
     const {createStudio}=await import('../playbooks/studio.js')
     if(ticket!==current)return
     studio??=createStudio(main,{toast,launchTest,showPlaybookSeat})
     studio.attach(new URLSearchParams(location.hash.split('?')[1]).get('run'))
     if(move)window.scrollTo(0,0)
   }catch{
     if(ticket===current)main.innerHTML=empty('业务剧本暂不可用','请刷新页面并检查站点资源。')
   }
   return
 }
 if(screen==='developer'){
   try{
     const {mount}=await import('../guides/developer.js')
     if(ticket!==current)return
     const focus=main.contains(document.activeElement)
     mount(main,loc.id,toast)
     if(move)window.scrollTo(0,0)
     const link=main.querySelector('.guide-switch [aria-current]')
     if(focus&&link instanceof HTMLElement)link.focus({preventScroll:true})
   }catch{
     if(ticket===current)main.innerHTML=empty('开发文档暂不可用','请核对站点的接口索引与版本记录。','<a class="btn" href="#deployment">返回部署指南</a>')
   }
   return
 }
 if(isGuide(screen)){
   try{
     guide=await import('../guides/guide.js')
     if(ticket!==current)return
     const focus=main.contains(document.activeElement)
     const offset=main.querySelector('.deploy-index')?.scrollTop||0
     main.innerHTML=guide.guideView(loc)
     if(move&&(last!==screen||screen==='deployment'))window.scrollTo(0,0)
     const sidebar=main.querySelector('.deploy-index')
     if(sidebar){
       sidebar.scrollTop=offset
       const selected=sidebar.querySelector('[aria-current]')
       if(selected instanceof HTMLElement&&(selected.offsetTop<sidebar.scrollTop||selected.offsetTop+selected.offsetHeight>sidebar.scrollTop+sidebar.clientHeight))
         sidebar.scrollTop=selected.offsetTop-sidebar.clientHeight/2
     }
     if(focus){
       const active=[...main.querySelectorAll('a[href^="#"]')].filter(a=>a instanceof HTMLAnchorElement).find(a=>a.hash===location.hash)
       const next=active||main
       next.focus({preventScroll:true})
     }
   }catch{
     if(ticket===current)main.innerHTML=empty('说明暂不可用','请核对站点发布清单中的 guides 目录。','<a class="btn" href="#history">返回通话记录</a>')
   }
   return
 }
 if(s.initial){
   main.innerHTML=empty('正在读取通话记录','核对中控状态和本机历史…')
   if(!s.busy)await reload(false,false)
   return
 }
 if(screen==='call'){
   const c=await lookup(s,loc.id)
   if(ticket!==current)return
   if(!c){
     main.innerHTML=empty('未找到这通电话','请核对本机服务、采集范围和链接中的通话 ID。','<a class="btn" href="#history">返回通话记录</a>')
   }else{
    if(c.id!==loc.id)history.replaceState(history.state,'',callLink(c,loc.turn||c.focus))
    lastCall=c.id
    const results=rows()
    const i=results.findIndex(x=>x.c.id===c.id)
    detail=inspectCall(c,loc.turn,s,i<0?[]:[results[i-1],results[i+1]])
   }
 }else if(screen==='analysis'){
   if(filters.source==='ledger')filters.source='traces'
   main.innerHTML=analysisView(s,filters)
 }else if(screen==='status')main.innerHTML=statusView(s)
 else if(screen==='compare'){
   compare=comparison(s.calls,loc.id,loc.second,loc.turn)
   main.innerHTML=compareView(compare)
 }else main.innerHTML=historyView(s,filters)
 if(move)window.scrollTo(0,last==='call'&&screen==='history'?lastListY:0)
 if(screen==='history'&&lastCall){
   const row=main.querySelector('[data-open="'+lastCall+'"]')
   row?.classList.add('last-call')
   if(last==='call'&&row){
     row.querySelector('a')?.focus({preventScroll:true})
     row.scrollIntoView({block:'nearest'})
   }
 }
}
async function reload(more=false,notify=true){
 if(s.busy)return
 const btn=document.querySelector('[data-action=refresh]')
 if(btn instanceof HTMLButtonElement){btn.disabled=true;btn.setAttribute('aria-busy','true')}
 try {
   if(await refresh(s,more)){
    if(isGuide(screen)||screen==='playbooks'||screen==='control')return
    await render()
    if(notify)toast(s.errors.length?'部分数据未能载入，请查看提示':more?'已载入更早的记录':'已更新通话记录')
   }
 }catch{
   if(isGuide(screen)||screen==='playbooks'||screen==='control')return
   if(!s.calls.length)main.innerHTML=empty('暂时无法读取通话','请核对诊断接口和回放文件。','<button class="btn" data-action="refresh">重试</button>')
   else toast('更新失败，已保留上次记录')
 }finally{if(btn instanceof HTMLButtonElement)btn.disabled=false}
}
function filter(patch,move=false){
 Object.assign(filters,{page:1},patch)
 if(screen!=='history'&&screen!=='analysis')location.hash='history'
 else render(move)
}
function changeGroup(a,b,turn){
 history.replaceState(null,'',`#compare/${a}/${b||''}?turn=${turn}`)
 render()
}
function updateNote(id,patch){
 const next={...s.notes,[id]:{...s.notes[id],...patch}}
 if(!next[id].star&&!next[id].note)delete next[id]
 if(!save('notes',next)){toast('浏览器未允许保存本机标记');return false}
 s.notes=next
 return true
}
function note(){
 const id=detail.call.id
 modal('复核备注',`<form id="noteForm" class="fields"><label class="span">仅保存在本机浏览器，请勿填写个人敏感信息。<textarea name="note" maxlength="500" rows="5" placeholder="记录现象、判断或后续处理…">${esc(s.notes[id]?.note)}</textarea></label>
 <div class="span actions"><button type="button" class="btn" data-action="remove-note">移除备注</button><button class="btn primary" type="submit">保存备注</button></div></form>`)
}
function act(a,b){
 if(a?.startsWith('subset-')){filter({subset:a.slice(7)});return}
 if(a?.startsWith('sort-')){const sort=a.slice(5);filter({sort:sort===filters.sort?sort==='time'?'old':'time':sort});return}
 switch(a){
  case 'dial':launchTest();return
  case 'hangup':dial?.hangup();return
  case 'find-component':
   if(screen==='architecture')guide?.searchArchitecture(locationInfo(),modal)
   return
  case 'copy-command':case 'copy-guide':case 'guide-done':
   if(isGuide(screen))guide?.guideAction(b,locationInfo(),main,toast)
   return
  case 'theme':dark=!dark;save('theme',dark?'dark':'light');header();return
  case 'help':help();return
  case 'dismiss':dialog.close();return
  case 'refresh':reload();return
  case 'more':reload(true);return
  case 'reset':dialog.close();filter(defaultFilters());return
  case 'analysis':location.hash='analysis';return
  case 'advanced':modal('更多筛选',advanced(s,filters));return
  case 'star':{
    const id=b.dataset.id
    if(!updateNote(id,{star:!s.notes[id]?.star}))return
    if(detail)detail.star();else render()
    toast(s.notes[id]?.star?'通话已标记':'已取消标记');return
  }
  case 'note':note();return
  case 'caller':{
    b.disabled=true
    exportCaller(detail.call).then(()=>toast('已导出合成来电轨，未发送或创建评测')).catch(()=>toast('无法核对合成音频，未导出')).finally(()=>b.disabled=false)
    return
  }
  case 'remove-note':if(updateNote(detail.call.id,{note:''})){dialog.close();render();toast('备注已移除')}return
  case 'previous':case 'next':filter({page:filtered(s,filters).page+(a==='next'?1:-1)},true);return
  case 'prev-call':case 'next-call':{
    const pair=detail.near[a==='prev-call'?0:1]
    if(pair){history.replaceState(history.state,'',callLink(pair.c,pair.t?.turn));render(true)}
    return
  }
  case 'export-list':{
   const list=rows()
   if(!list.length){toast('没有可导出的记录');return}
   download('voice-diagnosis-'+Date.now()+'.json',list.map(r=>report(r.c,s.threshold)))
   toast('已导出 '+list.length+' 通，未包含对话、备注和录音');return
  }
  case 'export':download('voice-'+detail.call.id+'.json',report(detail.call,s.threshold));toast('已导出诊断数据，未包含对话、备注和录音');return
  case 'sip':case 'copy':{
    const text=a==='sip'?'sip:9989@127.0.0.1:15089':location.href
    if(navigator.clipboard)navigator.clipboard.writeText(text).then(()=>toast(a==='sip'?'已复制日常 SIP 地址':'已复制本轮链接')).catch(()=>toast('请手动复制 '+text))
    else toast('请手动复制 '+text)
    return
  }
  case 'swap':changeGroup(compare.right.id,compare.left.id,compare.which);return
  case 'back':goBack();return
  default:detail?.act(b)
 }
}
document.addEventListener('click',e=>{
 const target=e.target
 if(!(target instanceof Element))return
 if(target.closest('#player,.pb-studio,.op-root,.dev-docs'))return
 if(target.closest('#voice-dialog')&&!target.closest('a[href^="#call/"]'))return
 const a=target.closest('a[href^="#call/"]')
 if(a&&!e.ctrlKey&&!e.metaKey&&!e.shiftKey){e.preventDefault();openCall(a.getAttribute('href'));return}
 if(!e.ctrlKey&&!e.metaKey&&!e.shiftKey&&target.closest('.arch-section tbody a'))window.scrollTo(0,0)
 const button=target.closest('button')
 if(button){
   const d=button.dataset
   if(button.disabled||button.type==='submit'&&button.form)return
   if(d.page){filter({page:Number(d.page)},true);return}
   if(d.drill){
     filters.subset=d.drill==='phase'?'slow':'missing'
     Object.assign(filters,{kind:'',phase:'',[d.drill]:d.key,page:1})
     location.hash='history';return
   }
   act(d.action,button);return
 }
 const tr=target.closest('[data-open]')
 if(tr&&!window.getSelection()?.toString())openCall(tr.querySelector('a').getAttribute('href'))
})
document.addEventListener('input',e=>{
 if(!(e.target instanceof HTMLInputElement)||e.target.id!=='search')return
 if(e instanceof InputEvent&&e.isComposing)return
 const {value,selectionStart,selectionEnd}=e.target
 filter({query:value})
 const el=document.getElementById('search')
 if(!(el instanceof HTMLInputElement))return
 el.focus({preventScroll:true});el.setSelectionRange(selectionStart,selectionEnd)
})
document.addEventListener('change',e=>{
 if(!(e.target instanceof HTMLSelectElement||e.target instanceof HTMLInputElement))return
 if(e.target.closest('dialog,#player,.pb-studio,.op-root'))return
 const {name,value}=e.target
 if(!name)return
 if(name==='date'&&value==='custom'){
   modal('选择日期与筛选条件',advanced(s,filters));e.target.value=filters.date;return
 }
 if(name==='stage'){detail?.filter(value);return}
 if(compare){
   const {left,right,which}=compare
   if(name==='group')changeGroup(value,'',1)
   if(name==='left')changeGroup(value,right.id===value?left.id:right.id,which)
   if(name==='right')changeGroup(left.id,value,which)
   if(name==='which')changeGroup(left.id,right.id,Number(value))
   return
 }
 if(name==='source')filter({source:value,subset:'all',kind:'',phase:'',scale:'',model:'',release:'',audio:'',codec:''})
 else if(name==='date')filter({date:value,start:'',end:''})
 else if(name==='size')filter({size:Number(value)},true)
 else if(name==='sort')filter({sort:value})
})
dialog.addEventListener('submit',e=>{
 e.preventDefault()
 const form=e.target
 if(!(form instanceof HTMLFormElement))return
 const data=Object.fromEntries(Array.from(new FormData(form),([name,value])=>[name,String(value)]))
 if(form.id==='noteForm'){
    if(updateNote(detail.call.id,{note:data.note.trim()})){dialog.close();render();toast('备注已保存到本机')}
 }else if(form.id==='filters'){
   if(data.start&&data.end&&data.start>data.end){
    const end=form.elements.namedItem('end')
    if(!(end instanceof HTMLInputElement))return
    end.setCustomValidity('结束日期不得早于开始日期');end.reportValidity()
    form.oninput=()=>end.setCustomValidity('');return
   }
   const limit=Number(data.threshold);delete data.threshold
   if(slowLimits.includes(limit)&&limit!==s.threshold){
     s.threshold=limit;save('threshold',limit);aggregate(s)
   }
   if(data.start||data.end)data.date='custom'
   else if(filters.date==='custom')data.date='all'
   dialog.close();filter(data)
 }
})
document.addEventListener('keydown',e=>{
 if(!(e.target instanceof Element))return
 if(dialog.open||document.querySelector('#voice-dialog[open]')||e.defaultPrevented||e.isComposing||e.ctrlKey||e.metaKey||e.altKey)return
 if(screen==='history'&&['ArrowUp','ArrowDown'].includes(e.key)&&!e.target.closest('input,select,textarea,button')){
   const list=Array.from(document.querySelectorAll('[data-open] .dt')).filter(el=>el instanceof HTMLElement)
   if(!list.length)return
   e.preventDefault()
   const i=list.findIndex(el=>el===document.activeElement)
   list[Math.max(0,Math.min(list.length-1,i<0?0:i+(e.key==='ArrowUp'?-1:1)))].focus()
   return
 }
 if(e.key==='Escape'&&detail)goBack()
 if(e.key==='/'&&screen==='developer'&&!e.target.closest('input,select,textarea')){
   const input=document.getElementById('api-query')
   if(input){e.preventDefault();input.focus()}
 }
 if(e.key==='/'&&screen==='history'&&!e.target.closest('input,select,textarea')){
    e.preventDefault();document.getElementById('search')?.focus()
 }
})
window.addEventListener('hashchange',()=>render(true))
window.addEventListener('pagehide',()=>detail?.dispose())
window.addEventListener('pageshow',e=>{if(e.persisted)render()})
async function poll(){
 if((screen==='playbooks'||screen==='control')&&!document.hidden){
   showPlaybookSeat(await getJSON('seat.json').catch(()=>null))
   return
 }
 if(isGuide(screen)||updating||document.hidden||s.busy||s.initial||dialog.open)return
 updating=true
 try {
   const previous=s.live
   await heartbeat(s)
   if(isGuide(screen)||screen==='playbooks'||screen==='control')return
   const seat=document.getElementById('seat')
   if(seat)seat.innerHTML=seatStatus(s)
   const summary=document.getElementById('latest-seat')
   if(summary)summary.innerHTML=summaryLine(s)
   const changed=revision(s.live)!==s.revision||s.live?.pending?.length||Boolean(previous)!==Boolean(s.live)
   if(!dialog.open&&((['history','analysis'].includes(screen)&&!document.activeElement?.closest('input,select')&&filters.page===1&&s.offset<=50&&changed&&(s.live||previous))
       ||detail?.call.status==='live'&&s.live))await reload(false,false)
   else if(screen==='status')main.innerHTML=statusView(s)
 }finally{updating=false}
}
history.scrollRestoration='manual'
render()
setInterval(poll,6000)
document.addEventListener('visibilitychange',()=>{if(!document.hidden)poll()})
