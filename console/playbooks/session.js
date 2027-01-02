import {normalize,fresh,directory,scene,rename,validId,incoming,changeTarget} from './model.js'
import {stepFor,examples} from './simulator.js'

// 所有写操作携带编辑起点的修订号。刷新运行记录或看历史版本不推进编辑起点。
export class Session {
 constructor(api){
   this.api=api
   this.tab='design'
   this.map=false
   this.zoom=1
   this.dirty=false
   this.checked=false
   this.undo=[]
   this.redo=[]
   this.number=''
 }
 async load(preferred){
   const data=await this.api.workspace()
   const number=data.numbers.includes(this.number)?this.number:data.numbers[0]
   const id=preferred||data.bindings[number]?.split('@')[0]
   const draft=data.drafts.find(d=>d.id===id)||data.drafts[0]
   await this.open(draft.source)
   this.info=data
   this.number=number
 }
 async open(source,dirty=false){
   const result=await this.api.execute('validate',{source})
   this.form=result.form
   this.imported=false;this.originalId=this.form.id
   this.source=result.source
   this.selected=this.form.initial
   this.tab='design'
   this.checked=true
   this.dirty=dirty
   this.formChanged=false
   this.sim=null
   this.map=false
   this.undo=[];this.redo=[]
   this.search=''
 }
 input(){
   return this.tab==='source'||!this.formChanged&&this.source?{source:this.source}:{form:normalize(this.form)}
 }
 async check(){
   const data=await this.api.execute('validate',this.input())
   this.form=data.form
   this.source=data.source
   this.checked=true
   this.formChanged=false
   if(!Object.hasOwn(this.form.scenes,this.selected))this.selected=this.form.initial
   return data
 }
 async save(){
   await this.check()
   this.info=await this.api.execute('draft',{source:this.source,revision:this.info.revision})
   this.dirty=false
   this.imported=false;this.originalId=this.form.id
 }
 async bind(action,selection={}){
   if(this.dirty||!this.checked)throw Error('请先校验并保存草稿。')
   this.info=await this.api.execute(action,{revision:this.info.revision,number:this.number,id:this.form.id,...selection})
   this.tab='versions'
   await this.release(this.info.bindings[this.number])
 }
 async release(version){
   const key=version||this.info.bindings[this.number]||this.info.releases.map(r=>r.id+'@'+r.version)[0]
   const [id,n]=key?.split('@')||[]
   const data=key?await this.api.execute('version',{id,version:Number(n)}):null
   this.version=key
   this.versionData=data
 }
 async reports(preferred){
   const data=await this.api.workspace()
   this.info.runs=data.runs
   this.info.archiveErrors=data.archiveErrors
   await this.inspect(preferred||this.run||data.runs[0]?.id)
 }
 async inspect(id,compare=false){
   if(!id)return
   const clear=compare&&id===this.other
   const record=clear?null:await this.api.execute('report',{id})
   if(compare){this.other=clear?null:id;this.compared=record}
   else {
     this.detail=record;this.run=id
     if(this.other===id){this.other=null;this.compared=null}
   }
 }
 snapshot(){return {form:structuredClone(this.form),selected:this.selected}}
 changed(){
   this.dirty=this.formChanged=true
   this.checked=false
   this.sim=null
 }
 edit(mutate){
   const before=this.snapshot()
   try{mutate()}catch(error){Object.assign(this,before);throw error}
   this.undo.push(before)
   if(this.undo.length>60)this.undo.shift()
   this.redo=[];this.changed()
 }
 rewind(key){
   if(!this[key].length)return
   this[key==='undo'?'redo':'undo'].push(this.snapshot())
   Object.assign(this,this[key].pop())
   this.changed()
 }
 select(id){
   if(!Object.hasOwn(this.form.scenes,id))return
   this.selected=id
   this.tab='design'
   this.map=false
 }
 configure(action,values){
   const id=values.id.trim()
   if(!validId(id))throw Error('请使用小写英文开头的标识，长度不超过 48 个字符。')
   if(['new','settings'].includes(action)){
     if((action==='new'||id!==this.form.id)&&this.info.drafts.some(d=>d.id===id))throw Error('剧本标识已存在，请使用其他名称。')
     const name=values.name.trim()
     if(!name)throw Error('请填写剧本名称。')
     if(action==='new'){
       this.form=values.base==='copy'?{...structuredClone(this.form),id,name,version:1}:values.base==='directory'?directory(id,name):fresh(id,name)
       this.selected=this.form.initial
       this.tab='design';this.search='';this.undo=[];this.redo=[];this.changed()
     }else this.edit(()=>Object.assign(this.form,{id,name,initial:values.initial}))
     return
   }
   this.edit(()=>{
     if(action==='rename')rename(this.form,this.selected,id)
     else{
       if(Object.hasOwn(this.form.scenes,id))throw Error('该场景已存在，请换一个标识。')
       this.form.scenes[id]=action==='duplicate'?structuredClone(this.form.scenes[this.selected]):scene(values.type,this.form.initial)
     }
     this.search=''
     this.select(id)
   })
 }
 references(){return incoming(this.form,this.selected)}
 remove(){
   if(this.selected===this.form.initial||this.references().length)throw Error('请先解除引用。')
   this.edit(()=>{delete this.form.scenes[this.selected];this.select(this.form.initial)})
 }
 change(dataset,value,checked){
   const {field,route,channel,drop}=dataset
   this.edit(()=>{
     const node=this.form.scenes[this.selected]
     if(field){
       if(field==='digits')node.pattern='^[0-9]{'+value+'}$'
       else if(field==='extensions'){
         const keys=[...new Set(value.split(/[,， ]+/).filter(k=>/^[0-9]{1,18}$/.test(k)))]
         if(keys.length>32)throw Error('最多登记 32 个分机。')
         const other=Object.entries(node.on).filter(([event])=>!event.startsWith('match_'))
         node.on=Object.fromEntries([...keys.map(k=>['match_'+k,node.on['match_'+k]||this.form.initial]),...other])
       }else if(field==='field'){
         node.field=value
         if(value==='extension'){
           delete node.on.valid
           node.pattern='^[0-9]{4}$'
           node.on.match_0066=this.form.initial
         }else{
           for(const k of Object.keys(node.on))if(k.startsWith('match_'))delete node.on[k]
           node.on.valid??=this.form.initial
         }
       }
       else if(field==='keypad_finish'&&value==='full'){node.keypad_finish=value;delete node.also_digits}
       else if(!value&&['say','retry_say','also_digits'].includes(field))delete node[field]
       else node[field]=value
     }
     if(channel){
       const list=new Set(node.accept)
       if(checked)list.add(channel);else list.delete(channel)
       if(!list.size)throw Error('请至少保留一种收号方式。')
       node.accept=[...list]
       if(!list.has('keypad')){delete node.keypad_finish;delete node.inter_digit_timeout_ms;delete node.star}
       else node.keypad_finish??='#'
     }
     if(route)changeTarget(node,route,value)
     if(drop)delete node.on[drop]
   })
 }
 async simulate(steps=[]){
   const view=await this.api.execute('simulate',{source:this.source,steps})
   if(steps.length)this.past.push({sim:this.sim,steps:this.steps,dialogue:this.dialogue})
   else this.past=[]
   this.steps=steps
   this.dialogue=steps.length?[...this.dialogue,steps.at(-1),...view.lines.slice(this.sim.lines.length)]:[...view.lines]
   this.sim=view
 }
 async step(input){
   const step=typeof input==='string'?stepFor(input,this.sim):input
   await this.simulate([...this.steps,step])
 }
 back(){if(this.past?.length)Object.assign(this,this.past.pop())}
 async replay(items){
   await this.simulate()
   for(const item of items)await this.step(item)
 }
 async example(index){await this.replay(examples[index].slice(1))}
}
