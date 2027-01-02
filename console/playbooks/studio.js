import {esc,icon,options} from '../app/view.js'
import {client,download} from './client.js'
import {Session} from './session.js'
import {rememberFocus,rememberList,moveInList} from './navigation.js'
import {editor,script,bookForm,sceneForm} from './editor.js'
import {prepareGraph} from './canvas.js'
import {simulation} from './simulator.js'
import {release,runs} from './evidence.js'

const tabs={design:'流程设计',simulate:'模拟对话',versions:'发布与回退',runs:'运行记录'}
const actions={new:'新建剧本',settings:'剧本设置',add:'新增场景',duplicate:'复制场景',rename:'重命名场景'}
const views={design:editor,source:script,simulate:simulation,versions:release,runs}

function shell(s){
 const {form,info,number,tab,dirty}=s
 const choices=info.drafts.filter(d=>d.id!==form.id).map(d=>[d.id,d.name])
 const active=info.bindings[number]
 const boundElsewhere=active&&active.split('@')[0]!==form.id
 return `<div class="pb-heading">
   <div class="pb-title">
     <h1>业务剧本</h1>
     <label class="select"><select data-draft aria-label="选择剧本">${options([[form.id,form.name||form.id],...choices],form.id)}</select>${icon('down',14)}</label>
     <button class="btn plain square" data-pb="new" title="新建剧本" aria-label="新建剧本">${icon('add')}</button>
     <span class="pb-state" data-state>${dirty?'未保存':'已保存'}</span>
   </div>
   <div class="pb-row">
     <button class="btn plain" data-pb="source">${icon('terminal',15)} YAML</button>
     <button class="btn" data-pb="check">${icon('checkCircle',15)}校验</button>
     <button class="btn" data-pb="save">${icon('save',15)}保存草稿</button>
     <button class="btn primary" data-pb="publish" ${dirty||!s.checked?'disabled title="请先校验并保存草稿"':''}>发布到分机 ${icon('arrow',15)}</button>
   </div>
  </div>
  <div class="pb-shell panel">
   <header class="pb-tabs">
    <div class="pb-row">${Object.entries(tabs).map(([key,name])=>`<button data-tab="${key}" aria-current="${tab===key||tab==='source'&&key==='design'}">${name}</button>`).join('')}</div>
    <div class="pb-row">
     <small>${info.demo?'模拟业务':'本机业务'} · ${info.seats?'可请求坐席':'无坐席'}</small>
     <button class="pb-active-line" data-tab="versions" title="${esc(active||'未绑定')}"><i class="${active?'on':''}"></i>${esc(number)} · ${active?(boundElsewhere?'其他剧本':'v'+esc(active.split('@')[1])):'停用'}</button>
     ${info.bindings['9988']?`<button class="text" data-pb="dial">${icon('phone',14)}试拨 9988</button>`:''}
    </div>
   </header>
   <div data-error role="alert" class="pb-error" hidden></div>
   <div class="pb-content">${views[tab](s)}</div>
  </div>
  <div class="pb-foot"><span>${info.archiveErrors?'有 '+info.archiveErrors+' 次归档异常，请核对本机存储。':'发布与回退只影响新来电。通话中保留接通时的版本。'}</span>
   <span data-check>${s.checked?'校验通过 · '+Object.keys(form.scenes).length+' 个场景':'待校验'}</span></div>
  <input type="file" data-file hidden accept=".yaml,.yml,text/yaml,application/yaml">
  <dialog aria-labelledby="pb-modal-title" data-popup></dialog>`
}

function ask(root,title,content,yes='确定'){
 const prior=root.querySelector('[data-popup]')
 const dialog=prior.cloneNode(false)
 prior.replaceWith(dialog)
 dialog.innerHTML=`<form><div class="pb-spread"><h2 id="pb-modal-title">${esc(title)}</h2>
   <button class="btn square plain" type="button" aria-label="关闭窗口" data-cancel>${icon('close')}</button></div>
   ${content}<div class="pb-row"><button class="btn" type="button" data-cancel>取消</button>
   <button class="btn primary" type="submit">${esc(yes)}</button></div></form>`
 return new Promise(resolve=>{
   dialog.onclose=()=>resolve(null)
   dialog.onkeydown=e=>{
     if(e.key!=='Tab')return
     const controls=dialog.querySelectorAll('button:enabled,input:enabled,select:enabled')
     const first=controls[0],last=controls[controls.length-1]
     if(e.shiftKey?e.target===first:e.target===last){
       e.preventDefault()
       if(e.shiftKey)last.focus()
       else first.focus()
     }
   }
   dialog.querySelectorAll('[data-cancel]').forEach(button=>button.onclick=()=>dialog.close())
   dialog.querySelector('form').onsubmit=e=>{
     e.preventDefault()
     const values=Object.fromEntries(new FormData(e.target))
     dialog.close();resolve(values)
   }
   dialog.showModal()
 })
}

