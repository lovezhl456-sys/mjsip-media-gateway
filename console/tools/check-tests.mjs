/** 所有目录递归发现。完整语料用例按名称标识，空文件不能靠 Node 的文件级回执通过。 */
import assert from 'node:assert/strict'
import {readdirSync,readFileSync,writeFileSync} from 'node:fs'
import {dirname,join,relative,resolve} from 'node:path'
import {fileURLToPath} from 'node:url'
import {run} from 'node:test'
import {inspect} from 'node:util'

const root=dirname(dirname(fileURLToPath(import.meta.url)))
const plan=join(root,'tests/required.tsv')
const flags=new Set(process.argv.slice(2))
const full=flags.has('--full')||flags.has('--inventory')
if(full){
 assert(process.env.ATD_REPLAY_SOURCE&&process.env.ATD_CONSOLE_ARCHIVE,'完整检查需要合成档案和回放源')
}else{
 delete process.env.ATD_REPLAY_SOURCE
 delete process.env.ATD_CONSOLE_ARCHIVE
}

function discover(folder){
 const files=[]
 for(const item of readdirSync(folder,{withFileTypes:true})){
   if(item.name==='node_modules'||item.name==='.git')continue
   const child=join(folder,item.name)
   if(item.isDirectory())files.push(...discover(child))
   else if(/\.test\.[cm]?js$/.test(item.name)){
     assert(item.isFile(),'测试文件不能为链接 '+child)
     files.push(child)
   }
 }
 return files.sort()
}

const files=discover(root)
assert(files.length,'没有控制台测试')
const untested=new Set(files)
const passed=new Set()
const failures=[]
let count=-1
for await(const {type,data} of run({files,timeout:90000})){
 if(type==='test:fail'||data.skip||data.todo){
   failures.push(data.name)
   if(data.details?.error)console.error(inspect(data.details.error,{depth:4}))
 }
 if(type==='test:summary'&&!data.file)count=data.counts.tests
 if(type!=='test:pass'||data.details.type!=='test'||!data.file)continue
 const file=resolve(data.file)
 // Node 可能给空文件发送一条文件级成功事件。先读完所有事件，避免提前退出时丢失错误位置。
 const name=relative(root,file)
 if(!files.includes(file)||file===resolve(data.name)){
   failures.push('缺少可执行测试 '+name)
   continue
 }
 if(/[\t\r\n]/.test(data.name)){
   failures.push('用例名称不可跨行 '+name)
   continue
 }
 const key=name+'\t'+data.name
 if(passed.has(key))failures.push('测试重名 '+key)
 passed.add(key)
 untested.delete(file)
}
assert.equal(failures.length,0,'失败或未执行 '+failures.join(', '))
assert.equal(untested.size,0,'空测试文件 '+[...untested].join(', '))
assert.equal(count,passed.size,'控制台实际执行数不符')
const rows=[...passed].sort()
if(flags.has('--inventory')){
 writeFileSync(plan,rows.join('\n')+'\n')
}else{
 const required=readFileSync(plan,'utf8').trimEnd().split('\n')
 const expected=required.filter(row=>full||!row.includes('\t[归档] '))
 const missing=expected.filter(row=>!passed.has(row))
 assert.equal(missing.length,0,'必测场景缺失 '+missing.join('、'))
 const extra=rows.filter(row=>!required.includes(row))
 if(extra.length)console.log('新增用例已执行，更新清单时请核对',extra)
 if(flags.has('--exact'))assert.equal(extra.length,0,'请核对并更新控制台测试清单')
}
const archive=rows.filter(row=>row.includes('\t[归档] ')).length
assert(!full||archive>=4,'完整语料用例缺失')
console.log(`console-cases=${count} files=${files.length} archive=${archive}`)
