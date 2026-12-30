import {icon} from '../app/view.js'
import {freshSeat,getJSON} from '../app/data.js'
import {statusName} from '../domain/events.js'
import {BrowserCall} from './session.js'

const clock=ms=>[Math.floor(ms/60000),Math.floor(ms/1000)%60].map(n=>String(n).padStart(2,'0')).join(':')
const ms=v=>Number.isFinite(v)?Math.round(v)+' ms':'—'
const level=v=>Math.min(1,Math.max(0,(20*Math.log10(Math.max(.0001,v))+55)/49))
const meter=(key,name,ico)=>`<div class="vt-meter"><span>${icon(ico,15)}${name}</span>
  <div class="vt-scale"><i data-vt="${key}"></i></div><span data-vt="${key}Count">0 包</span></div>`
const metric=(key,label,title)=>`<div title="${title}"><dt>${label}</dt><dd data-vt="${key}">—</dd></div>`
const template=`<div class="vt-title"><span>${icon('calls',20)}</span><h2 id="vt-title">语音测试</h2>
 <button type="button" class="btn square plain" data-vt="close" aria-label="关闭">${icon('close')}</button></div>
 <form data-vt="form">
 <section class="vt-line">
   <div class="vt-number">
     <label for="vt-number">内部分机</label>
     <input id="vt-number" data-vt="number" name="number" type="tel" inputmode="numeric" required autocomplete="off" pattern="[0-9]{4}" maxlength="4" value="9989">
   </div>
   <div class="vt-phase"><span data-vt="status" role="status" aria-live="polite">正在检查席位</span>
   <time data-vt="timer">00:00</time></div>
 </section>
 <div class="vt-info"><span data-vt="info">单连接 WebSocket · SIP + RTP</span>
 <a class="text" data-vt="manage" href="http://127.0.0.1:8790/#telephone" target="_blank" rel="noopener">管理 9989 ${icon('external',14)}</a></div>
 <div class="vt-levels">
   ${meter('mic','麦克风','mic')}
   ${meter('remote','返听','head')}
 </div>
 <dl class="vt-metrics">
   ${metric('setup','接通耗时','从开始建立 WebSocket 到收到 SIP 200 应答')}
   ${metric('first','下行首包','接通后收到第一个 RTP 包，可能为静音')}
   ${metric('reply','停声到返听','本机按音量估计，包含承接语，不等于正式正文延迟')}
 </dl>
 <div class="vt-quality" data-vt="quality">9989 语音对话 · 9988 剧本测试。建议使用耳机。</div>
 <div data-vt="keys" class="vt-keys" hidden>
  <div role="group" aria-label="通话按键">${Array.from('123456789*0#',k=>`<button type="button" data-digit="${k}" aria-label="按键 ${k}">${k}</button>`).join('')}</div>
  <small>星号返回 · 井号结束收号 · 按键不会显示在记录里</small>
 </div>
 <div class="vt-footer">
   <button data-vt="dial" type="submit" class="btn primary" disabled>${icon('phone',18)}拨打</button>
   <button type="button" data-vt="resume" class="btn" hidden>恢复音频</button>
   <button type="button" data-vt="mute" class="btn" aria-pressed="false" hidden>${icon('mic')}静音</button>
   <button type="button" data-vt="stop" class="btn" hidden>取消</button>
   <a data-vt="detail" class="btn" hidden>查看通话诊断 ${icon('arrow')}</a>
 </div>
 </form>
 <p class="vt-policy" data-vt="policy">拨打会占用 9989 席位并调用 GPT。必要的转写文字会发给模型，原始语音留在本机。停声到返听按音量估算，包含承接语。</p>`

