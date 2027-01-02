import {adaptation,latency,speech,transport} from './measurements.js'
import {esc,dateTime} from '../app/view.js'
import {channel,policyText} from './policy.js'

const known={0:'PCMU',8:'PCMA',9:'G.722',18:'G.729'}
const value=(v,unit='')=>Number.isFinite(v)?v.toLocaleString('zh-CN',{maximumFractionDigits:1})+unit:'—'
const number=(label,v,unit='')=>`<div><dt>${label}</dt><dd>${value(v,unit)}</dd></div>`
function format(a){
 if(!Number.isInteger(a?.payloadType))return '未协商'
 const pt=a.payloadType
 return (known[pt]||(pt>=96&&pt<=127?'Opus':'其他'))+' · PT '+pt
}

export function mediaCapabilities(features){
 if(!features)return ''
 return `<section class="panel aq-cap">
   <div><small>本机媒体引擎</small><strong>${features.nativeReady?'原生扩展已加载':'基础电话模式'}</strong></div>
   <div><small>可协商编码</small><strong>${features.extended?'PCMU · PCMA · G.722 · G.729 · Opus':'PCMU · PCMA'}</strong></div>
   <div><small>接收缓冲默认值</small><strong>${features.adaptive?'按网络自适应':'固定档位'}</strong></div>
   <button data-tab="buffers" class="btn plain">线路设置</button>
 </section>`
}

function detector(label,n,total,ms){
 const fill=total>0?Math.max(0,Math.min(100,100*n/total)):0
 return `<div class="aq-detector"><span>${label} <small>${ms} ms</small></span>
 <meter min="0" max="100" value="${fill}" aria-label="${label} 阳性占比"></meter>
 <b>${total>0?value(n)+' / '+value(total):'暂无帧'}</b></div>`
}
function acoustic(a){
 if(!a||!Number.isFinite(a.mode))return '<p>这条腿没有声学前端记录。</p>'
 const mode=['关闭','仅观察','增益与回声处理'][a.mode]||'未知'
 const status=a.fallback?'已回退':a.ready?(a.frames?'已处理音频':'等待音频'):'未加载'
 return `<div class="aq-block"><h3>人声与回声 <small>${mode} · ${status}</small></h3>
 ${a.ready||a.webrtcReady||a.frames?`<div class="aq-detect">
 ${detector('TinySilero',a.tinySpeech,a.tinyBlocks,32)}
 ${detector('WebRTC VAD',a.webrtcSpeech,a.webrtcFrames,20)}
 </div>
 <dl class="aq-values">${number('最近人声概率',a.tinyPermille>=0?a.tinyPermille/10:null,'%')}
 ${number('自适应回声处理',a.aecFrames,' 帧')}${number('排除补偿音',a.synthetic,' 帧')}
 ${number('增益限幅',a.agcLimit,' 样本')}${number('检测与增益 P95',a.p95Us,' μs')}
 ${number('处理回退',a.fallback,' 次')}${Number.isFinite(a.agcMaxDb)?number('自动增益上限',a.agcMaxDb,' dB'):''}</dl>
 <p>两行分别统计各自有效音频块中的人声判定，块长不同。每次命中并不等于一次打断。</p>`:
 '<p>此通话未启用人声扩展，原有近端判断继续工作。</p>'}</div>`
}
function network(a){
 if(Number.isFinite(a.wsSkipped))return `<div class="aq-block"><h3>网页收包</h3>
 <dl class="aq-values">${number('已收原包',a.arrived)}${number('序号间隔',a.wsSkipped)}${number('上行队列舍弃',a.wsDiscarded)}</dl>
 <p>网页直拨使用有序连接，播放积压、空读和补静音在浏览器侧统计。</p></div>`
 if(!Number.isFinite(a.targetMs))return '<div class="aq-block"><p>这条腿沿用传统固定缓冲，没有逐时隙补偿统计。</p></div>'
 return `<div class="aq-block"><h3>收包与播放 <small>${a.adaptive?'自适应':'固定时钟'}</small></h3>
 <dl class="aq-values aq-main">
 ${number('当前目标',a.targetMs,' ms')}${number('最高目标',a.peakTargetMs,' ms')}
 ${number('到包抖动',a.jitterTenthsMs/10,' ms')}${number('队列驻留 P95',a.residenceP95Ms,' ms')}
 </dl><dl class="aq-values">
 ${number('收到原包',a.arrived)}${number('成功解码',a.decoded)}${number('乱序到达',a.reordered)}
 ${number('超过期限',a.late)}${number('重复到达',a.duplicate)}${number('容量舍弃',a.overflow)}
 ${number('有后包的缺口',a.gaps)}${number('队列欠载',a.underruns)}${number('重新缓冲',a.rebuffer,' 次')}
 ${number('播放延长',a.stretchMs,' ms')}${number('播放缩短',a.shrinkMs,' ms')}${number('编解码异常',a.codecErrors)}
 </dl></div>
 <div class="aq-block"><h3>缺口处理与对端反馈</h3><dl class="aq-values">
 ${number('PLC 波形补偿',a.plcMs,' ms')}${number('静音填充',a.gapSilenceMs,' ms')}
 ${number('借下一包尝试',a.fecAttemptMs,' ms')}${number('含冗余的解码',a.fecDecodedMs,' ms')}
 ${number('RTCP 接收报告',a.rtcpReports,' 次')}${number('最近报告丢包率',a.reportedLossPermille>=0?a.reportedLossPermille/10:null,'%')}
 ${number('报告距采样时刻',a.reportAgeMs>=0?a.reportAgeMs/1000:null,' 秒')}
 ${number('发端丢包估计',a.rtcpReports&&!(a.reportAgeMs>30000)?a.remoteLossPct:null,'%')}
 </dl><p>缺口和欠载是播放时的判断。对端报告反映对方收到的音频。发端估计值分档，超过 30 秒无新报告即失效。</p></div>`
}

