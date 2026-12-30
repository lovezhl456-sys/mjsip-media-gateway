// 私有 voice-test.v1 的最小 SIP 客户端。所有请求和应答始终沿原连接传送。
const token=()=>crypto.randomUUID().replaceAll('-','')
const branch=()=>'z9hG4bK-'+token()
const crlf='\r\n'
const bytes=value=>new TextEncoder().encode(value).length
const reasons={403:'当前连接没有拨测权限',404:'此号码未开通网页拨测',415:'会话描述格式不兼容',
  481:'通话已结束',486:'语音席位忙，请稍后再拨',487:'已取消',488:'音频格式协商失败',503:'分机尚未就绪，请检查运行状态或剧本绑定'}

export function parseSip(raw){
 const split=raw.indexOf('\r\n\r\n')
 if(split<0||raw.length>8192)throw Error('无效的 SIP 消息')
 const body=raw.slice(split+4),[start,...lines]=raw.slice(0,split).split(crlf)
 const headers=new Map()
 for(const line of lines){
   const i=line.indexOf(':'),key=line.slice(0,i).toLowerCase()
   if(i<=0||headers.has(key))throw Error('无效的 SIP 头')
   headers.set(key,line.slice(i+1).trim())
 }
 const get=k=>headers.get(k)||''
 if(String(bytes(body))!==get('content-length'))throw Error('SIP 消息长度不符')
 const status=/^SIP\/2.0 (\d{3}) /.exec(start)
 const seq=/^(\d+) ([A-Z]+)$/.exec(get('cseq'))
 if(!seq||(!status&&start!=='BYE sip:browser@voice.invalid SIP/2.0'))throw Error('不支持的 SIP 消息')
 return {get,body,code:status?Number(status[1]):0,seq:Number(seq[1]),method:seq[2]}
}

function description(sdp){
 const lines=sdp.split(crlf),media=lines.filter(line=>line.startsWith('m='))
 const match=/^m=audio 9 X-VOICE-WS\/RTP\/AVP (0|8)$/.exec(media[0])
 if(!match||media.length!==1||!lines.includes('a=ptime:20')||!lines.includes('a=sendrecv'))throw Error('不支持的音频格式')
 return Number(match[1])
}

export class PhoneDialog {
 constructor(number,send,emit){
   if(!['9989','9988'].includes(number))throw Error('仅支持 9989 和 9988 内部分机')
   this.send=send;this.emit=emit
   this.uri='sip:'+number+'@voice.invalid'
   this.id=token()+'@client.invalid'
   this.from='<sip:browser@voice.invalid>;tag='+token()
   this.destination='<'+this.uri+'>'
   this.to=this.destination
   this.initial=branch()
   this.state='new'
 }
 request(method,via,body=''){
   const headers=[`${method} ${this.uri} SIP/2.0`,'Via: SIP/2.0/WS client.invalid;branch='+via,
    'Max-Forwards: 1','From: '+this.from,'To: '+(method==='CANCEL'?this.destination:this.to),
    'Call-ID: '+this.id,`CSeq: ${method==='BYE'?2:1} ${method}`]
   if(body)headers.push('Contact: <sip:browser@voice.invalid>','Content-Type: application/sdp')
   this.send([...headers,'Content-Length: '+bytes(body),'',body].join(crlf))
 }
 invite(){
   if(this.state!=='new')return
   this.state='inviting'
   const body=['v=0','o=- '+Date.now()+' 1 IN IP4 127.0.0.1','s=Voice Test','c=IN IP4 127.0.0.1','t=0 0',
     'm=audio 9 X-VOICE-WS/RTP/AVP 0 8','a=rtpmap:0 PCMU/8000','a=rtpmap:8 PCMA/8000','a=ptime:20','a=sendrecv',''].join(crlf)
   this.request('INVITE',this.initial,body)
 }
 stop(){
   this.cancelled=true
   if(this.state==='active'){
     this.state='ending'
     this.byeBranch=branch()
     this.request('BYE',this.byeBranch)
   }else if(this.state==='trying'){
     this.state='cancelling'
     this.request('CANCEL',this.initial)
   }
 }
 receive(raw){
   const {get,body,code,seq,method}=parseSip(raw)
   if(get('call-id')!==this.id)return
   if(!code){
     if(method!=='BYE'||get('to')!==this.from||get('from')!==this.to||!['active','ending'].includes(this.state))return
     this.send(['SIP/2.0 200 OK','Via: '+get('via'),'From: '+get('from'),'To: '+get('to'),
      'Call-ID: '+this.id,'CSeq: '+get('cseq'),'Content-Length: 0','',''].join(crlf))
     this.end('对端已挂断')
     return
   }
   if(get('from')!==this.from)return
   if(method==='BYE'){
     if(this.state==='ending'&&seq===2&&get('to')===this.to&&get('via').endsWith('branch='+this.byeBranch)&&code>=200)
       this.end('通话结束')
     return
   }
   if(method!=='INVITE'||seq!==1||!get('via').endsWith('branch='+this.initial))return
   if(code<200){
     if(this.state==='inviting'){
       this.state='trying'
       if(this.cancelled)this.stop()
     }
     return
   }
   if(!get('to').startsWith(this.destination+';tag='))throw Error('通话标识不符')
   if(this.state==='active'||this.state==='ending'){
     if(code===200&&get('to')===this.to)this.request('ACK',this.ackBranch)
     return
   }
   if(this.state==='done')return
   this.to=get('to')
   this.ackBranch=code<300?branch():this.initial
   this.request('ACK',this.ackBranch)
   if(code>=300){
     this.end(reasons[code]||'呼叫失败（'+code+'）',code!==487)
     return
   }
   this.state='active'
   if(this.cancelled){this.stop();return}
   const journal=get('x-voice-journal')
   this.emit({type:'connected',pt:description(body),journal:/^[a-f0-9-]{36}$/.test(journal)?journal:''})
 }
 end(message,error=false){
   this.state='done'
   this.emit({type:'end',message,error})
 }
}
