import {esc,options} from '../app/view.js'

const source={global:'全局默认',route:'启动配置',override:'本机覆盖',browser:'浏览器默认'}
const profile={inherit:'继承',local:'本机',lan:'内网',wan:'公网',custom:'自定义'}
export const channel={udp:'SIP / RTP',ws:'网页拨测',webrtc:'WebRTC',peer:'同机对端',pending:'待接入'}
export function policyText(p){
 if(!p)return '暂无缓冲记录'
 return (p.route?p.route+' · ':'')+channel[p.transport]+' · '+(p.transport==='ws'?p.frames+' 包起播':p.requested+' ms，跨度 '+p.spanMs+' ms')+' · '+source[p.source]
}
const modes={inherit:'继承',adaptive:'自适应',fixed:'固定',wide:'优先宽带',auto:'自动协商',g711:'仅 G.711',
 off:'基础近端判断',monitor:'仅观察',balanced:'增益与回声处理'}
function processing(p,cap){
 if(!p.effective)return ''
 const ws=p.transport==='ws'
 const choice=(key,title,keys)=>{
   const current=p.settings?.[key]||'inherit'
   if(!keys.includes(current))keys=[...keys,current]
   return `<label><span>${title} · ${esc(modes[p.effective[key]]||'默认')}</span>
    <select name="${key}" aria-label="${esc(p.route)} ${channel[p.transport]} ${title}">${options(keys.map(k=>[k,modes[k]]),current)}</select></label>`
 }
 return `<div class="op-audio-settings">
 ${ws?'<div class="op-transport"><b>网页直拨 · G.711</b><small>播放器按包数起播</small></div>':
    choice('pacing','播放时钟',['inherit','adaptive','fixed'])}
 ${ws?'':choice('codecs','编码协商',cap?.extended?
     (p.transport==='webrtc'?['inherit','wide','g711']:['inherit','auto','wide','g711']):['inherit','g711'])}
 ${choice('frontend','声学处理',cap?.nativeReady?['inherit','monitor','balanced','off']:['inherit','off'])}
 </div>`
}
export function policies(rows,cap){
 const items=rows.map((p,i)=>{
   const ws=p.transport==='ws',unit=ws?' 包':' ms'
   const choices=Object.entries(profile).map(([id,text],j)=>[id,text+(j>0&&j<4?' · '+(ws?[0,2,3,4]:[0,20,60,100])[j]+unit:'')])
   const active=p.source==='override'?p.profile:'inherit'
   return `<form class="op-rule" data-rule="${i}">
     <div><h3>${esc(p.route)}　${esc(channel[p.transport])}</h3><small>${esc(source[p.source])} · 默认 ${p.global}${unit}</small></div>
     <div><strong>${p.requested}${unit}</strong><small>起播跨度 ${p.spanMs} ms · ${p.frames} / ${p.capacity} 包</small></div>
     <select aria-label="${esc(p.route)} ${channel[p.transport]} 档位" name="profile">${options(choices,active)}</select>
     <label><input type="number" name="value" aria-label="自定义${unit}" required value="${p.requested}" min="${ws?2:0}" max="${ws?5:140}" ${active==='custom'?'':'disabled'}>${unit}</label>
     <button class="btn" type="submit">保存</button>
     ${processing(p,cap)}
   </form>`
 }).join('')
 return `<section class="panel op-policies"><div class="op-head"><h2>新通话的媒体设置</h2><small>按 20 ms 音频帧处理　·　保存后按腿生效</small></div>
 <p>本机、内网、公网是可手选的起点。保存只影响下一次接入，正在通话的两端保留各自的设置。</p>
 ${items||'<p>当前没有已登记的线路。</p>'}
 <div class="op-info"><h3>怎样读这些数值</h3><p>原生 RTP 的起播跨度按 20 ms 帧长向上取整。G.711 可接收 10、20、30 和 40 ms 的语音包。十帧队列预留两帧处理乱序，因此最多可选 140 ms。填 0 仍要等到下一个时间戳。</p>
 <p>自适应以所选档位为下限，按实际到包调节至最多 140 ms。SIP 自动协商先保留 G.711，优先宽带则先选 Opus、G.722。网页直拨保持原协议。</p>
 <p>仅观察时记录人声检测结果，维持原始识别音频。启用增益与回声处理后，Java 控制的电话可使用 AGC2 和已发声音参考。列表显示保存后的生效值。</p>
 <p>网页拨测设置浏览器播放队列，起播可选 2 至 5 包。WebRTC 只调整 Java 侧收包，浏览器自己的缓冲另算。全部选项恢复「继承」后，该线路跟随默认设置。</p></div></section>`
}
