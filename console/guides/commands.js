import {catalog} from './catalog.js'
import {esc,icon} from '../app/view.js'

/** @typedef {keyof typeof catalog.commands.items} CommandName */
const {items,note,errors}=catalog.commands
const names=/** @type {CommandName[]} */(Object.keys(items))

/** @param {CommandName} name */
const label=name=>[name,items[name].label,items[name].terms].join(' ').toLowerCase()
// 排序只按动作名和别名提升。前置条件里的“按键”等旁注只参与检索。
export const commandNames=names.map(label).join(' ')
export const commandIndex=names.map(name=>[label(name),items[name].when,items[name].parameters].join(' ')).join(' ')

/** @param {string} query @returns {CommandName} */
export function preferred(query){
 const terms=query.toLowerCase().trim().split(/\s+/).filter(Boolean)
 if(!terms.length)return 'setMute'
 const ranked=names.map(name=>{
   const search=label(name)
   const points=terms.reduce((total,t)=>{
     if(t===name.toLowerCase()||t===items[name].label)return total+10
     if(name.toLowerCase().startsWith(t)||items[name].label.startsWith(t))return total+6
     if(search.includes(t))return total+4
     return total+(items[name].parameters.toLowerCase().includes(t)?1:0)
   },0)
   return {name,points}
 })
 return ranked.sort((a,b)=>b.points-a.points)[0].name
}

/** @param {CommandName} selected */
export function choices(selected){
 return names.map(name=>`<button type="button" data-api-action="${name}" aria-pressed="${name===selected}">
   ${esc(items[name].label)}<code>${name}</code></button>`).join('')
}

/** @param {CommandName} name */
export function sample(name){
 const item=items[name]
 const code=/** @param {unknown} value */value=>`<pre><code>${esc(JSON.stringify(value,null,2))}</code></pre>`
 return `<div class="dev-sample" aria-live="polite">
   <h3>${esc(item.label)}　<code>${name}</code></h3>
   <p>${esc(item.when)}</p><p>${esc(item.parameters)}</p>
   <div class="dev-wire"><figure><figcaption>请求示例
     <button class="btn plain" type="button" data-copy-code>${icon('copy',15)}复制请求</button>
   </figcaption>${code(item.request)}</figure>
   <figure><figcaption>HTTP 200</figcaption>${code(item.success)}</figure></div>
   <p class="dev-note">${esc(note)}</p>
  </div>`
}

export function failures(){
 return `<h3>错误回执</h3><dl class="dev-fields dev-errors">${errors.map(item=>
    `<dt>HTTP ${item.code}</dt><dd>${esc(item.example)}<code>${esc(JSON.stringify(item.response))}</code></dd>`).join('')}</dl>`
}

/** @param {HTMLElement} root @param {HTMLButtonElement} button */
export function selectAction(root,button){
 const name=names.find(key=>key===button.dataset.apiAction)
 const target=root.querySelector('[data-api-sample]')
 if(!name||!target)return
 root.querySelectorAll('[data-api-action]').forEach(node=>node.setAttribute('aria-pressed',String(node===button)))
 target.innerHTML=sample(name)
}
