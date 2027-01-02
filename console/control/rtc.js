import {esc} from '../app/view.js'

const routeNames={relay:'TURN 中继',srflx:'公网映射',prflx:'对端发现',host:'主机直连'}
const wait=ms=>new Promise(done=>setTimeout(done,ms))

// 仅检查由浏览器实际选中的候选对。配置了 TURN 不代表本次连接使用了中继。
export function selectedPath(stats,required){
 const all=[...stats.values()]
 const transport=all.find(s=>s.type==='transport'&&s.selectedCandidatePairId)
 const path=stats.get(transport?.selectedCandidatePairId)
 const local=stats.get(path?.localCandidateId)
 const inbound=all.find(s=>s.type==='inbound-rtp'&&s.kind==='audio')
 const outbound=all.find(s=>s.type==='outbound-rtp'&&s.kind==='audio')
 if(path?.state!=='succeeded'||!local||!inbound?.packetsReceived||!outbound?.packetsSent)
    throw Error('未取得双向收发和 ICE 选路记录。')
 if(required==='relay'&&local.candidateType!=='relay')throw Error('要求中继，本次没有选中 TURN。')
 return {path:routeNames[local.candidateType]||'其他路径',protocol:(local.relayProtocol||local.protocol||'').toUpperCase(),
    received:inbound.packetsReceived,sent:outbound.packetsSent,lost:inbound.packetsLost,concealed:inbound.concealedSamples,
    rtt:path.currentRoundTripTime==null?null:Math.round(path.currentRoundTripTime*1000)}
}

export async function checkAudio(request,mode,signal,progress){
 if(!window.RTCPeerConnection||!window.AudioContext)throw Error('当前浏览器缺少 WebRTC 或 Web Audio 支持。')
 const context=new AudioContext({sampleRate:48000})
 let conn,tone,server,stream,playback
 /** @type {MediaStreamAudioSourceNode | undefined} */
 let receiver
 const deadline=performance.now()+13500
 function check(){
   if(signal.aborted)throw Error('已取消自检。')
   if(performance.now()>deadline||conn?.connectionState==='failed')
     throw Error('没有听到完整的返听音，请检查 ICE、DTLS 和媒体端口。')
 }
 try{
   await context.resume()
   progress('正在准备浏览器和网关的媒体连接…')
   const config=await request({action:'configuration'})
   check()
   conn=new RTCPeerConnection(config)
   stream=context.createMediaStreamDestination()
   const gain=context.createGain()
   gain.gain.value=.22
   tone=context.createOscillator()
   tone.frequency.value=625
   tone.connect(gain).connect(stream)
   tone.start()
   const fft=context.createAnalyser()
   fft.fftSize=2048
   fft.smoothingTimeConstant=0
   const bins=new Float32Array(fft.frequencyBinCount)
   // 激活浏览器的远端播放时钟，分析支路接入零增益输出，不向扬声器播放测试音。
   const mute=context.createGain()
   mute.gain.value=0
   fft.connect(mute).connect(context.destination)
   playback=new Audio()
   playback.muted=true
   conn.ontrack=event=>{
     playback.srcObject=new MediaStream([event.track])
     receiver=context.createMediaStreamSource(playback.srcObject)
     receiver.connect(fft)
   }
   conn.addTrack(stream.stream.getAudioTracks()[0],stream.stream)
   const offer=await conn.createOffer()
   await conn.setLocalDescription(offer)
   check()
   // ICE Lite 由浏览器主动检查。无需把本机网卡枚举结果发送给控制台。
   const sdp=offer.sdp.split('\r\n').filter(s=>!s.startsWith('a=candidate:')).join('\r\n')
   server=await request({action:'open',sdp})
   check()
   await conn.setRemoteDescription({type:'answer',sdp:server.answer})
   if(playback.srcObject)await playback.play()
   for(const frequency of [625,1125]){
     tone.frequency.value=frequency
     progress('正在核对 '+frequency+' Hz 返听音…')
     let hits=0
     while(hits<4){
       await wait(95)
       check()
       fft.getFloatFrequencyData(bins)
       let peak=0
       for(let i=1;i<bins.length;i++)if(bins[i]>bins[peak])peak=i
       const hz=peak*context.sampleRate/fft.fftSize
       hits=bins[peak]>-65&&Math.abs(hz-frequency)<35?hits+1:0
     }
   }
   const path=selectedPath(await conn.getStats(),mode)
   const result=await request({action:'finish',id:server.id})
   const codec=server.codec
   server=null
   if(!result.packets||!result.returned)throw Error('网关没有收到原包或缺少发送回执。')
   return {...path,codec,returned:result.returned,audio:result.audio}
 }finally{
   if(conn){conn.ontrack=null;conn.close()}
   tone?.stop()
   receiver?.disconnect()
   if(playback){playback.pause();playback.srcObject=null}
   stream?.stream.getTracks().forEach(t=>t.stop())
   await context.close().catch(()=>{})
   if(server)await request({action:'finish',id:server.id}).catch(()=>{})
 }
}

const metric=(label,v,suffix='')=>`<div><dt>${label}</dt><dd>${Number.isFinite(v)?v.toLocaleString('zh-CN')+suffix:'—'}</dd></div>`
export function rtcCard(ice,state={}){
 if(!ice?.mode)return ''
 const mode=ice.mode==='relay'?'仅中继':ice.mode==='local'?'本机直连':'自动选路'
 const r=state.result
 const label=r?esc([r.codec,r.path,r.protocol].join(' · ')):mode
 return `<section class="panel aq-check">
 <div class="op-head"><div><h3>WebRTC 回环自检 <small>${label}</small></h3>
 <p role="status" class="${state.error?'warning':''}">${esc(state.error||state.status||(r?'两个频率均已按序返回，测试通道已释放。':'用两段合成音验证双向传输。无需打开麦克风，不调用模型。'))}</p></div>
 <button class="btn ${state.running?'':'primary'}" data-rtc>${state.running?'取消自检':r?'重新自检':'开始自检'}</button></div>
 ${r?`<dl class="aq-values">
 ${metric('浏览器发送',r.sent,' 包')}${metric('浏览器收到',r.received,' 包')}${metric('网关发送回执',r.returned,' 帧')}
 ${metric('浏览器报告丢包',r.lost,' 包')}${metric('掩蔽样本',r.concealed)}${metric('ICE 往返时间',r.rtt,' ms')}</dl>`:''}
 <p>本次只检查媒体链路。9988 和 9989 网页试拨仍使用单连接 WebSocket。${ice.mode==='local'?'':'将使用管理员配置的 ICE 服务。'}</p>
 </section>`
}
