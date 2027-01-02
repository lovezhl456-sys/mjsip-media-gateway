// 时间单位和统计范围来自原始计数。未知值保留空缺，不把旧档案当成零丢包或零延迟。
const present=Number.isFinite
const fmt=(v,u='')=>present(v)?v.toLocaleString('zh-CN',{maximumFractionDigits:2})+u:'—'
const field=(name,v,u)=>`<div><dt>${name}</dt><dd>${fmt(v,u)}</dd></div>`
const duration=v=>v>=0?v/8:null

export function transport(a){
 if(!present(a.packetHintMs)&&!present(a.packets10Ms))return ''
 const directions=a.mediaReceive?a.mediaSend?'双向':'只收':a.mediaSend?'只发':'保持'
 const widths=[10,20,30,40].filter(ms=>a['packets'+ms+'Ms']>0)
 const packets=widths.map(ms=>ms+' ms × '+fmt(a['packets'+ms+'Ms'])).join('　')
 return `<div class="aq-block"><h3>RTP 包长与方向${present(a.mediaReceive)?` <small>${directions}</small>`:''}</h3>
 <dl class="aq-values">
  ${field('对端声明包长',a.packetHintMs,' ms')}${field('最近上行包长',a.arrived?a.rxPacketMs:null,' ms')}${field('下行包长',a.txPacketMs,' ms')}
  ${present(a.mediaRefreshes)?`${field('重协商成功',a.mediaRefreshes,' 次')}${field('重协商拒绝',a.mediaRefreshRejected,' 次')}${field('媒体换端',a.mediaMoves,' 次')}
  ${field('进入保持或单向',a.mediaHolds,' 次')}${field('恢复双向',a.mediaResumes,' 次')}${field('收到按键',a.dtmfReceived,' 次')}`:''}
  ${a.recordWide?field('原生宽带录音上行',a.recordWideRx,' 帧')+field('原生宽带录音下行',a.recordWideTx,' 帧'):''}
 </dl>
 ${packets?`<p>上行原包　${packets}。解码计数按 20 ms 帧统计。${a.partialLossMs?'半帧缺口 '+fmt(a.partialLossMs,' ms')+'。':''}</p>`:''}</div>`
}

export function adaptation(a){
 if(!a.adaptive||!present(a.clockPpm))return ''
 return `<div class="aq-block"><h3>时钟偏差与恢复</h3><dl class="aq-values">
 ${field('当前偏差估计',a.clockPpm||null,' ppm')}${field('累计时钟调整',a.clockAdjustMs,' ms')}
 ${field('缓冲恢复到初始值',a.targetReturns,' 次')}${field('最近一次恢复用时',a.targetReturns?a.lastRaisedSpanMs:null,' ms')}
 ${a.clockRate===48000?field('缺少下一包',a.fecNoNext,' 次')+field('迟到且带冗余',a.fecLateRedundant,' 次')+
 field('当前 FEC 预留',a.fecReserveMs,' ms')+field('增加预留',a.fecReserveEvents,' 次')+
 field('后包平均提前',a.fecLeadAvgUs/1000,' ms')+field('后包平均迟到',a.fecLateAvgUs/1000,' ms')+
 field('后包最长迟到',a.fecLateMaxUs/1000,' ms'):''}
 </dl><p>估计稳定后才调整时钟。正值表示发送端相对慢，负值表示相对快。${a.clockRate===48000?'只有连续错过带冗余的后包才增加等待。':''}</p></div>`
}

export function speech(a){
 if(!a||![a.fusionFrames,a.echoAligned,a.nsProcessed,a.wideInput].some(present))return ''
 const echo=present(a.echoAligned)
 return `<div class="aq-block"><h3>声学证据与频宽</h3><dl class="aq-values">
 ${present(a.fusionFrames)?field('融合判定',a.fusionFrames,' 帧')+field('弱声保留',a.weakSupported,' 帧')+
 field('稳定噪声排除',a.noiseRejected,' 帧')+field('估计底噪',a.fusionFrames?a.noiseFloor:null)+
 field('当前近端门槛',a.fusionFrames?a.nearThreshold:null)+field('不参与融合',a.fusionExcluded,' 帧'):''}
 ${echo?field('最近主径延迟',duration(a.echoDelaySamples),' ms')+field('第二路径延迟',duration(a.echoOtherSamples),' ms')+
 field('最近回声衰减',a.echoReductionTenthsDb>=0?a.echoReductionTenthsDb/10:null,' dB')+
 field('采样点对齐',a.echoAligned,' 帧')+field('双路径消除',a.echoSecondary,' 帧')+field('近端保护',a.echoProtected,' 帧')+
 field('跟踪调整',a.echoTrackedChanges,' 次')+field('累计漂移',a.echoDriftSamples,' 样本')+field('全窗搜索',a.echoSearches,' 次'):''}
 ${a.wideInput?field('16 kHz 上行',a.wideInput,' 帧')+field('转为窄带',a.wideNarrowed,' 帧'):''}
 ${a.nsEnabled?field('降噪处理',a.nsProcessed,' 帧')+field('宽带降噪',a.nsWide,' 帧')+field('降噪回退',a.nsFallback,' 帧'):''}
 </dl><p>底噪和门槛按增益处理前的 PCM16 平均绝对幅度计。回声延迟按 8 kHz 参考音换算，衰减只描述最近一次匹配。</p></div>`
}

export function latency(a,b={}){
 const rows=[['上行播放',a,'playout'],['下行编码',a,'encode'],['回声对齐',b,'echo'],['上行降噪',b,'ns']]
   .filter(([,data,k])=>present(data?.[k+'PeakUs']))
 if(!rows.length)return ''
 return `<div class="aq-block"><h3>处理耗时 <small>微秒</small></h3>
 <div class="aq-detail"><span>环节</span><span>P95</span><span>P99</span><span>峰值</span><span>超 20 ms</span>
 ${rows.map(([label,data,k])=>`<b>${label}</b>${['P95Us','P99Us','PeakUs','Over20Ms'].map(post=>`<b>${fmt(data[k+post])}</b>`).join('')}`).join('')}</div>
 ${present(a.tickGapMaxUs)?`<dl class="aq-values">${field('连续包最大额外等待',a.rxExcessMaxUs/1000,' ms')}
 ${field('最大播放调度间隔',a.tickGapMaxUs/1000,' ms')}${field('调度间隔超过 30 ms',a.tickGaps,' 次')}</dl>`:''}
 <p>上行播放包含解码、补偿与重采样。处理耗时不含排队时间。网络到包和播放调度按单调时钟分别统计。</p></div>`
}
