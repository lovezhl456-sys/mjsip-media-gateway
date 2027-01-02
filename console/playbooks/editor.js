import {esc,icon,options} from '../app/view.js'
import {kind,names,typeIcon,label,title,optional,edges} from './model.js'
import {rail,canvas} from './canvas.js'

const numberField=(name,text,val,min,max)=>`<label>${text}<input type="number" min="${min}" max="${max}" data-field="${name}" value="${esc(val)}"></label>`
function timing(node,type){
 const collecting=type==='collect',digits=String(node.pattern).match(/\{(\d+)\}/)?.[1]||6
 const hasKey=node.accept?.includes('keypad')
 return `<fieldset class="pb-fields"><legend>${collecting?'收号规则':'等待与重试'}</legend>
  ${collecting?`<div class="pb-checks">
   <label><input type="checkbox" data-channel="keypad" ${hasKey?'checked':''}>按键输入</label>
   <label><input type="checkbox" data-channel="spoken_digits" ${node.accept.includes('spoken_digits')?'checked':''}>口述数字</label>
  </div><small>话术可用 {{digits}} 表示主位数。</small>
  <label>用途<select data-field="field">${options([['order_suffix','订单尾号'],['extension','内部分机目录'],['code','通用数字校验'],...(!['order_suffix','extension','code'].includes(node.field)?[[node.field,node.field]]:[])],node.field)}</select></label>
  ${hasKey?`<div class="pb-pair"><label>收号结束<select data-field="keypad_finish">${options([['#','按井号'],['full','满位自动']],node.keypad_finish)}</select></label>
  <label>星号操作<select data-field="star">${options([['back','返回'],['clear','清空']],node.star||'back')}</select></label></div>`:''}
  ${node.keypad_finish!=='full'?`<label>其他允许位数<input data-field="also_digits" value="${esc(node.also_digits||'')}" placeholder="可选，用英文逗号分隔"></label>`:''}
  ${node.field==='extension'?`<label>登记分机<input data-field="extensions" value="${Object.keys(node.on).filter(k=>k.startsWith('match_')).map(k=>k.slice(6)).join(',')}" placeholder="0066,0088"></label>
  <small>下方为每个分机选择场景。未登记的号码按输入错误重试。</small>`:''}`:''}
  <div class="pb-pair">
   ${collecting?numberField('digits','号码位数',digits,1,18):''}
   ${numberField('retries','重试次数',node.retries??1,0,3)}
   ${numberField('total_timeout_ms','总时限（毫秒）',node.total_timeout_ms??15000,500,120000)}
   ${hasKey?numberField('inter_digit_timeout_ms','位间时限（毫秒）',node.inter_digit_timeout_ms??5000,200,120000):''}
  </div>
  <label>重试提示<input data-field="retry_say" maxlength="140" placeholder="留空重复原提示，可用 {{remaining}}" value="${esc(node.retry_say)}"></label>
 </fieldset>`
}
const hint={
 collect:'语音和按键共用同一组输入条件。',lookup:'只读查询已收集的订单号。服务故障与没有记录分别处理。',
 transfer:'由中控选择已登记的坐席。桥接完成之前只记录排队或接听状态。',
 service:'坐席离开后可恢复原场景，或进入指定场景。',booking:'自动核对日期、时间和人数。来电人修改条件后，必须重新听完问题并明确确认。',
 submit:'只接受上一场景确认过的条件。未知结果不会自动重提。',end:'文案发完后结束通话。',say:'收到最后一帧的发送回执后才会继续。'
}
function inspector({form,selected:id}){
 const node=form.scenes[id],type=kind(node)
 const available=Object.keys(form.scenes).map(key=>[key,`${title(key,form.scenes[key])} · ${key}`])
 if(type==='service')available.unshift(['resume_previous','恢复原场景'])
 const choices=optional[type]||[]
 const unused=choices.filter(key=>!Object.hasOwn(node.on||{},key))
 const links=edges(node)
 return `<aside class="pb-inspect">
  <div class="pb-spread"><strong>场景设置</strong>
  <div class="pb-row"><button type="button" data-pb="duplicate" class="text">复制</button>
    <button type="button" data-pb="remove" class="pb-danger" ${form.initial===id?'disabled title="请先更改入口场景"':''}>删除</button></div></div>
  <section class="pb-fields">
    <div class="pb-spread"><span class="pb-row">${icon(typeIcon[type],15)} ${esc(names[type])}</span>
     <button data-pb="rename" class="text mono" aria-label="重命名场景 ${esc(id)}">${esc(id)} ${icon('edit',13)}</button></div>
    ${node.action?`<code>${esc(node.action)}</code>`:''}
    ${hint[type]?`<small>${hint[type]}</small>`:''}
    ${['menu','collect','booking','say','end'].includes(type)?`<label>播报话术<textarea rows="3" data-field="say" maxlength="140" placeholder="输入来电人会听到的内容">${esc(node.say)}</textarea></label>`:''}
  </section>
  ${['menu','collect','booking'].includes(type)?timing(node,type):''}
  ${links.length||unused.length?`<fieldset class="pb-fields pb-rules"><legend>转到场景</legend>
    ${links.map(([event,to])=>`<div class="pb-rule">
      <label for="pb-to-${event}">${esc(label(event))}</label>
      <select id="pb-to-${event}" data-route="${event}">${!available.some(([key])=>key===to)?`<option value="${esc(to)}">未找到 ${esc(to)}</option>`:''}${options(available,to)}</select>
      ${choices.includes(event)?`<button data-drop="${event}" aria-label="移除${esc(label(event))}">${icon('close',14)}</button>`:'<span></span>'}
    </div>`).join('')}
    ${unused.length?`<div class="pb-add-rule"><select data-event-select aria-label="可添加的分支">${options(unused.map(key=>[key,label(key)]),unused[0])}</select>
     <button data-pb="add-rule" class="btn">${icon('add',14)}添加分支</button></div>`:''}
  </fieldset>`:''}
 </aside>`
}

