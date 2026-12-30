import {esc,icon} from '../app/view.js'
import {label,title} from './model.js'
import {timeline} from './evidence.js'

const returns={
 LOOKUP:['shipped','missing','ambiguous','unauthorized','503','timeout'],
 SUBMIT:['accepted','rejected','unknown','unavailable'],
 TRANSFER:['queued','answering','bridged','rejected','busy','timeout','unavailable','cancelled']
}
export const examples=[
 ['查单','sent','1','sent','907042#','shipped','sent'],
 ['换单后旧结果晚到','sent','1','sent','907042#','不对，查另一个','sent','000011#','old','missing','sent'],
 ['收号超时','sent','1','sent','elapse','sent','elapse'],
 ['转人工再返回','sent','0','queued','bridged','returned_to_ai'],
 ['改口再撤回','sent','2','sent','周三下午三点两个人','sent','改到周五','sent','改成四个人','sent','撤回刚才的人数修改','sent','确认提交','accepted','sent'],
 ['半句确认','sent','2','sent','周三下午三点两个人','interrupt','确认提交']
]

export function stepFor(input,view){
 if(input==='sent'||input==='interrupt'){
   if(!view.prompt)throw Error('当前没有待播报的话术，请核对示例与剧本是否匹配。')
   return {type:input,reference:view.prompt}
 }
 if(input==='elapse')return {type:input,value:String(view.remaining)}
 if(input==='old'||input==='returned_to_ai'||Object.values(returns).some(arr=>arr.includes(input))){
   const waiting=input==='old'?view.waiting[0]:view.waiting.at(-1)
   if(!waiting)throw Error('当前没有待处理的动作，请核对剧本与示例是否匹配。')
   return {type:'result',value:input==='old'?'shipped':input,reference:waiting.token}
 }
 return {type:/^[0-9*#]+$/.test(input)?'key':'speech',value:input}
}

function action(request,inService){
 const options=inService&&request.action==='TRANSFER'?['returned_to_ai']:returns[request.action]
 return `<div class="pb-result">
  <div class="pb-spread"><b>模拟${esc(label(request.action))}回执</b><small>#${request.token}</small></div>
  <div class="pb-row">${options.map(value=>`<button class="btn ${request.suggested===value?'selected':''}" data-result="${value}" data-ref="${request.token}">${esc(value==='503'?'服务 503':label(value))}</button>`).join('')}</div>
 </div>`
}

const entryTitle=item=>item.type==='key'?'按键 '+item.value:item.type==='speech'?item.value:item.type==='result'?'业务返回 · '+label(item.value):
 item.type==='elapse'?'推进 '+item.value+' 毫秒':item.type==='sent'?'完整发完':'中途打断'
function conversation(s){
 const acknowledged=new Set(s.sim.events.filter(e=>e.event==='delivered').map(e=>e.reference))
 const interrupted=new Set(s.sim.events.filter(e=>e.event==='prompt_revoked').map(e=>e.reference))
 const visible=[]
 s.dialogue.forEach(row=>{
   if(row.text){
     const status=acknowledged.has(row.prompt)?'已播完':interrupted.has(row.prompt)?'已打断':'等待播放回执'
     visible.push(`<article class="pb-message"><span>${icon('bot',16)} 中控 · ${esc(title(row.scene,s.form.scenes[row.scene]))} · ${status}</span><p>${esc(row.text)}</p></article>`)
   }else if(['key','speech'].includes(row.type)){
     visible.push(`<article class="pb-message caller"><span>模拟来电</span><p>${esc(entryTitle(row))}</p></article>`)
   }else if(row.type!=='sent')visible.push(`<p class="pb-notice">${esc(entryTitle(row))}</p>`)
 })
 return visible.join('')
}

export function simulation(s){
 const v=s.sim
 if(!v)return '<div class="empty">校验通过后才能开始模拟。</div>'
 const at=v.scene, service=s.form.scenes[at]?.on?.returned_to_ai
 const values=Object.entries(v.fields).map(([k,value])=>`<span>${esc(({day:'日期',time:'时间',party:'人数',seat:'座位'})[k])} · ${esc(value)}</span>`)
 return `<section class="pb-sim">
  <aside class="pb-scenarios">
   <div class="pb-spread"><strong>快速演练</strong><button class="text" data-pb="reset-sim">重置</button></div>
   <small>使用当前草稿，不拨号，不提交业务。</small>
   <div class="pb-cases">${examples.map(([text],i)=>`<button data-example="${i}">${esc(text)}${icon('next',14)}</button>`).join('')}</div>
   <div class="pb-spread"><strong>电话键盘</strong></div>
   <div class="pb-keypad">${Array.from('123456789*0#',k=>`<button data-key="${k}" ${v.ended||service?'disabled':''}>${k}</button>`).join('')}</div>
   <small>演练号码 907042#<br>星号返回，井号结束输入。</small>
  </aside>
  <div class="pb-chat">
   <header class="pb-spread"><div class="pb-row">${icon('bubble',18)}<strong>${esc(title(at,s.form.scenes[at]))}</strong><small>${esc(at)}</small></div>
    <button class="text" data-scene="${esc(at)}">查看场景 ${icon('arrow',14)}</button>
   </header>
   <div class="pb-chat-log" aria-live="polite">${conversation(s)}
     ${v.waiting.map(item=>action(item,service)).join('')}
     ${v.ended?'<p class="pb-notice">本通已结束</p>':''}</div>
   <footer>
     <div class="pb-row">
      ${v.prompt?`<button class="btn selected" data-step="sent">${icon('checkCircle',15)}已播完</button><button class="btn" data-step="interrupt">中途打断</button>`:''}
      ${v.remaining?`<button class="btn" data-step="elapse">${icon('time',14)}等到超时 · ${v.remaining/1000}s</button>`:''}
      ${!v.ended?'<button class="text" data-speech="转人工">转人工</button><button class="text" data-speech="取消">取消</button>':''}
      <button class="text pb-push" data-pb="step-back" ${s.steps.length?'':'disabled'}>退一步</button>
     </div>
     <form data-talk><input aria-label="模拟来电内容" maxlength="160" autocomplete="off" ${v.ended||service?'disabled':''} placeholder="输入一句话，或输入一串按键，例如 907042#">
      <button class="btn primary" type="submit" ${v.ended||service?'disabled':''}>发送 ${icon('arrow',15)}</button></form>
     <small>${v.readyToConfirm?'核对问题已发完。可说“确认提交”，也可继续修改。':v.prompt?'现在输入会打断本句。点“已播完”模拟最后一帧成功发出。':'模拟只推进你选择的事件，真实电话按实际时间等待。'}</small>
   </footer>
  </div>
  <aside class="pb-sim-evidence">
    <header><div class="pb-spread"><strong>执行轨迹</strong><small>${v.events.length} 条事件</small></div>
     <div class="pb-chips">${values.join('')}${v.transaction!=='none'?`<span>预约 · ${esc(label(v.transaction))}</span>`:''}</div></header>
    <div class="pb-log">${timeline(v.events,s.form,true)}</div>
  </aside>
 </section>`
}
