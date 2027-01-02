/**
 * @typedef {{revision:number, generation:number, playId:string, bridgeId:string, muteInput:boolean, muteOutput:boolean}} Controls
 * @typedef {{callId:string, leg:string, attemptId:string, controls:Controls}} Line
 * @typedef {{callId:string, leg:string, expectedRevision:number, generation:number}} Target
 * @typedef {{commandId:string, expiresAt:number, target:Target}} Envelope
 * @typedef {{action:'play',clip:string,mode:'ifIdle'|'replace'|'enqueue',direction:'output'}
 * | {action:'pausePlayback'|'resumePlayback'|'stop',playId:string}
 * | {action:'hold'|'resumeCall'|'requestTransfer'}
 * | {action:'setMute',direction:'input'|'output',muted:boolean}
 * | {action:'cancelTransfer',attemptId:string}
 * | {action:'bridge',scope:'resumeBoth',peer:Target}
 * | {action:'unbridge',scope:'resumeBoth',peer:Target,bridgeId:string}
 * | {action:'unbridge',scope:'releaseSeat',bridgeId:string}
 * | {action:'hangup',scope:'leg'|'all'}} Action
 */

/** @param {Line} line @returns {Target} */
function target(line){
 return {callId:line.callId,leg:line.leg,generation:line.controls.generation,expectedRevision:line.controls.revision}
}

/**
 * 从点击当时的两腿快照构造正文，网络、计时和用户确认留在操作台。
 * @param {string} name
 * @param {Line} line
 * @param {{id:string, expiresAt:number, clip:string, peer?:Line}} choice
 * @returns {(Envelope & Action) | null}
 */
export function command(name,line,choice){
 const c=line.controls
 const base={commandId:choice.id,expiresAt:choice.expiresAt,target:target(line)}
 switch(name){
   case 'hold':case 'resumeCall':case 'requestTransfer':return {...base,action:name}
   case 'play':case 'enqueue':
     return {...base,action:'play',clip:choice.clip,direction:'output',
       mode:name==='enqueue'?'enqueue':c.playId?'replace':'ifIdle'}
   case 'pausePlayback':case 'resumePlayback':case 'stop':return {...base,action:name,playId:c.playId}
   case 'input':case 'output':return {...base,action:'setMute',direction:name,muted:!(name==='input'?c.muteInput:c.muteOutput)}
   case 'cancelTransfer':return {...base,action:name,attemptId:line.attemptId}
   case 'releaseSeat':return {...base,action:'unbridge',scope:'releaseSeat',bridgeId:c.bridgeId}
   case 'bridge':case 'unbridge':
     if(!choice.peer)return null
     return name==='bridge'?{...base,action:name,scope:'resumeBoth',peer:target(choice.peer)}
      :{...base,action:name,scope:'resumeBoth',peer:target(choice.peer),bridgeId:c.bridgeId}
   case 'hangup':case 'all':return {...base,action:'hangup',scope:name==='all'?'all':'leg'}
   default:return null
 }
}

/** @param {unknown} body @param {string} commandId */
export function receipt(body,commandId){
 if(!body||typeof body!=='object'||!('commandId' in body)||body.commandId!==commandId||
   !('ref' in body)||typeof body.ref!=='string'||!('error' in body)||body.error!==''||
   !('state' in body)||!['done','queued','ending','cancelling'].includes(String(body.state))||typeof body.state!=='string')
   throw Error('呼控回执与请求不符，请刷新通话后核对')
 return {commandId,state:body.state,ref:body.ref}
}
