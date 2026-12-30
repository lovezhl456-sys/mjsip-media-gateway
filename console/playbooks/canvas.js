import {esc,icon} from '../app/view.js'
import {kind,names,typeIcon,label,title,subtitle,outgoing,incoming,levels} from './model.js'
const badge=type=>`<span class="pb-symbol pb-${type}">${icon(typeIcon[type],16)}</span>`

export function rail(form,id){
 return `<aside class="pb-rail">
  <div class="pb-spread"><strong>场景 <small>${Object.keys(form.scenes).length}</small></strong>
    <button type="button" class="text" data-pb="add">${icon('add',15)}新增</button></div>
  <label>${icon('search',15)}<input data-search placeholder="搜索场景或话术" aria-label="搜索场景或话术"></label>
  <div class="pb-scene-list">${Object.entries(form.scenes).map(([key,node])=>`<button type="button" data-scene="${esc(key)}"
    data-terms="${esc([key,names[kind(node)],title(key,node),subtitle(node)].join(' '))}" ${key===id?'aria-current="true"':''}>
    ${badge(kind(node))}<span>${esc(title(key,node))}</span>${key===form.initial?'<small>入口</small>':''}</button>`).join('')}
   <p class="muted" data-no-scenes hidden>没有匹配的场景</p>
  </div>
  <button class="btn plain" data-pb="settings">${icon('filters',15)}剧本设置</button>
 </aside>`
}

function focus(form,id){
 const node=form.scenes[id],type=kind(node),groups=outgoing(node),parents=incoming(form,id)
 return `<section class="pb-focus">
   <div class="pb-incoming">${id===form.initial?'来电接通':parents.length?'来自':'暂无上游场景'}
    ${id!==form.initial?parents.slice(0,3).map(key=>`<button data-scene="${esc(key)}">${esc(title(key,form.scenes[key]))}</button>`).join(''):''}
    ${id!==form.initial&&parents.length>3?'等 '+parents.length+' 个场景':''}</div>
   <div class="pb-source">
    <div class="pb-spread"><span class="pb-row">${badge(type)}<strong>${esc(title(id,node))}</strong></span><small>${esc(names[type])}</small></div>
    <p>${esc(subtitle(node))}</p>
   </div>
   ${groups.length?`<div class="pb-branches">
    ${groups.map(({to,events})=>{
      const target=form.scenes[to],resume=to==='resume_previous'
      return `<div class="pb-branch">
       <div class="pb-pills">${events.map(key=>`<span>${esc(label(key))}</span>`).join('')}</div>
       <i></i>
       <button class="pb-node" data-scene="${esc(to)}" ${!target?'disabled':''}>
        ${badge(resume?'menu':kind(target))}
        <span>${esc(target||resume?title(to,target):'未找到 '+to)}<small>${esc(resume?'恢复转接前的输入':target?subtitle(target):'请重新选择去向')}</small></span>
        ${icon(to===id?'refresh':'next',14)}
       </button>
      </div>`
    }).join('')}</div>`:'<div class="pb-terminal">本通在此结束</div>'}
  </section>`
}

function graph(form,id){
 const layers=levels(form)
 const coords=new Map(),width=Math.max(520,layers.length*224+40)
 const height=64+Math.max(1,...layers.map(col=>col.length))*89
 layers.forEach((col,i)=>col.forEach((key,j)=>coords.set(key,{x:26+i*224,y:height/2-col.length*89/2+j*89+10})))
 let paths='',nodes=''
 for(const [key,{x,y}] of coords){
   const node=form.scenes[key],active=key===id
   for(const {to,events} of outgoing(node)){
     const dst=coords.get(to)
     if(!dst)continue
     const right=x+173,from=y+29,end=dst.y+29
     const d=dst.x>right?`M${right} ${from} C${right+32} ${from} ${dst.x-32} ${end} ${dst.x-3} ${end}`:
       `M${x+90} ${y} v-13 H${dst.x+186} V${end} H${dst.x+175}`
     paths+=`<path d="${d}" class="${active||to===id?'pb-hot':''}" marker-end="url(#pb-tip)"><title>${esc(events.map(label).join('、'))}</title></path>`
   }
   nodes+=`<button class="pb-map-node ${active?'pb-current':''}" style="left:${x}px;top:${y}px" data-map-id="${esc(key)}" data-scene="${esc(key)}">
       ${badge(kind(node))}<span>${esc(title(key,node))}<small>${esc(key)}</small></span></button>`
 }
 return `<div class="pb-map" style="width:${width}px;height:${height}px"><svg width="${width}" height="${height}" aria-hidden="true">
  <defs><marker id="pb-tip" refX="4" refY="3" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><polygon points="0,0 5,3 0,6" fill="var(--muted)"/></marker></defs>${paths}</svg>${nodes}</div>`
}

export function canvas(s){
 const {form,selected:id}=s
 return `<div class="pb-visual">
   <div class="pb-toolbar">
    <div class="pb-row"><button data-pb="undo" title="撤销上次编辑" aria-label="撤销上次编辑" ${s.undo.length?'':'disabled'}>${icon('undo',15)}</button>
    <button data-pb="redo" title="重做" aria-label="重做" ${s.redo.length?'':'disabled'}>${icon('undo',15)}</button></div>
    <div class="pb-toggle"><button data-pb="focus" aria-pressed="${!s.map}">当前分支</button><button data-pb="map" aria-pressed="${s.map}">全流程</button></div>
    <div class="pb-row">${s.map?`<button data-pb="less" aria-label="缩小">−</button><small>${Math.round(s.zoom*100)}%</small><button data-pb="more" aria-label="放大">＋</button>`:
      `<button data-scene="${esc(form.initial)}" title="回到入口场景" aria-label="回到入口场景">${icon('target',15)} 入口</button>`}</div>
   </div>
   <div class="pb-paper" tabindex="0" aria-label="场景关系图">
    ${s.map?graph(form,id):focus(form,id)}
   </div>
   <div class="pb-visual-caption">${s.map?'点选节点查看分支 · 拖动空白处平移':'点选去向切换场景 · 在右侧修改分支'}<span class="mono">${esc(id)}</span></div>
 </div>`
}

export function prepareGraph(root,s){
 const map=root.querySelector('.pb-map')
 if(!map)return
 const area=map.parentElement
 map.style.zoom=String(s.zoom)
 const here=map.querySelector('.pb-current')
 if(here){
   area.scrollLeft=(here.offsetLeft+86)*s.zoom-area.clientWidth/2
   area.scrollTop=(here.offsetTop+30)*s.zoom-area.clientHeight/2
 }
 let pan
 area.onpointerdown=e=>{
   if(e.button!==0||e.target.closest('button'))return
   area.setPointerCapture(e.pointerId)
   pan=[e.clientX+area.scrollLeft,e.clientY+area.scrollTop]
   area.classList.add('pb-drag')
 }
 area.onpointermove=e=>{
   if(!pan)return
   area.scrollLeft=pan[0]-e.clientX
   area.scrollTop=pan[1]-e.clientY
 }
 area.onpointercancel=area.onpointerup=area.onlostpointercapture=()=>{pan=null;area.classList.remove('pb-drag')}
}
