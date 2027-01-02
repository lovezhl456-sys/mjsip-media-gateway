/**
 * 外部 WebSocket 的文本控制帧。代次和帧数不能由 JavaScript 隐式转换。
 * @param {unknown} value
 * @returns {{type:'clear',generation:number}|{type:'buffer',frames:number}}
 */
export function playbackMessage(value){
 if(value&&typeof value==='object'&&'type' in value){
   if(value.type==='buffer'&&'frames' in value&&typeof value.frames==='number'&&
      Number.isInteger(value.frames)&&value.frames>=2&&value.frames<=5)return {type:'buffer',frames:value.frames}
   if(value.type==='clear'&&'generation' in value&&typeof value.generation==='number'&&
      Number.isSafeInteger(value.generation)&&value.generation>0)return {type:'clear',generation:value.generation}
 }
 throw Error('播放控制无效')
}

/**
 * @param {unknown} event
 * @param {number} elapsed
 * @returns {{type:'connected',pt:0|8,journal:string,setup:number}|{type:'end',message:string,error:boolean}}
 */
export function callStatus(event,elapsed){
 if(!event||typeof event!=='object'||!('type' in event))throw Error('缺少拨测状态')
 if(event.type==='end'&&'message' in event&&typeof event.message==='string'&&'error' in event&&typeof event.error==='boolean'){
   return {type:'end',message:event.message,error:event.error}
 }
 if(event.type==='connected'&&'pt' in event&&(event.pt===0||event.pt===8)&&'journal' in event&&
    typeof event.journal==='string'&&Number.isFinite(elapsed)&&elapsed>=0){
   return {type:'connected',pt:event.pt,journal:event.journal,setup:Math.round(elapsed)}
 }
 throw Error('拨测状态无效')
}