export function createStudio(main,{toast,launchTest,showPlaybookSeat}){
 const s=new Session(client(showPlaybookSeat))
 let root,busy=false,attached=false,dirtyField,launchId=0
 function error(message,reload=false){
   if(!attached)return
   const el=root.querySelector('[data-error]')
   if(!el){toast(message);return}
   el.hidden=false
   el.innerHTML=`<span>${esc(message)}</span>${reload?'<button class="text" data-pb="reload">重新读取</button>':''}
   <button class="text" data-pb="dismiss" aria-label="关闭提示">${icon('close',14)}</button>`
 }
 function updateDirty(){
   root.querySelector('[data-state]').textContent=s.dirty?'未保存':'已保存'
   root.querySelector('[data-check]').textContent=s.checked?'校验通过 · '+Object.keys(s.form.scenes).length+' 个场景':'待校验'
   root.querySelector('[data-pb="publish"]').disabled=s.dirty||!s.checked
   const undo=root.querySelector('[data-pb="undo"]')
   if(undo)undo.disabled=!s.undo.length
 }
 function search(){
   let count=0
   for(const b of root.querySelectorAll('[data-terms]')){
     b.hidden=!b.dataset.terms.toLowerCase().includes((s.search||'').toLowerCase())
     if(!b.hidden)count++
   }
   const empty=root.querySelector('[data-no-scenes]')
   if(empty)empty.hidden=!!count
 }
 function draw(){
   if(!attached||!s.info)return
   const restoreList=rememberList(root)
   const same=root.dataset.selected===s.selected
   const top=same?root.querySelector('.pb-inspect')?.scrollTop||0:0
   root.dataset.selected=s.selected
   root.innerHTML=shell(s)
   dirtyField=null
   if(s.tab==='design'){
     root.querySelector('[data-search]').value=s.search||''
     search()
     root.querySelector('.pb-inspect').scrollTop=top
     prepareGraph(root,s)
   }
   restoreList()
   const log=root.querySelector('.pb-chat-log')
   if(log)log.scrollTop=log.scrollHeight
 }
 async function run(task){
   if(busy)return
   busy=true
   root.setAttribute('aria-busy','true')
   const msg=root.querySelector('[data-error]')
   if(msg)msg.hidden=true
   const restoreFocus=rememberFocus(root)
   const frozen=[...root.querySelectorAll(':scope > .pb-heading,:scope > .pb-shell')]
   frozen.forEach(el=>el.inert=true)
   try{
     await task()
   }catch(err){
     error(err.name==='TimeoutError'?'操作超时，请重新读取并核对当前版本。':err.message,[409,403].includes(err.status)||err.name==='TimeoutError')
   }finally{
     frozen.forEach(el=>el.inert=false)
     busy=false
     root.removeAttribute('aria-busy')
     if(attached)restoreFocus()
   }
 }
 async function discard(){
   return !s.dirty||!!await ask(root,'放弃未保存的修改？','<p>草稿尚未保存。继续会丢失本次修改，已发布版本不受影响。</p>','放弃修改')
 }
 async function tab(key){
   if(key===s.tab)return
   if(key==='source'){
     if(!s.checked){
       try{await s.check()}catch{ s.source=JSON.stringify(s.form,null,2) }
     }
   }else if(s.tab==='source'||key==='simulate')await s.check()
   if(key==='simulate'&&!s.sim)await s.simulate()
   if(key==='versions')await s.release()
   if(key==='runs')await s.reports()
   s.tab=key;draw()
 }
 async function bind(action){
   if(s.dirty||!s.checked)throw Error('请先校验并保存草稿，再更改号码绑定。')
   const item=s.versionData
   const target=action==='restore'?item.name+' · v'+item.version:s.form.name
   const title=({publish:'发布到分机',restore:'切换生效版本',disable:'停用剧本分机'})[action]
   const detail=action==='disable'?'停用后该测试分机拒绝新来电。':`将使用 <b>${esc(target)}</b>${action==='publish'?' 的已保存草稿生成新版本':''}。`
   const chosen=await ask(root,title,`<div class="pb-fields"><label>目标分机<select name="number">${options((action==='publish'?s.info.numbers:[s.number]).map(n=>[n,n+' · '+(s.info.bindings[n]||'未启用')]),s.number)}</select></label>
     <p>${detail}已接通的电话继续原流程。</p></div>`,title)
   if(!chosen)return
   s.number=chosen.number
   await s.bind(action,action==='restore'?{id:item.id,version:item.version}:{})
   draw();toast(title+'成功 · '+s.number)
 }

 async function click(b){
   const d=b.dataset,a=d.pb
   if(d.tab)return tab(d.tab)
   if(d.scene){s.select(d.scene);draw();return}
   if(d.drop)s.change(d)
   if(d.version)await s.release(d.version)
   if(d.run)await s.inspect(d.run)
   if(d.compare)await s.inspect(d.compare,true)
   if(d.retry){
     if(!await ask(root,'重投结束摘要？','<p>将沿用原业务事件编号，仅重投摘要。不会重新提交订单或预约。</p>','重投摘要'))return
     await s.api.execute('retry',{id:d.retry});await s.reports()
   }
   if(d.step)await s.step(d.step)
   if(d.speech)await s.step({type:'speech',value:d.speech})
   if(d.key)await s.step({type:'key',value:d.key})
   if(d.result)await s.step({type:'result',value:d.result,reference:Number(d.ref)})
   if(d.example!==undefined){
     try{await s.example(Number(d.example))}catch(err){draw();throw err}
   }
   if(Object.hasOwn(actions,a)){
     if(a==='new'&&!(await discard()))return
     const fields=['new','settings'].includes(a)?bookForm(s,a==='new'):sceneForm(s,a)
     const values=await ask(root,actions[a],fields)
     if(!values)return
     s.configure(a,values)
   }
   switch(a){
    case 'dismiss':root.querySelector('[data-error]').hidden=true;return
    case 'reload':if(!(await discard()))return;await s.load(s.form.id);break
    case 'publish':case 'restore':case 'disable':return bind(a)
    case 'source':return tab('source')
    case 'visual':return tab('design')
    case 'dial':launchTest('9988');return
    case 'check':await s.check();updateDirty();toast('校验通过 · '+Object.keys(s.form.scenes).length+' 个场景');return
    case 'save':{
      if(s.tab==='source'||s.imported||s.form.id!==s.originalId){
        const previous=s.originalId
        await s.check()
        if((s.imported||s.form.id!==previous)&&s.info.drafts.some(item=>item.id===s.form.id)
          &&!await ask(root,'覆盖已存在的草稿？',`<p>已存在 ${esc(s.form.id)}，继续会替换同名草稿的内容。</p>`,'覆盖草稿'))return
      }
      await s.save();toast('草稿已保存，当前来电版本不变');break
    }
    case 'import':root.querySelector('[data-file]').click();return
    case 'export':download(s.form.id,s.source);return
    case 'release-export':download(s.versionData.id+'-v'+s.versionData.version,s.versionData.source);return
    case 'copy-release':
     if(!await discard())return
     await s.open(s.versionData.source,true);toast('已载入只读快照，保存后更新草稿');break
    case 'remove':{
     const refs=s.references()
     if(refs.length)throw Error('请先修改这些场景的去向再删除 · '+refs.join('、'))
     if(!await ask(root,'删除场景',`<p>从编辑中的剧本删除“${esc(s.selected)}”？已发布的版本不受影响。</p>`,'删除'))return
     s.remove();break
    }
    case 'add-rule':s.change({route:root.querySelector('[data-event-select]').value},s.form.initial);break
    case 'undo':case 'redo':s.rewind(a);break
    case 'focus':case 'map':s.map=a==='map';break
    case 'less':case 'more':s.zoom=Math.max(.4,Math.min(1.6,s.zoom+(a==='less'?-.15:.15)));break
    case 'step-back':s.back();break
    case 'reset-sim':await s.simulate();break
    case 'refresh-runs':await s.reports();break
    case 'stop-compare':s.compared=null;s.other=null;break
   }
   draw()
 }
 function input(el){
   const d=el.dataset
   if(d.search!==undefined){s.search=el.value;search();return}
   if(d.source!==undefined){
     s.source=el.value;s.dirty=true;s.formChanged=false;s.checked=false;s.sim=null
     s.undo=[];s.redo=[];updateDirty();return
   }
   if(d.field && d.field!=='extensions' && el.tagName!=='SELECT'){
     const before=dirtyField===el?s.undo.pop():null
     s.change(d,el.value)
     if(before)s.undo[s.undo.length-1]=before
     dirtyField=el
     if(d.field==='say')root.querySelector('.pb-source p')?.replaceChildren(document.createTextNode(el.value))
     updateDirty()
   }
 }
 async function change(el){
   const d=el.dataset
   if(d.draft!==undefined){
     const draft=s.info.drafts.find(item=>item.id===el.value)
     if(!draft||!await discard()){el.value=s.form.id;return}
     await s.open(draft.source)
   }else if(d.number!==undefined){
     s.number=el.value
     await s.release()
   }else if(d.file!==undefined){
     const file=el.files[0]
     if(!file)return
     el.value=''
     if(file.size>196608)throw Error('文件太大，请选择单个 YAML 剧本。')
     if(!await discard())return
     const source=await file.text()
     s.imported=true
     s.source=source;s.dirty=true;s.checked=false;s.sim=null;s.tab='source'
     draw()
     await s.check()
     toast('已读入文件，请核对后保存')
   }else if(d.field==='extensions'||(d.field && el.tagName==='SELECT')){
     if(d.field==='extensions'&&!/^[0-9]{1,18}(?:[,， ]+[0-9]{1,18})*$/.test(el.value)){
       draw();throw Error('请输入完整的分机号码，用逗号分隔。')
     }
     s.change(d,el.value)
   }else if(d.channel||d.route){
     try{s.change(d,el.value,el.checked)}catch(err){draw();throw err}
   }else return
   draw()
 }
 function listen(){
   root.onclick=e=>{
     const button=e.target.closest('button')
     if(!button||button.disabled||button.closest('dialog')||button.type==='submit'&&button.form)return
     if(button.dataset.pb==='retry-service'){start();return}
     run(()=>click(button))
   }
   root.oninput=e=>{if(!busy)input(e.target)}
   root.onchange=e=>{
     if(e.target.matches('[data-draft],[data-number],[data-file],[data-channel],[data-route]'))run(()=>change(e.target))
   }
   root.onfocusout=e=>{if(e.target===dirtyField)dirtyField=null}
   root.onsubmit=e=>{
     if(!e.target.hasAttribute('data-talk'))return
     e.preventDefault()
     const el=e.target.querySelector('input'),value=el.value.trim()
     if(value)run(async()=>{await s.step(value);draw();root.querySelector('[data-talk] input')?.focus()})
   }
   root.onkeydown=e=>{
     if(e.target.closest('dialog'))return
     moveInList(e)
     if((e.metaKey||e.ctrlKey)&&e.key.toLowerCase()==='s'){e.preventDefault();run(()=>click(root.querySelector('[data-pb="save"]')))}
   }
 }
 async function start(runId){
   const token=++launchId
   root.innerHTML='<div class="empty"><h3>正在读取分机和草稿…</h3></div>'
   try{
     if(!s.info||(!s.dirty&&!s.sim))await s.load(s.form?.id)
     if(runId&&/^[a-f0-9-]{36}$/.test(runId)){
       s.tab='runs'
       await s.reports(runId)
     }
     if(attached&&launchId===token)draw()
   }catch(err){
     if(!attached||token!==launchId)return
     root.innerHTML=`<section class="empty panel"><h2>暂时无法读取业务剧本</h2><p>${esc(err.message)}</p>
       <p>剧本与电话共用本机服务。启动后可继续编辑、演练和查看版本。</p>
       <div class="pb-row"><a class="btn" href="http://127.0.0.1:8790/#telephone" rel="noopener" target="_blank">电话管理 ${icon('external',15)}</a>
       <button class="btn primary" data-pb="retry-service">重新读取</button></div></section>`
   }
 }
 window.addEventListener('beforeunload',e=>{if(s.dirty){e.preventDefault();e.returnValue=''}})
 return {
   attach(id){
     attached=true
     root=document.createElement('section')
     root.className='pb-studio';main.replaceChildren(root)
     listen();start(id)
   },
   detach(){
     attached=false;launchId++
     root?.querySelector('dialog[open]')?.close()
   }
 }
}
