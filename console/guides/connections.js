import {parallelLinks,parallelSources} from './parallel.js'

// 边使用稳定的节点 ID，两端分别是发送和接收方。虚线表示可选调用或条件分支。
export const links={
 parallel:parallelLinks,
 call:[
  ['phone','media','SIP / SDP'],['media','window','8 kHz'],['window','models','16 kHz'],
  ['models','control','标签与稿件'],['control','reply','提交问题'],['reply','review','候选分句'],
  ['review','tts','授权文本'],['tts','receipt','音频下行']
 ],
 turn:[
  ['vad','judge','起停',true],['fish','judge','每拍标签'],['asr','judge','定稿'],['asr','ten','稳定稿',true],
  ['speaker','target','相似度',true],['ten','judge','句末意见',true],['judge','play','话轮状态'],
  ['target','play','受话人',true],['play','resume','恢复或切代']
 ],
 media:[
  ['wire','echo','PCM16'],['echo','near','残差信号'],['near','fork','采样位置'],
  ['fork','tick','16 帧'],['fork','asr','切窗'],['tick','response','事件'],['asr','response','窗口定稿'],
  ['response','pcm','24 kHz'],['pcm','sent','20 ms']
 ],
 answer:[
  ['hint','draft','复用连接',true],['draft','preview','首个分句',true],['preview','commit','候选',true],
  ['draft','permit','草稿复核',true],['commit','permit','有效问题'],['permit','synth','准播分句'],
  ['synth','deliver','分帧'],['deliver','receipt','实际送出'],['receipt','memory','整句完成']
 ],
 topology:[
  ['web','api','只读 GET'],['web','java','SIP + RTP',true],['api','java','同进程'],['client','rtp','SIP / RTP'],
  ['rtp','java','媒体帧'],['java','db','JDBC'],['java','gateway','工作流'],
  ['gateway','atd','WS'],['gateway','speech','HTTP']
 ],
 trace:[
  ['timing','sdk','阶段耗时',true],['sdk','collector','JSON',true],
  ['journal','history','异步写入'],['history','read','只读查询'],
  ['reserve','usage','请求发出'],['usage','settle','按证据']
 ],
 recovery:[
  ['admit','session','允许接听'],['session','lag','双路监听',true],['lag','asr','超限退出',true],
  ['session','error','回答异常',true],['asr','error','回答异常',true],['error','notice','不可恢复',true],
  ['notice','stop','提示结束'],['stop','drain','归还资源'],['drain','verify','排空完成']
 ]
}

export const reading={
 parallel:'docs/architecture/java-control.md',call:'docs/architecture/README.md',
 turn:'docs/architecture/turns.md',media:'docs/architecture/playback.md',
 answer:'docs/architecture/replies.md',topology:'docs/architecture/java-control.md',
 trace:'docs/deployment/diagnostics.md',recovery:'docs/architecture/atd-failures.md'
}

// 文件名按节点 ID 登记，不依赖图上位置。维护入口在测试中逐项核对。
const implementation={
 parallel:parallelSources,
 call:{phone:'/sip/SipUdpServer',media:'/media/MediaCoreSession',window:'NearSpeech',reply:'control/MeteredModel',control:'AtdTurns',models:'control/RecognitionWindow',review:'policy/ReplyAuthorization',tts:'inference/LoopbackInference',receipt:'PlaybackEvidence'},
 turn:{vad:'audio/SpeechActivity',fish:'control/DetectorEvents',asr:'control/RecognitionWindow',speaker:'SpeakerWindow',judge:'AtdTurns',ten:'TenEvidence',target:'Addressee',play:'OverlapFloor',resume:'OverlapSignals'},
 media:{wire:'/media/engine/G711',echo:'TelephoneEcho',near:'NearSpeech',fork:'AtdSpeechCall',tick:'control/DetectorEvents',asr:'control/RecognitionWindow',response:'control/ReplyAudio',pcm:'audio/PlaybackWindow',sent:'PlaybackEvidence'},
 answer:{hint:'control/ConnectionHints',draft:'control/ReplyController',preview:'control/ReplyAudio',commit:'AtdTurns',permit:'policy/ReplyAuthorization',synth:'SynthesisQueue',deliver:'/provider/SpeechBackend',receipt:'PlaybackEvidence',memory:'AtdDialogue'},
 topology:{web:'/voicetest/VoiceTestSocket',api:'/diagnostics/DiagnosticController',client:'/sip/SdpOffer',db:'store/MysqlVoiceStore',java:'AtdComponents',rtp:'/media/MediaCoreSession',atd:'AtdSocket',gateway:'inference/LoopbackInference',speech:'inference/AcousticInference'},
 trace:{timing:'/service/GatewaySession',sdk:'/service/SessionManager',collector:'/service/SessionManager',journal:'/diagnostics/CallJournal',history:'/diagnostics/DiagnosticStore',read:'/diagnostics/DiagnosticController',reserve:'control/MeteredModel',usage:'store/Usage',settle:'store/MysqlVoiceStore'},
 recovery:{admit:'/sip/TelephoneSeat',session:'AtdSpeechCall',lag:'DetectorProgress',notice:'FailureNotice',error:'control/JavaSpeechController',asr:'AsrEndpoint',stop:'/service/GatewaySession',drain:'/service/SessionManager',verify:'@docs/verification/README.md'}
}
export function sourcePath(view,id){
 const file=implementation[view][id]
 if(file.startsWith('@'))return file.slice(1)
 return 'src/main/java/com/remond/speechgateway/'+(file.startsWith('/')?file.slice(1):'provider/atd/'+file)+'.java'
}
