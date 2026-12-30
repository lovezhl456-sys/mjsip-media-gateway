import test from 'node:test'
import assert from 'node:assert/strict'
import {existsSync} from 'node:fs'
import {maps,examples} from '../guides/network.js'
import {scenes,limits} from '../guides/evidence.js'
import {reading,sourcePath} from '../guides/connections.js'
import {guideView} from '../guides/guide.js'
import {routes} from '../guides/routes.js'

function target(ref){
 const [map,id]=ref.split('/')
 assert.ok(maps[map]?.nodes.some(n=>n.id===id),ref)
}
const repoFile=path=>existsSync(new URL('../../'+path,import.meta.url))

test('并行视图是默认入口，原有组件和场景深链仍有效',()=>{
 const html=guideView({page:'architecture'})
 assert.ok(html.includes('class="parallel-graph"'))
 for(const id of ['main','short','fish','vad','speaker','ten','target','judge','play','loop'])
  assert.match(html,new RegExp('data-part="'+id+'"'))
 for(const key of ['call','turn','topology'])assert.equal(maps[key].nodes.length,9)
 for(const id of ['complete','pause','interrupt','failure','aside'])assert.ok(examples[id])
 const deep=guideView({page:'architecture',id:'turn',second:'ten',topic:'pause'})
 assert.match(deep,/aria-current="true" data-part="ten"/)
 assert.match(deep,/最长|最多 320 ms/)
 assert.match(deep,/停顿后续说/)
})

test('所有组件、调用关系、文档、代码和部署入口都可定位',()=>{
 assert.deepEqual(Object.keys(scenes).sort(),Object.keys(examples).sort())
 for(const [id,map] of Object.entries(maps)){
  const keys=map.nodes.map(n=>n.id)
  assert.equal(new Set(keys).size,keys.length)
  assert.ok(keys.includes(map.focus))
  assert.ok(repoFile(reading[id]))
  for(const [from,to,label] of map.edges){
   assert.ok(from!==to&&keys.includes(from)&&keys.includes(to)&&label)
   if(id!=='parallel'){
    const a=keys.indexOf(from),b=keys.indexOf(to)
    assert.ok(Math.abs(a%3-b%3)<=1&&Math.abs(Math.floor(a/3)-Math.floor(b/3))<=1,id+'/'+from+' → '+to)
   }
  }
  for(const n of map.nodes){
   const [mode,step]=n.step.split('/')
   assert.ok(routes[mode].ids.includes(step))
   assert.ok(repoFile(sourcePath(id,n.id)),sourcePath(id,n.id))
   assert.ok(map.edges.some(([a,b])=>a===n.id||b===n.id))
   for(const topic of Object.keys(examples)){
    const html=guideView({page:'architecture',id,second:n.id,topic})
    assert.ok(html.includes(n.owner)&&html.includes('href="#deployment/'+n.step+'"'))
    assert.ok(html.includes('aria-current="true" data-part="'+n.id+'"'),id+'/'+n.id)
    assert.ok(html.includes(scenes[topic][0][0]))
    assert.ok(!html.includes('undefined'))
    assert.equal((html.match(/data-part=/g)||[]).length,keys.length)
   }
  }
  for(const fields of limits[id])target(fields.at(-1))
 }
 for(const scene of Object.values(scenes))for(const fields of scene)target(fields.at(-1))
})

test('声学、主稿、短稿各自回传。选配证据不串在主路上',()=>{
 const edges=maps.parallel.edges
 for(const id of ['fish','main','short']){
  assert.ok(edges.some(([a,b,,optional])=>a==='split'&&b===id&&!optional))
  assert.ok(edges.some(([a,b,,optional])=>a===id&&b==='loop'&&!optional))
 }
 for(const [from,to] of [['main','ten'],['short','target'],['speaker','target'],['ten','loop'],['target','loop']])
  assert.ok(edges.some(([a,b,,optional])=>a===from&&b===to&&optional))
 assert.ok(edges.some(([a,b])=>a==='receipt'&&b==='loop'))
})
