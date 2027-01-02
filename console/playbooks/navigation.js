// 编辑面板会按操作重绘。只在焦点仍属于工作台时恢复，不抢走其他窗口或试拨框的焦点。
const keys=['scene','pb','tab','example','run','compare','version','field','channel','route',
  'key','step','result','draft','number','source','search']
const rails=['.pb-scene-list','.pb-version-list>div:nth-child(2)','.pb-run-list>div']

export function rememberFocus(root){
 const prior=document.activeElement
 if(!(prior instanceof HTMLElement)||!root.contains(prior))return ()=>{}
 const name=keys.find(key=>prior.hasAttribute('data-'+key))
 const selector=name&&`[data-${name}="${CSS.escape(prior.dataset[name])}"]`
 const text=prior instanceof HTMLTextAreaElement||prior instanceof HTMLInputElement&&prior.type==='text'
 const start=text?prior.selectionStart:null,end=text?prior.selectionEnd:null
 const offset=text?prior.scrollTop:0
 return ()=>{
   if(!root.isConnected||document.querySelector('dialog[open]'))return
   const current=document.activeElement
   if(current!==document.body&&current!==prior&&!current?.closest('[data-popup]'))return
   let el=root.contains(prior)?prior:selector&&root.querySelector(selector)
   if(!el||el.disabled||!el.getClientRects().length)el=root.querySelector('.pb-tabs [aria-current=true]')
   if(!el)return
   el.focus({preventScroll:true})
   if(text&&el.matches('textarea,input[type="text"]')){
     el.setSelectionRange(start,end)
     el.scrollTop=offset
   }
   if(el.closest(rails.join(',')))el.scrollIntoView({block:'nearest',inline:'nearest'})
 }
}

export function rememberList(root){
 const from=rails.find(key=>root.querySelector(key))
 const top=from?root.querySelector(from).scrollTop:0
 return ()=>{
   for(const key of rails){
     const rail=root.querySelector(key)
     if(!rail)continue
     if(key===from)rail.scrollTop=top
     const current=rail.querySelector('[aria-current=true],[aria-pressed=true]')
     if(!current||current.hidden)continue
     const rect=current.getBoundingClientRect(),box=rail.getBoundingClientRect()
     if(rect.bottom>box.bottom||rect.top<box.top)rail.scrollTop+=rect.top-box.top-(box.height-rect.height)/2
   }
 }
}

export function moveInList(event){
 if(event.altKey||event.metaKey||event.ctrlKey||event.shiftKey)return
 const target=event.target
 const rail=target.closest(rails.join(','))
 if(!rail)return
 const keys=['ArrowUp','ArrowDown','Home','End']
 if(!keys.includes(event.key))return
 const field=['scene','version','run','compare'].find(key=>target.hasAttribute('data-'+key))
 if(!field)return
 const buttons=[...rail.querySelectorAll(`button[data-${field}]:not([hidden]):not(:disabled)`)]
 const dest={ArrowUp:buttons.indexOf(target)-1,ArrowDown:buttons.indexOf(target)+1,Home:0,End:buttons.length-1}
 event.preventDefault()
 const next=buttons[Math.max(0,Math.min(buttons.length-1,dest[event.key]))]
 if(next){next.focus({preventScroll:true});next.scrollIntoView({block:'nearest'})}
}
