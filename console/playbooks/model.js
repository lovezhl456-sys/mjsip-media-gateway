// 表单只管理可声明的字段，所有转移条件仍由 Java 编译器裁决。
const words={
 menu:'服务菜单',collect:'收集订单号',lookup:'查询订单',shipped:'已发货',missing:'未查到订单',
 unavailable:'查询不可用',ambiguous:'多笔匹配',denied:'无查询权限',booking:'预约条件',submit:'提交预约',
 booked:'预约成功',declined:'未获受理',pending:'等待业务回执',not_sent:'请求未送出',cancelled:'取消预约',
 assistance:'请求坐席',in_service:'人工服务',no_seat:'无可用坐席',rejected_seat:'坐席未接听',busy:'坐席繁忙',
 goodbye:'结束通话',resume_previous:'恢复原场景'
}
export const names={menu:'菜单',collect:'收号',lookup:'查单',booking:'预约核对',submit:'提交预约',transfer:'请求人工',
 service:'人工服务',say:'播报',end:'结束通话'}
export const events={
 intent_query_order:'说「查订单」',intent_booking:'说「预约」',intent_human:'说「转人工」',
 valid:'收号有效',cancelled:'已取消',exhausted:'重试用尽',after_sent:'播完后',confirmed:'已明确确认',
 shipped:'已发货',missing:'查无记录',ambiguous:'多笔匹配',unauthorized:'未授权',unavailable:'服务不可用',
 accepted:'已受理',rejected:'拒绝',unknown:'结果未明',bridged:'已桥接',returned_to_ai:'回到 AI',
 timeout:'超时',busy:'忙线'
}
const more={
 digit_count:'收号位数',cleared:'重新输入',unknown_extension:'分机未登记',control_suspended:'人工控制',control_resumed:'回到剧本',
 answered:'来电接通',collected:'收号完成',retry:'重新提示',prompt:'发起播报',prompt_revoked:'播报中断',
 delivered:'完整送达',requested:'发出业务请求',late_result:'迟到回执已隔离',revoked:'撤销回答资格',
 conditions_changed:'预约条件已更改',confirmation_accepted:'核对通过',confirmation_denied:'尚未完成核对',
 transaction:'业务回执',adapter:'业务响应',result:'收到结果',finished:'通话结束',seat_queued:'人工排队中',
 seat_answering:'坐席正在接听',seat_bridged:'坐席已接通',seat_active:'人工服务中',seat_rejected:'坐席拒接',
 seat_cancelled:'退出排队',seat_timeout:'坐席超时',seat_unavailable:'无坐席能力',seat_busy:'坐席忙',
 seat_returned_to_ai:'坐席已离开',restart:'重新收号',input_ignored:'忽略重复输入',paused:'暂缓回答',
 withdrawal_too_late:'请求已送出',duplicate_blocked:'拦截重复提交',awaiting_receipt:'等待回执',
 return_to_start:'返回入口',interruption:'来电人打断',prompt_abandoned:'放弃未发完的提示',
 hangup:'对方挂机',end_call:'剧本挂机',limit:'达到上限',no_input:'无有效输入',invalid_digits:'位数不符',
 confirmation:'核对问题',keypad:'电话按键',keypad_in_progress:'已采用按键',spoken_digits:'口述数字',
 inter_digit:'两位之间',total:'整轮',sample:'模拟业务',receipt:'已核对回执',http_503:'业务服务 503',
 LOOKUP:'订单查询',SUBMIT:'提交预约',TRANSFER:'转人工',none:'尚未提交',submitted:'已送出',
 invalid_key:'没有此按键',unknown_intent:'未识别意图',no_edit:'没有明确修改',corrected:'已改口',unavailable:'不可用',
 local:'本机归档',received:'已投递',pending:'等待投递',failed:'投递失败',queued:'排队',answering:'接听中',
 media_connected:'媒体已接通',simulation:'模拟结果',peer_hangup:'坐席离线',not_dispatched:'未送出'
}
export const label=key=>/^match_[0-9]+$/.test(key)?'分机 '+key.slice(6):/^key_[0-9]$/.test(key)?'按 '+key.slice(4):events[key]||more[key]||key
export const typeIcon={menu:'flow',collect:'list',lookup:'search',booking:'calendar',submit:'checkCircle',transfer:'head',
 service:'person',say:'bubble',end:'hangup'}
