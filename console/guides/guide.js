import {explorer,findComponent} from './architecture.js'
import {esc,icon,pad,tool} from '../app/view.js'
import {read,save} from '../app/storage.js'
import {pages,routes} from './routes.js'
import {maps,examples} from './network.js'

const source='https://github.com/lovezhl456-sys/mjsip-media-gateway/blob/master/'
const selected=(items,id,first)=>Object.hasOwn(items,id)?id:first
const current=on=>on?' aria-current="true"':''

function head(title,note,link,symbol,label){
 return `<div class="heading"><div><h1>${title}</h1><p>${note}</p></div>
  <div class="actions">${tool('copy-guide','link','复制当前页面链接','','复制链接')}<a class="btn" href="#${link}">${icon(symbol)}${label}${icon('next',14)}</a></div></div>`
}
function switcher(name,links,active,href){
 return `<div class="guide-switch" role="group" aria-label="${name}">${Object.entries(links).map(([key,entry])=>
  `<a href="${href(key)}"${current(active===key)}>${entry.label||entry.name}</a>`).join('')}</div>`
}
function command(item){
 if(typeof item==='string')return `<p>${esc(item)}</p>`
 return `<figure class="guide-command"><figcaption>${icon('terminal')}${esc(item.caption)}
 ${tool('copy-command','copy','复制'+item.caption,'','复制','plain')}</figcaption>
 <pre tabindex="0"><code>${esc(item.code)}</code></pre></figure>`
}
function checked(key){
 const saved=read('deploy-'+key,[])
 return new Set(Array.isArray(saved)?saved.filter(item=>routes[key].ids.includes(item)):[])
}
function deployment(loc){
 const mode=selected(routes,loc.id,'daily'),{ids,note}=routes[mode]
 const step=ids.includes(loc.second)?loc.second:ids[0],p=pages[step],index=ids.indexOf(step)
 const marks=checked(mode),done=marks.has(step)
 const link=item=>'#deployment/'+mode+'/'+item
 return `<section class="guide">
 ${head('部署指南','按使用场景选择路径。命令仅供复制，进度由你手动标记并保存在本浏览器。','architecture/topology','network','系统架构')}
 <div class="guide-tools">${switcher('部署方式',routes,mode,id=>'#deployment/'+id)}
 <span class="guide-hint">${icon('info',16)}${note}</span>
 ${mode==='daily'?`<a class="text" href="http://127.0.0.1:8790/#telephone" target="_blank" rel="noreferrer">本机电话管理 ${icon('external',14)}</a>`:`<a class="text" href="#status">查看运行状态 ${icon('next',14)}</a>`}</div>
 <div class="guide-cols">
  <aside class="panel deploy-index" aria-label="部署步骤">
   <div class="deploy-progress"><strong>部署步骤</strong><span>已核对 ${marks.size} / ${ids.length}</span>
   <progress max="${ids.length}" value="${marks.size}" aria-label="已手动核对"></progress></div>
   ${ids.map((id,i)=>`<a href="${link(id)}"${current(step===id)}>
   <span class="guide-index ${marks.has(id)?'marked':''}">${marks.has(id)?icon('check',15):pad(i+1)}</span>
   ${pages[id].label}${['caller','ten'].includes(id)?'<small>选配</small>':''}${step===id?icon('next',15):''}</a>`).join('')}
   <a class="deploy-source" href="${source}docs/README.md" rel="noreferrer" target="_blank">${icon('book')} 仓库技术文档 ${icon('external',15)}</a>
  </aside>
  <article class="panel deploy-article">
   <header><div class="guide-step">步骤 ${pad(index+1)}<span> / ${pad(ids.length)}</span></div>
    <button class="btn guide-done" data-action="guide-done" aria-pressed="${done}">${icon(done?'check':'square',16)}${done?'已核对':'标为已核对'}</button></header>
   <h2>${p.title}</h2><p class="deploy-summary">${esc(p.summary)}</p>
   <div class="deploy-content">${p.items.map(command).join('')}</div>
   <div class="guide-notes">
    <div>${icon('checkCircle',19)}<strong>验收标准</strong><p>${esc(p.check)}</p></div>
    <div>${icon('alert',19)}<strong>排查与回退</strong><p>${esc(p.remedy)}</p></div>
   </div>
   <footer><a class="text" rel="noreferrer" target="_blank" href="${source}${p.doc}">查看部署原文 ${icon('external',14)}</a>
    <div class="actions">${index?`<a class="btn" href="${link(ids[index-1])}">${icon('prev',14)}上一步</a>`:''}
    ${index+1<ids.length?`<a class="btn primary" href="${link(ids[index+1])}">下一步 · ${pages[ids[index+1]].label}${icon('next',14)}</a>`:'<a class="btn primary" href="#status">查看运行状态</a>'}</div>
   </footer>
  </article>
 </div></section>`
}
function architecture(loc){
 const key=selected(maps,loc.id,'parallel'),map=maps[key]
 const active=map.nodes.find(n=>n.id===loc.second)||map.nodes.find(n=>n.id===map.focus)
 const example=selected(examples,loc.topic,'complete')
 return `<section class="guide architecture">
 ${head('系统架构','日常 9989 · Java 中控与 Fish ATD。图中展示可用路径和条件，实际启用项以运行状态为准。','deployment','book','部署指南')}
 <div class="guide-tools">${switcher('架构视图',maps,key,id=>'#architecture/'+id+(example==='complete'?'':'?scene='+example))}
 ${tool('find-component','search','定位架构组件','','查找组件')}</div>
 ${explorer({key,map,active,example},source,examples,switcher)}</section>`
}
export const searchArchitecture=(loc,modal)=>findComponent(maps,loc,modal)
export const guideView=loc=>loc.page==='deployment'?deployment(loc):architecture(loc)

export function guideAction(button,loc,main,toast){
 if(button.dataset.action==='guide-done'){
  const mode=selected(routes,loc.id,'daily'),ids=routes[mode].ids,marks=checked(mode)
  const step=ids.includes(loc.second)?loc.second:ids[0]
  if(marks.has(step))marks.delete(step)
  else marks.add(step)
  if(!save('deploy-'+mode,[...marks])){toast('浏览器未允许保存进度');return}
  const offset=main.querySelector('.deploy-index').scrollTop
  main.innerHTML=deployment(loc)
  main.querySelector('.deploy-index').scrollTop=offset
  main.querySelector('.guide-done').focus({preventScroll:true})
  toast(marks.has(step)?'已在本机标记该步骤':'已取消标记')
  return
 }
 const code=button.closest('figure')?.querySelector('code')
 const fallback=()=>{
  if(!code){toast('请从地址栏复制当前页面链接');return}
  const range=document.createRange()
  range.selectNodeContents(code)
  const selection=window.getSelection()
  selection.removeAllRanges();selection.addRange(range)
  toast('已选中文字，请手动复制')
 }
 if(!navigator.clipboard){fallback();return}
 navigator.clipboard.writeText(code?.textContent??location.href)
  .then(()=>toast(code?'已复制到剪贴板':'已复制当前页面链接')).catch(fallback)
}
