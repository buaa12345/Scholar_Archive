import assert from 'node:assert/strict'
import {readdir} from 'node:fs/promises'

// Read-only deployment check. Works against Compose or the JDK gateway.
const origin=process.env.ASAP_ORIGIN??'http://127.0.0.1:4320'
async function get(path,type,status=200,headers){
  const res=await fetch(new URL(path,origin),{headers,redirect:'error',signal:AbortSignal.timeout(8000)})
  try{
    assert.equal(res.status,status,path)
    if(type)assert.match(res.headers.get('content-type')??'',type,path)
  }catch(error){
    await res.body?.cancel()
    throw error
  }
  return res
}

const javascript=/^(?:text|application)\/javascript\b/i
const index=await get('/reference/index.html',/^text\/html\b/i)
const entry=(await index.text()).match(/<script\b[^>]*type="module"[^>]*src="(\/reference\/app\.mjs(?:\?[^"]*)?)"/)
assert.ok(entry,'The reference page must load its module entry point.')
const modules=(await readdir(new URL('../web/public/reference/',import.meta.url))).filter(name=>name.endsWith('.mjs'))
assert.ok(modules.includes('app.mjs'))
for(const name of modules){
  const res=await get(name==='app.mjs'?entry[1]:'/reference/'+encodeURIComponent(name),javascript)
  await res.body?.cancel()
}
// An already-open browser may still have the old binary MIME type in its cache.
const revalidated=await get('/reference/app.mjs',javascript,200,{'If-Modified-Since':new Date().toUTCString()})
await revalidated.body?.cancel()
await (await get('/reference/prototype.css',/^text\/css\b/i)).body?.cancel()
await (await get('/reference/app.css',/^text\/css\b/i)).body?.cancel()
await (await get('/reference/__missing_module__.mjs',null,404)).body?.cancel()
console.log(`PASS: reference page, ${modules.length} JavaScript modules, stylesheet, and missing-module 404`)

for(const path of ['/api/v1/search/achievements?pageSize=1','/api/v1/scholars?pageSize=1','/api/v1/stats/overview']){
  const res=await get(path,/^application\/json\b/i)
  assert.equal((await res.json()).code,0,path)
}
await (await get('/api/v1/admin/crawl-tasks',/^application\/json\b/i,401)).body?.cancel()
console.log('PASS: search, scholar directory, and statistics routes work; administration requires sign-in')
