import {seatStatus} from './status-line.js'
import {freshSeat} from './data.js'
import {esc,division,icon,tool,clock,dateTime} from './view.js'
import {statusName} from '../domain/events.js'
import {flagList} from '../history/compare.js'
import {alerts} from '../history/table.js'
const labels={java:'Java 语音中控',db:'历史与计费库',atd:'ATD 判轮',asr:'主转写',short:'短句转写',tts:'语音合成',reply:'正式回答',ack:'本地承接语'}
export function statusView(s){
 const fresh=freshSeat(s.seat)
 const seat=s.seat||{}
 const components=Object.entries(seat.components||{})
 const processes=new Map(components.filter(([,x])=>x.pid>0).map(([,x])=>[x.pid,x.memory]))
 const total=[...processes.values()].reduce((a,b)=>a+(b||0),0)
 const n=src=>s.calls.filter(c=>c.source===src).length
 const rows=components.map(([id,x])=>`<div class="service">
    <i class="dot ${fresh&&['运行中','已核对'].includes(x.state)?'green':'gray'}"></i>
    <b>${esc(labels[id]||id)}</b><span>${esc(x.model)}</span>
    <span>${fresh?esc(x.state):'状态过期'}</span><span>${x.pid||'—'}</span>
    <span>${x.memory?Math.round(x.memory/1048576)+' MiB':'—'}</span></div>`).join('')
 return `<div class="heading"><div><h1>运行状态</h1><p>日常电话 9989 · 本机只读 · 最近心跳 ${clock(seat.at)}</p></div>
   <div class="actions"><a class="btn" href="http://127.0.0.1:8790/#telephone" target="_blank" rel="noreferrer">服务管理 ↗</a>${tool('sip','link','复制日常 SIP 地址','','复制 SIP 地址')}${tool('refresh','refresh','刷新运行状态','', '刷新')}</div></div>${alerts(s)}
   <div class="notice">${icon('info')} <span>${fresh?esc(seat.message||statusName(seat.phase)):'心跳缺失或已经过期，请先到服务管理核实接听状态。'}</span><span class="grow"></span><code>sip:9989@127.0.0.1:15089</code></div>
   <div class="columns">
   <section class="panel pad"><div class="panel-title"><h2>接听与策略</h2>${seatStatus(s)}</div>
    ${division('当前通话数',fresh?seat.calls:'—')}${division('正文模型',fresh?seat.components?.reply?.model:'—')}
    ${division('本地承接语',fresh?seat.components?.ack?.state:'—')}${division('运行版本',s.live?.release||'未核对')}
    ${division('最近通过合成自检',seat.localChecked?dateTime(seat.localChecked,true):'未记录')}
    ${division('当前进程',processes.size&&fresh?processes.size+' 个 · 合计 '+(total/1073741824).toFixed(2)+' GiB':'—')}
    <div class="pills">${s.live?flagList(s.live.flags):'诊断未连接，当前策略不可核对'}</div>
   </section>
   <section class="panel pad"><div class="panel-title"><h2>追踪数据</h2><span>本次已加载</span></div>
    ${division('日常电话 / 合成自检',n('daily')+' / '+n('check')+' 通')}
    ${division('合成实拨 / 固定回放',s.archive.filter(c=>!c.fixture).length+' / '+s.archive.filter(c=>c.fixture).length+' 通')}
    ${division('仅账本 / 已加载库记录',n('ledger')+' / '+s.offset+' 通')}
    ${division('内存待写入 / 启动以来未保存',s.live?(s.live.pending||[]).filter(r=>r.status!=='live').length+' / '+s.live.missed+' 通':'—')}
    <div class="divider"></div>
    <p class="muted">日常电话仅保留经过遮盖的正式转写和发送分句。录音仅来自本机合成语料和受管自检。标记、复核备注及筛查线只存在此浏览器。日常服务与语音评测共用部分本机资源，若评测正在占用，应在服务管理核对后再操作。</p>
   </section></div>
   <section class="panel pad services"><div class="panel-title"><h2>运行组件</h2><span>共享进程按 PID 去重汇总</span></div>
   <div class="service muted"><span></span><span>环节</span><span>组件或模型</span><span>状态</span><span>进程 PID</span><span>进程内存</span></div>
   ${rows||'<div class="empty">等待组件心跳</div>'}
   </section>`
}