/**
 * @typedef {{audioAt?:number, acousticAt?:number, audioStatus?:string, acousticStatus?:string}} Sampling
 * @param {Sampling} line
 * @param {boolean} [errorsOnly]
 */
export function samplingInfo(line,errorsOnly=false){
 if(!line)return ''
 const part=(label,status,at)=>{
  if(!status||errorsOnly&&status==='ok')return ''
  const reason=status==='ok'?'':status==='busy'?'采样繁忙':status==='pending'?'正在采样':'采样失败'
  const last=at>0?(reason?'上次成功 ':'')+dateTime(at,true):'暂无有效值'
  return label+' '+(reason?reason+'，':'')+last
 }
 const note=[part('媒体',line.audioStatus,line.audioAt),part('声学',line.acousticStatus,line.acousticAt)].filter(Boolean)
 return note.length?`<small role="status">${esc(note.join('　·　'))}</small>`:''
}

export function quality(data,detail,check=''){
 const header=mediaCapabilities(data.media)+check
 if(!detail?.head)return header+'<section class="panel aq-card"><h2>暂无通话记录</h2><p>接通后可查看本次协商与播放数据。</p></section>'
 const {head,events}=detail
 const legs=head.legs.map(l=>{
   const same=events.filter(e=>e.leg===l.leg)
   const archived=same.findLast(e=>e.state==='quality')?.fields
   const active=data.lines?.find(x=>x.callId===head.id&&x.leg===l.leg)
   const source=active?.audio?active:archived
   const a=active?.audioStatus&&!active.audioAt?null:source?.audio
   const p=same.find(e=>e.fields?.policy)?.fields.policy
   const link=l.journal?`<a class="text" href="#call/${encodeURIComponent(l.journal)}">单通诊断</a>`:''
   const tag=`<div class="op-head"><div><h2>${esc(l.leg)} · ${esc(channel[l.transport]||'通话')}　${esc(format(a))}</h2>
     <small>${dateTime(head.started,true)} · ${active?'在通':l.live?'等待快照':'结束快照'}</small>${samplingInfo(active)}</div>${link}</div>`
   if(active?.audioStatus&&!a)return `<section class="panel aq-card">${tag}<p>媒体数据暂缺。当前控制状态不受影响。</p>${active.acousticAt?acoustic(active.acoustic)+speech(active.acoustic):''}</section>`
   if(!a)return `<section class="panel aq-card">${tag}<p class="op-info">此通话腿没有音频快照。早期记录、未接通来电或尚未结束的受保护通话可能只有信令。</p></section>`
   return `<section class="panel aq-card">${tag}
    <p>${esc(policyText(p))}　·　RTP 时钟 ${value(a.clockRate/1000,' kHz')}　·　解码 ${value(a.pcmRate/1000,' kHz')}</p>
    ${transport(a)}${network(a)}${adaptation(a)}${acoustic(source.acoustic)}${speech(source.acoustic)}${latency(a,source.acoustic)}
    <footer>8 kHz 参考音中，接近满幅的采样点 ${value(a.nearFullScale)} / ${value(a.outputSamples)}。计数发生在入队前。</footer></section>`
 }).join('')
 return header+legs
}
