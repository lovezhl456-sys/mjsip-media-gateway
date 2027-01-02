import {esc,icon,dateTime} from '../app/view.js'
import {label} from '../playbooks/model.js'
import {channel,policyText} from './policy.js'

const states={invalid:'控制参数无效',control_failed:'控制异常',rollback:'桥接回退',failed:'执行异常',media_released:'媒体名额已归还',media_quarantined:'媒体名额已隔离',observer_failed:'旁路回调失败',
 quality:'音频快照',speech_tx:'非静音首帧已发',started:'开始下一条',opening:'创建媒体',invite:'收到呼叫',answered:'已应答',held:'本地保持',queued:'已排队',answering:'正在接听',bridged:'已桥接',
 busy:'坐席忙',timeout:'坐席超时',rejected:'已拒绝',unavailable:'坐席不可用',cancelled:'已取消',cancelling:'取消中',origin_gone:'主叫已离开',
 closing:'正在关闭',released:'已释放',release_failed:'释放异常',resuming:'尝试恢复',returned_to_ai:'已返回语音助手',resumed:'已恢复',
 resume_failed:'恢复失败',bound:'绑定对端',first_tx:'首帧已发',generation:'切换代次',rendered:'浏览器已播放',selected:'开通媒体',
 pickup:'坐席接听',paused:'暂停',continued:'续播',revoked:'撤销',stopped:'停止',completed:'尾帧已发',tx_timeout:'发送超时',
 tx_failed:'发送失败',muted:'已静音',unmuted:'已解除静音',done:'已执行',ending:'结束中',takeover:'接手',redial:'重拨',dial:'发起呼叫'}
const category={observer:'输入观察者',sip:'SIP',session:'会话',transfer:'转接',bridge:'桥接',media:'媒体',play:'提示',command:'命令',buffer:'缓冲',mute:'静音',peer:'对端',playbook:'剧本'}
export const actions={hold:'保持',resumeCall:'恢复通话',play:'播放提示',stop:'停止',pausePlayback:'暂停',resumePlayback:'继续播放',
 requestTransfer:'转人工',cancelTransfer:'取消转接',setMute:'静音设置',bridge:'桥接',unbridge:'解除桥接',hangup:'挂断'}
const replies={403:'未获准接入',404:'未找到线路',408:'应答超时',480:'暂时不可达',486:'对端忙线',487:'请求已终止',488:'媒体不匹配',503:'服务暂不可用',600:'忙线',603:'对端拒接'}
export function describe(key){
 if(/^sip_[0-9]{3}$/.test(key)){
   const code=key.slice(4)
   return code+' '+(replies[code]||'未接通')
 }
 return states[key]||label(key)
}
export const short=id=>id?.slice(0,8)||'—'
export const live=head=>head.legs.some(l=>l.live)
export const key=l=>l.callId+'/'+l.leg

export function summary(events){
 const important=new Set(['busy','timeout','unavailable','cancelled','rejected','bridged','origin_gone','resume_failed','returned_to_ai'])
 return events.filter(e=>e.kind==='transfer'&&important.has(e.state)).map(e=>e.leg+' '+describe(e.state)).join(' → ')
}
const steps={hold_first:'保持第一腿',hold_second:'保持第二腿',bind_first:'绑定第一腿',bind_second:'绑定第二腿',register:'登记桥接'}
const reasons={leg_gone:'通话已离开',state_changed:'状态已变化',invalid:'参数无效',internal:'内部异常'}
const changeSteps={enter:'进入控制',advance:'切换音频代次',suspend:'通知保持',resume:'通知恢复',leave:'完成切换',
 pause:'暂停或继续',replace:'替换提示',input:'调整输入',output:'调整输出',pump:'发送提示',bind:'绑定对端'}