const actions={order_status_read:'lookup',request_after_sales_seat:'transfer',collect_booking:'booking',submit_booking:'submit',end_call:'end'}
export function kind(node){
 if(!node)return 'say'
 if(node.action)return actions[node.action]||'say'
 if(node.field)return 'collect'
 if(node.after_sent!==undefined)return 'say'
 return node.on?.returned_to_ai!==undefined?'service':'menu'
}
export function title(id,node){
 return words[id]||node?.say?.slice(0,12)||id
}
export function subtitle(node){
 return node?.say||({lookup:'按已核对的号码查询',transfer:'交给已登记的本机坐席',service:'人工通话期间暂停 AI',submit:'使用核对后的预约条件',end:'本通在此结束'})[kind(node)]||'未填写话术'
}
export const menuEvents=[...Array.from({length:10},(_,i)=>'key_'+i),'intent_query_order','intent_human','intent_booking','cancelled','exhausted']
export const optional={menu:menuEvents,collect:['intent_human'],booking:['intent_human'],transfer:['busy','rejected','timeout']}
export function scene(type,initial){
 const link=keys=>Object.fromEntries(keys.map(key=>[key,initial]))
 switch(type){
  case 'menu':return {say:'请按一继续。',on:{key_1:initial}}
  case 'collect':return {say:'请说出订单号后六位，或用按键输入后按井号。',field:'order_suffix',pattern:'^[0-9]{6}$',
    accept:['spoken_digits','keypad'],keypad_finish:'#',total_timeout_ms:15000,inter_digit_timeout_ms:5000,retries:1,
    on:link(['valid','exhausted','cancelled'])}
  case 'lookup':return {action:'order_status_read',argument:'order_suffix',on:link(['shipped','missing','ambiguous','unauthorized','unavailable'])}
  case 'transfer':return {action:'request_after_sales_seat',on:{...link(['unavailable','cancelled']),bridged:'in_service'}}
  case 'service':return {on:{returned_to_ai:'resume_previous'}}
  case 'booking':return {action:'collect_booking',say:'请说日期、时间和人数。',on:{...link(['cancelled','exhausted']),confirmed:'submit'}}
  case 'submit':return {action:'submit_booking',on:link(['accepted','rejected','unknown','unavailable'])}
  case 'end':return {action:'end_call',say:'感谢来电，再见。'}
  default:return {say:'接下来为您返回菜单。',after_sent:initial}
 }
}
export function directory(id,name){
 return {id,name,version:1,initial:'extension',scenes:{
   extension:{say:'请直接输入四位分机号。咨询请按零零六六，服务请按零零八八。按星号返回前台。',field:'extension',
    pattern:'^[0-9]{4}$',accept:['keypad'],keypad_finish:'full',star:'back',total_timeout_ms:15000,
    inter_digit_timeout_ms:4000,retries:1,retry_say:'分机无效或输入超时，请重新输入四位分机号。',
    on:{match_0066:'consult',match_0088:'service_menu',cancelled:'front',exhausted:'front'}},
   consult:{say:'您已进入咨询菜单。请按一听营业时间，按零返回。',on:{key_1:'hours',key_0:'extension',exhausted:'front'}},
   service_menu:{say:'您已进入服务菜单。按一返回前台，按零结束。',on:{key_1:'front',key_0:'goodbye',exhausted:'front'}},
   front:{say:'这里是前台。按一重新输入分机号，按零结束。',on:{key_1:'extension',key_0:'goodbye',exhausted:'goodbye'}},
   hours:{say:'服务时间为工作日上午九点至下午五点。',after_sent:'front'},goodbye:scene('end','front')}}
}
export function fresh(id,name){
 return {id,name,version:1,initial:'menu',scenes:{menu:{say:'您好，按一听服务时间，按零结束通话。',on:{key_1:'hours',key_0:'goodbye'}},
    hours:{say:'本机测试服务时间为工作日上午九点至下午五点。',after_sent:'menu'},goodbye:scene('end','menu')}}
}
export const edges=node=>node?.after_sent!==undefined?[['after_sent',node.after_sent]]:Object.entries(node?.on||{})
export function outgoing(node){
 const groups=new Map()
 for(const [event,to] of edges(node))groups.set(to,[...(groups.get(to)||[]),event])
 return [...groups].map(([to,events])=>({to,events}))
}
export function rename(form,old,next){
 if(next===old)return
 if(!validId(next)||Object.hasOwn(form.scenes,next))throw Error('请使用不重复的小写英文标识，可含数字和下划线。')
 form.scenes=Object.fromEntries(Object.entries(form.scenes).map(([id,node])=>[id===old?next:id,node]))
 if(form.initial===old)form.initial=next
 for(const node of Object.values(form.scenes)){
   if(node.after_sent===old)node.after_sent=next
   for(const [event,to] of Object.entries(node.on||{}))if(to===old)node.on[event]=next
 }
}
export const validId=id=>/^[a-z][a-z0-9_]{0,47}$/.test(id)&&!['resume_previous','constructor','prototype'].includes(id)
export const incoming=(form,id)=>Object.keys(form.scenes).filter(key=>key!==id&&edges(form.scenes[key]).some(([,to])=>to===id))
export function changeTarget(node,event,value){
 if(event==='after_sent')node.after_sent=value
 else node.on[event]=value
}
export function levels(form){
 const open=[form.initial],depth=new Map([[form.initial,0]]),result=[]
 for(let i=0;i<open.length;i++){
   const id=open[i],n=depth.get(id)
   if(!form.scenes[id])continue
   ;(result[n]??=[]).push(id)
   for(const {to} of outgoing(form.scenes[id])){
     if(!depth.has(to)&&Object.hasOwn(form.scenes,to)){open.push(to);depth.set(to,n+1)}
   }
 }
 const orphan=Object.keys(form.scenes).filter(id=>!depth.has(id))
 if(orphan.length)result.push(orphan)
 return result.filter(Boolean)
}
export function normalize(form){
 const data=structuredClone(form)
 if(!data.name)data.name=data.id
 for(const node of Object.values(data.scenes||{})){
  for(const field of ['retries','total_timeout_ms','inter_digit_timeout_ms']){
   if(node[field]!==undefined&&/^(0|[1-9][0-9]{0,6})$/.test(node[field]))node[field]=Number(node[field])
  }
 }
 return data
}
