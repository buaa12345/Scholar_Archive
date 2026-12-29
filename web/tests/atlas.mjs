import {createServer} from 'vite'
import assert from 'node:assert/strict'
import {fileURLToPath} from 'node:url'

// Run with node web/tests/atlas.mjs after installing web dependencies.
// Load the same TypeScript and environment transforms as the application, without a listener.
const server=await createServer({
  root:fileURLToPath(new URL('../',import.meta.url)),configFile:false,appType:'custom',
  server:{middlewareMode:true,hmr:false},optimizeDeps:{noDiscovery:true}
})
try {
  const {sampleFields,indexedFields}=await server.ssrLoadModule('/src/discover/atlasModel.ts')
  const {pick,placeFields}=await server.ssrLoadModule('/src/discover/atlasPaint.ts')
  const check=fields=>{
    const all=new Set(fields.flatMap(f=>f.stars)), types=[0,0,0,0]
    const regions=placeFields(fields,1280,720)
    assert.equal(new Set(Array.from(all,s=>s.key)).size,all.size)
    let edges=0,bridges=0
    for (const r of regions)for(const s of r.stars){
      assert.ok(Math.hypot(s.x,s.y)<=1)
      const result=pick(regions,{x:r.x+s.x*r.radius,y:r.y+s.y*r.radius},.001)
      assert.equal(result?.star?.id,s.id)
      types[s.kind]++
      for(const e of s.links){
        assert.ok(e.reason&&e.other!==s&&all.has(e.other))
        assert.ok(e.other.links.find(b=>b.other===s&&b.reason===e.reason))
        edges++
        if(s.area!==e.other.area)bridges++
      }
    }
    console.log({records:all.size,types,fields:fields.length,edges:edges/2,bridges:bridges/2})
  }
  const fields=sampleFields()
  check(fields)

  const record=(key,kind,title,name)=>({achievementId:key,type:kind,title,fields:[{name,fieldId:name}]})
  const seed=record('P1','PAPER','Language models for search','Computing')
  const neighbor=record('P2','PAPER','Language models for physics','Physics')
  const grant=record('G1','PROJECT','Shared infrastructure','Computing')
  const other=record('A1','AWARD','Distinguished service','History')
  const inventor=record('T1','PATENT','Optics','Physics')
  const mixed=[seed,neighbor,other,grant,inventor]
  grant.authors=inventor.authors=[{scholarId:'author-1'}]
  const graph={center:seed,items:[grant],explanations:[{achievementId:'G1',reasons:['SHARED_FIELDS']}]}
  const network=indexedFields(mixed,graph)
  check(network)
  const byId=new Map(network.flatMap(f=>f.stars.map(s=>[s.key,s])))
  assert.equal(byId.size,5)
  assert.equal(byId.get('A1').links.length,0)
  assert.ok(byId.get('P1').links.some(e=>e.other.key==='P2'&&e.reason.includes('Title terms')))
  assert.ok(byId.get('G1').links.some(e=>e.other.key==='P1'&&e.reason.includes('Index')))
  assert.ok(byId.get('T1').links.some(e=>e.other.key==='G1'&&e.reason.includes('contributor')))
  assert.equal(byId.get('G1').kind,2)
  assert.ok(byId.get('P1').size>byId.get('A1').size)
  const common=Array.from({length:151},(_,i)=>record('S'+i,'PAPER','Common title '+i,'Subject '+i))
  const generic=indexedFields(common)
  check(generic)
  assert.ok(generic.every(f=>f.stars.every(s=>s.links.length===0)))
  console.log('PASS unique records, exact picking, evidence, deduplication, isolated nodes and high-frequency terms')
}finally{await server.close()}