export function createPanel(root,onChange){
 root.innerHTML=template
 const ui=Object.fromEntries([...root.querySelectorAll('[data-vt]')].map(e=>[e.dataset.vt,e]))
 let call,seat,started,ended=false,muted=false,phase='',timer,poll,query=0
 let metrics={}
 const normalPolicy=ui.policy.textContent
 function updateNumber(){
   ui.number.setCustomValidity('')
   ui.policy.textContent=ui.number.value==='9988'?'9988 使用已发布的剧本和本地语音，共用电话席位。请使用模拟数据，接通后可以说话或按键。':normalPolicy
 }
 function press(key){
   if(!ui.keys.hidden&&call)call.key(key)
 }
 ui.keys.addEventListener('click',event=>{
   const key=event.target.closest('[data-digit]')?.dataset.digit
   if(key)press(key)
 })
 root.addEventListener('keydown',event=>{
   if(!ui.keys.hidden&&!event.repeat&&!event.metaKey&&!event.ctrlKey&&!event.altKey&&/^[0-9*#]$/.test(event.key)){
     event.preventDefault()
     press(event.key)
   }
 })
 function elapsed(){return started?clock(performance.now()-started):'00:00'}
 function indicator(label,tone=''){
   ui.status.textContent=label;ui.status.dataset.tone=tone
 }
 function ready(){
   const available=freshSeat(seat)&&seat.phase==='ready'&&!seat.calls
   ui.dial.disabled=!available||!!call
   ui.manage.hidden=!!call||available
   if(call)return
   const label=!freshSeat(seat)?'未取得最新状态':seat.calls?'席位忙':statusName(seat.phase)
   if(!ended)indicator(label,available?'ready':'')
   if(!ended)ui.info.textContent=available?'单连接 WebSocket · SIP + RTP':
     seat?.phase==='stopped'?'请先启动 9989，然后返回这里拨打。':'请在电话管理页检查席位。'
   if(ended&&!available)ui.info.textContent='9989 · '+(seat?.calls&&freshSeat(seat)?'等待席位释放':label)
   if(ended&&available)ui.info.textContent=metrics.codec||'单连接 WebSocket · SIP + RTP'
 }
 async function check(){
   if(call||!root.open)return
   const id=++query
   const current=await getJSON('seat.json').catch(()=>null)
   if(id!==query||call||!root.open)return
   seat=current;ready()
 }
 function volumes(mic=0,remote=0){
   ui.mic.style.transform='scaleX('+level(mic)+')'
   ui.remote.style.transform='scaleX('+level(remote)+')'
 }
 function controls(){
   const busy=!!call
   ui.number.readOnly=busy
   ui.keys.hidden=!busy||phase!=='active'||ui.number.value!=='9988'
   ui.dial.hidden=busy;ui.stop.hidden=!busy
   ui.mute.hidden=!busy||!started||phase==='ending'||phase==='suspended'
   ui.resume.hidden=phase!=='suspended'
   ui.stop.disabled=phase==='ending'
   ui.stop.innerHTML=started?icon('hangup')+'挂断':'取消'
   ui.mute.innerHTML=muted?icon('micOff')+'取消静音':icon('mic')+'静音'
   ui.mute.setAttribute('aria-pressed',String(muted))
   ui.close.setAttribute('aria-label',busy?'收起通话':'关闭')
   ui.close.title=busy?'收起，通话继续':'关闭'
   ui.close.innerHTML=icon(busy?'minimize':'close')
   ui.detail.hidden=busy||!metrics.journal
   if(!ui.detail.hidden)ui.detail.href='#call/'+metrics.journal
   ui.manage.hidden=busy
   onChange(busy,started?elapsed():'连接中')
 }
 function quality(){
   if(!started)return
   const gap=metrics.age>1200?' · 下行中断 '+ms(metrics.age):''
   ui.quality.textContent='播放队列 '+ms(metrics.queueMs)+' · 上行丢弃 '+(metrics.drops||0)+' · 播放欠载 '+(metrics.gaps||0)
     +' · 过期 '+(metrics.stale||0)+' · 清队列 '+(metrics.clears||0)+' 次'+gap
   ui.quality.title='收到上一包距今 '+ms(metrics.age)+'，待发送 '+(metrics.buffer||0)+' 字节，静音补缓冲 '+(metrics.refills||0)+' 次'
 }
 function event(e){
   switch(e.type){
     case 'connecting':indicator('连接中');break
     case 'inviting':indicator('等待接听');break
     case 'connected':
       started=performance.now();phase='active';metrics.journal=e.journal
       metrics.codec=`SIP + RTP · ${e.pt===0?'PCMU':'PCMA'} · 8 kHz · 20 ms`
       ui.setup.textContent=ms(e.setup);ui.info.textContent=metrics.codec
       indicator('通话中','ready');controls();quality()
       timer=setInterval(()=>{ui.timer.textContent=elapsed();onChange(true,elapsed())},500)
       break
     case 'network':
       Object.assign(metrics,e)
       ui.micCount.textContent=e.tx+' 包';ui.remoteCount.textContent=e.rx+' 包'
       ui.first.textContent=ms(e.firstPacket);quality();break
     case 'meters':
       Object.assign(metrics,e)
       volumes(e.mic,e.remote)
       if(e.replyMs!==null)ui.reply.textContent=ms(e.replyMs)
       quality();break
     case 'cleared':metrics.clears=(metrics.clears||0)+1;quality();break
     case 'suspended':phase='suspended';indicator('播放暂停','error');controls();break
     case 'resumed':phase='active';indicator('通话中','ready');controls();break
     case 'end':
       clearInterval(timer)
       ended=true;call=null;phase=''
       if(started)ui.timer.textContent=elapsed()
       volumes();controls()
       indicator(e.error?'未完成':e.message,e.error?'error':'')
       if(e.error)ui.quality.textContent=e.message
       else if(!started)ui.quality.textContent='可以重新拨号。'
       ui.quality.dataset.tone=e.error?'error':''
       ui.dial.disabled=true;check()
       break
   }
 }
 function hangup(){
   if(!call||phase==='ending')return
   phase='ending';indicator('正在结束');controls()
   call.stop()
 }
 ui.number.oninput=updateNumber
 ui.form.onsubmit=e=>{
   e.preventDefault()
   if(call||ui.dial.disabled)return
   const number=ui.number.value
   if(!['9989','9988'].includes(number)){ui.number.setCustomValidity('当前只开放 9989 和 9988 内部分机');ui.number.reportValidity();return}
   metrics={};started=0;ended=false;muted=false;phase='dialing'
   ui.timer.textContent='00:00';ui.quality.dataset.tone=''
   ui.setup.textContent=ui.first.textContent=ui.reply.textContent='—'
   ui.micCount.textContent=ui.remoteCount.textContent='0 包'
   ui.quality.textContent='请允许使用麦克风，接通后可以直接说话。'
   call=new BrowserCall(event)
   indicator('等待麦克风');controls()
   call.start(number)
 }
 ui.mute.onclick=()=>{if(call){muted=!muted;call.mute(muted);controls()}}
 ui.resume.onclick=()=>call?.resume()
 ui.stop.onclick=hangup
 ui.close.onclick=()=>root.close()
 ui.detail.onclick=()=>root.close()
 root.addEventListener('close',()=>{clearInterval(poll);query++})
 window.addEventListener('focus',check)
 window.addEventListener('pagehide',()=>{call?.finish('通话结束');root.close()})
 return {
   open(number){
     if(root.open)return
     if(!call&&number){ui.number.value=number;updateNumber()}
     root.showModal()
     if(!call){ui.number.focus();ui.number.setSelectionRange(ui.number.value.length,ui.number.value.length);ui.dial.disabled=true;check()}
     clearInterval(poll);poll=setInterval(check,3500)
   },
   hangup,
   label:()=>call?(started?elapsed():'连接中'):''
 }
}
