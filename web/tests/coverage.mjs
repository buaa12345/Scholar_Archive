// Build an instrumented browser-only bundle in memory. It never enters web/dist or a release.
import {build} from 'vite'
import {resolve,relative} from 'node:path'
import {readdir,writeFile} from 'node:fs/promises'
import assert from 'node:assert/strict'
import instrument from 'istanbul-lib-instrument'
import coverage from 'istanbul-lib-coverage'
import sourceMaps from 'istanbul-lib-source-maps'

export async function browserCoverage(output){
  const root=resolve('web')
  const map=coverage.createCoverageMap({})
  const sources=sourceMaps.createSourceMapStore()
  const bundle=await build({root,build:{write:false,minify:false,sourcemap:true},plugins:[{
    name:'browser-coverage',enforce:'post',
    transform(code,id){
      if(!/\/web\/src\/.*\.(vue|ts)(\?vue&type=(script|template)&.*)?$/.test(id))return
      const file=resolve(id)
      const tool=instrument.createInstrumenter({esModules:true,produceSourceMap:true})
      const transformed=tool.instrumentSync(code,file,this.getCombinedSourcemap())
      map.addFileCoverage(tool.lastFileCoverage())
      return {code:transformed,map:tool.lastSourceMap()}
    }
  }]})
  const assets=new Map(bundle.output.map(asset=>['/'+asset.fileName,asset.code??asset.source]))
  return {
    async serve(page){
      await page.route('**/*',route=>{
        const path=new URL(route.request().url()).pathname
        const body=assets.get(path==='/'?'/index.html':path)
        if(!body)return route.fallback()
        const contentType=path.endsWith('.js')?'application/javascript':path.endsWith('.css')?'text/css':'text/html'
        return route.fulfill({body,contentType})
      })
    },
    async save(pages){
      for(const page of pages){
        const report=await page.evaluate(()=>globalThis.__coverage__)
        assert.ok(report,'Missing browser coverage')
        map.merge(report)
      }
      const mapped=await sources.transformCoverage(map)
      const files={}
      for(const path of mapped.files()){
        const key=relative(root,path).replaceAll('\\','/')
        const lines=mapped.fileCoverageFor(path).getLineCoverage()
        files[key]={...mapped.fileCoverageFor(path).toSummary().lines,missed:Object.keys(lines).filter(n=>!lines[n]).map(Number)}
      }
      for(const entry of await readdir(resolve(root,'src'),{recursive:true})){
        if(/\.(vue|ts)$/.test(entry))assert.ok(files['src/'+entry.replaceAll('\\','/')],'Missing coverage for '+entry)
      }
      const lines=mapped.getCoverageSummary().lines
      await writeFile(output,JSON.stringify({lines,files},null,2))
      console.log('Vue and TypeScript lines',lines)
    }
  }
}