export function editor(s){
 return `<div class="pb-designer">${rail(s.form,s.selected)}${canvas(s)}${inspector(s)}</div>`
}

export function script(s){
 return `<section class="pb-code"><div class="pb-spread">
   <div class="pb-row">${icon('terminal',16)}<strong>YAML 源文件</strong></div>
   <div class="pb-row"><button class="btn" data-pb="import">导入文件</button>
    <button class="btn" data-pb="export">${icon('export',15)}导出</button>
    <button class="btn primary" data-pb="visual">校验并返回图形编辑</button></div></div>
   <textarea spellcheck="false" aria-label="剧本 YAML" data-source>${esc(s.source)}</textarea>
   <small>使用已登记的动作名，不能写入任意服务地址、脚本和凭据。版本号在发布时由中控分配。图形编辑会重新排版 YAML。</small>
 </section>`
}

export function sceneForm(s,action){
 const editing=action==='rename'
 const select=action==='add'?`<label>场景类型<select name="type">${options(Object.entries(names),'say')}</select></label>`:''
 return `<div class="pb-fields">${select}<label>场景标识<input name="id" maxlength="48" pattern="[a-z][a-z0-9_]{0,47}" required autocomplete="off" autofocus
    value="${esc(editing?s.selected:action==='duplicate'?s.selected+'_copy':'')}" placeholder="例如 welcome"></label>
   <small>${editing?'将同步更新入口和所有指向它的分支。':'新增后请在上游场景选定该去向，然后校验。'}</small>
  </div>`
}

export function bookForm(s,create){
 return `<div class="pb-fields"><label>剧本名称<input required maxlength="40" autofocus name="name" value="${create?'':esc(s.form.name||s.form.id)}" placeholder="例如 营业时间咨询"></label>
  <label>剧本标识<input required maxlength="48" name="id" pattern="[a-z][a-z0-9_]{0,47}" value="${create?'':esc(s.form.id)}" placeholder="例如 business_hours"></label>
  ${create?`<label>起点<select name="base"><option value="new">服务菜单模板</option><option value="directory">四位分机目录</option><option value="copy">复制当前流程</option></select></label>`:
     `<label>接通后的入口场景<select name="initial">${options(Object.entries(s.form.scenes).map(([id,node])=>[id,title(id,node)+' · '+id]),s.form.initial)}</select></label>
     <small>变更剧本标识将另存为新草稿。旧版本与号码绑定保留。</small>`}
  </div>`
}