const recovery={unchanged:'未改变通话',restored:'已恢复通话',ending:'通话正在结束',superseded:'已有后续操作'}
function info(e){
 const f=e.fields
 if(f.recovery)return [actions[f.action],changeSteps[f.step],recovery[f.recovery],
  f.before?'代次 '+f.before+' → '+f.generation:'代次 '+f.generation,e.ref&&'编号 '+short(e.ref)].filter(Boolean).join(' · ')
 if(e.state==='rollback')return [steps[f.step],reasons[f.reason],f.failedLeg&&'失败腿 '+short(f.failedRoot)+' / '+f.failedLeg,
  f.restored?'两端已恢复':'请核对存活通话',e.ref&&'桥接 '+short(e.ref)].filter(Boolean).join(' · ')
 if(e.state==='observer_failed')return [({audio:'音频',interrupt:'打断',close:'关闭'})[f.stage],'代次 '+f.generation,'累计 '+f.count+' 次'].join(' · ')
 if(e.kind==='sip')return `CSeq ${f.cseq} ${e.state}　分支 ${f.branch||'—'}　标签 ${f.from||'—'} / ${f.to||'—'}`
 if(f.audio)return [f.audio.arrived!=null?'收到 '+f.audio.arrived+' 包':'',f.audio.plcMs!=null?'波形补偿 '+f.audio.plcMs+' ms':'',
  f.audio.late!=null?'迟到 '+f.audio.late+' 包':'','详见音频质量'].filter(Boolean).join(' · ')
 if(f.policy)return policyText(f.policy)+' · '+f.policy.frames+'/'+f.policy.capacity+' 包'
 if(e.state==='rendered')return `${f.rendered} 帧 · 队列 ${f.queueMs} ms · 欠载 ${f.gaps} · 补帧 ${f.refills} · 过期 ${f.stale}`
 return [f.scene,f.action&&actions[f.action],f.reason,f.positionMs!=null?f.positionMs+' ms':'',f.generation?'代次 '+f.generation:'',
    f.received!=null?'收到 '+f.received+' 包':'',f.direction==='input'?'输入':f.direction==='output'?'输出':'',
    f.result&&'关联 '+short(f.result),e.ref&&'编号 '+short(e.ref)].filter(Boolean).join(' · ')
}
function row(e){
 const f=e.fields
 const title=e.kind==='sip'?(f.direction==='out'?'发出 ':'收到 ')+(f.code?f.code+' ':'')+e.state:e.kind==='playbook'?label(e.state):describe(e.state)
 const warning=f.code>=400||['busy','tx_timeout','resume_failed','rejected','unavailable','failed','invalid','control_failed','rollback','media_quarantined','observer_failed'].includes(e.state)
 return `<div class="op-event ${warning?'warning':''}">
   <time title="采集序号 ${e.seq}">+${(e.ms/1000).toFixed(3)}s</time><b>${esc(e.leg)}</b>
   <strong>${esc(title)} ${e.repeat>1?`<small title="最后一次 ${e.lastMs} ms">×${e.repeat}</small>`:''}</strong>
   <span>${category[e.kind]||'事件'}</span><span title="${esc(e.ref)}">${esc(info(e))} ${f.peer?`<a class="text" href="#control?call=${encodeURIComponent(f.peer)}">对端 ${esc(short(f.peer))}</a>`:''}</span>
 </div>`
}
export function timeline(trace,selected,filter){
 const {head:h,events}=trace
 const groups=[['all','全部事件'],['sip','SIP 信令'],['handoff','转接与桥接'],['media','播放与媒体'],['playbook','业务剧本']]
 const list=events.filter(e=>!selected||e.leg===selected).filter(e=>filter==='all'||e.kind===filter||
   (filter==='handoff'&&['transfer','command','bridge'].includes(e.kind))||(filter==='media'&&['play','mute','buffer'].includes(e.kind)))
 const journal=h.legs.find(l=>l.journal)?.journal
 const recap=summary(events)
 return `<div class="op-head"><div><h2>转接与信令</h2><small>${dateTime(h.started,true)}　实例 ${esc(short(h.instance))}　通话 ${esc(short(h.id))}</small></div>
 ${journal?`<a class="text" href="#call/${encodeURIComponent(journal)}">单通诊断 ${icon('arrow',15)}</a>`:''}</div>
 ${recap?`<p class="op-recap">${esc(recap)}</p>`:''}
 ${h.lost?`<p class="warning">已超过保存上限，缺失 ${h.lost} 条事件。</p>`:''}
 <div class="op-legs">${h.legs.map(l=>{
   const policy=events.find(e=>e.leg===l.leg&&e.kind==='buffer')?.fields.policy
   const last=events.filter(e=>e.leg===l.leg&&['transfer','session'].includes(e.kind)).at(-1)
   const failed=events.findLast(e=>e.leg===l.leg&&e.kind==='sip'&&e.state==='INVITE'&&e.fields.code>=300)
   const status=last?.state||(failed?'sip_'+failed.fields.code:'invite')
   const tx=events.some(e=>e.leg===l.leg&&e.kind==='bridge'&&e.state==='first_tx')
   return `<button data-leg="${esc(l.leg)}" aria-pressed="${selected===l.leg}"><strong>${esc(l.leg)} · ${esc(channel[l.transport])}</strong>
   <span class="${failed?'warning':''}">${esc(describe(status))}${tx?' · 桥接首帧已发':''}</span><small>${esc(policyText(policy))}</small></button>`
 }).join('')}</div>
 <div class="op-head op-filters"><div>${groups.map(([id,name])=>`<button data-filter="${id}" aria-pressed="${filter===id}">${name}</button>`).join('')}</div>
 <button class="text" data-leg="">${selected?'显示全部通话腿':'全部通话腿'} · ${list.length}</button></div>
 <div class="op-scroll" tabindex="0">${list.map(row).join('')||'<p class="muted">没有符合筛选的事件。</p>'}</div>
 ${!journal&&!live(h)?'<p class="op-info">本次没有关联的单通诊断。接通前被拒绝的呼叫可以直接在上方核对 SIP 响应。</p>':''}
 <footer>时间相对本次来电，连续重传已折叠。首帧与尾帧指本端发送，实际收听取决于对端。</footer>`
}
