/** 使用 TypeScript 自带的导入扫描器，和类型检查共用同一份项目清单。 */
import ts from 'typescript'
import {readFileSync} from 'node:fs'
import {resolve, relative, dirname} from 'node:path'
import {fileURLToPath} from 'node:url'

const root = dirname(dirname(fileURLToPath(import.meta.url)))
const config = ts.readConfigFile(resolve(root, 'tsconfig.json'), ts.sys.readFile)
const files = ts.parseJsonConfigFileContent(config.config, ts.sys, root)
const sources = new Set(files.fileNames.filter(name => name.endsWith('.js')))
if (files.errors.length || !sources.size) throw new Error('无法读取控制台源码清单')
const done = new Set()
function visit(file, stack) {
  if (stack.includes(file)) throw new Error('循环导入 ' + [...stack, file].map(n => relative(root, n)).join(' → '))
  if (done.has(file)) return
  const {importedFiles} = ts.preProcessFile(readFileSync(file, 'utf8'), true, true)
  for (const {fileName} of importedFiles) {
    if (!fileName.startsWith('.')) throw new Error('交付脚本应使用站内相对导入 ' + fileName)
    const path = resolve(dirname(file), fileName.split(/[?#]/)[0])
    if (!sources.has(path)) throw new Error('未找到交付模块 ' + fileName)
    visit(path, [...stack, file])
  }
  done.add(file)
}
for (const file of sources) visit(file, [])
console.log('控制台导入检查通过，共 ' + done.size + ' 个源文件')
