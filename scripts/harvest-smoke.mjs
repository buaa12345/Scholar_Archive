import assert from 'node:assert/strict'
import {randomUUID} from 'node:crypto'
import {readFile} from 'node:fs/promises'
import {setTimeout as wait} from 'node:timers/promises'

const origin=(process.env.ASAP_ORIGIN??'http://127.0.0.1:4320')+'/api/v1'
let admin
async function api(path,{method='GET',body,auth=true,status=200}={}){
  const headers={}
  if(auth&&admin)headers.Authorization='Bearer '+admin
  if(method==='POST')headers['Idempotency-Key']=randomUUID()
  if(body&&!(body instanceof FormData))headers['Content-Type']='application/json'
  const response=await fetch(origin+path,{method,headers,body:body instanceof FormData?body:body&&JSON.stringify(body)})
  const output=await response.json()
  assert.equal(response.status,status,method+' '+path+': '+JSON.stringify(output))
  if(status<300)assert.equal(output.code,0,JSON.stringify(output))
  return output.data
}
async function eventually(check,ready,timeout=60000){
  const end=Date.now()+timeout
  let last
  while(Date.now()<end){last=await check();if(ready(last))return last;await wait(200)}
  assert.fail('State did not converge: '+JSON.stringify(last))
}
async function launch(sourceId,name,bytes,types,mode='INCREMENTAL'){
  const form=new FormData()
  form.set('sourceId',sourceId);form.set('file',new File([bytes],name))
  const upload=await api('/admin/import-materials',{method:'POST',body:form,status:201})
  assert.match(upload.checksum,/^[a-f0-9]{64}$/)
  const draft=await api('/admin/crawl-tasks',{method:'POST',status:201,body:{sourceId,importMaterialId:upload.importMaterialId,scope:{types},mode,autoStart:false}})
  await api('/admin/crawl-tasks/'+draft.taskId+'/start',{method:'POST',status:202,body:{expectedVersion:draft.version}})
  const task=await eventually(()=>api('/tasks/'+draft.taskId),d=>['SUCCEEDED','FAILED'].includes(d.status))
  assert.equal(task.status,'SUCCEEDED',JSON.stringify(task))
  return task
}
const fixture=name=>readFile(new URL('../samples/authorized/'+name,import.meta.url))
const lookup=async (keyword,scope='SIMULATED')=>api('/search/achievements?'+new URLSearchParams({q:keyword,dataScope:scope}),{auth:false})
const stats=()=>api('/stats/overview?dataScope=SIMULATED',{auth:false})
const json=(source,name,rows)=>launch(source,name,JSON.stringify({records:rows}),['PAPER'])
const actions=(task,status)=>api('/admin/governance-records?'+new URLSearchParams({taskId:task.taskId,status}))
async function resolve(issue,decision,extra={}){
  await api('/admin/governance-records/'+encodeURIComponent(issue.id)+'/resolve',{method:'POST',
    body:{decision,expectedVersion:issue.version,comment:'Verify the synthetic authorized file against its fixture.',...extra}})
}

admin=(await api('/auth/login',{method:'POST',body:{username:'admin',password:'AdminDemo!24'}})).accessToken
await api('/admin/index-reconciliation',{auth:false,status:401})
const before=await stats()
const files=[
  ['DS-OPENALEX-FILE','papers.json','PAPER'],
  ['DS-PATENT-FILE','patents.csv','PATENT'],
  ['DS-PROJECT-FILE','projects.xml','PROJECT'],
  ['DS-AWARD-FILE','awards.xlsx','AWARD'],
]
for(const [source,name,type] of files){
  const task=await launch(source,name,await fixture(name),[type],'FULL')
  assert.equal(task.insertedCount,1)
  assert.equal(task.indexedCount,1)
  assert.equal(task.checkpoint.batchNo,1)
  const report=await api('/admin/crawl-tasks/'+task.taskId+'/report')
  assert.equal(report.outcomes.insertedCount,1)
}
assert.equal((await stats()).achievementCount,before.achievementCount+4)
assert.equal((await lookup('Aurora checkpoint')).total,4)
assert.equal((await lookup('Aurora checkpoint','REAL')).total,0)
const paper=(await lookup('Aurora checkpoint paper')).list[0]
assert.equal((await api('/achievements/'+paper.achievementId,{auth:false})).paper.doi,'10.4242/aurora')
assert.ok(paper.authors[0].scholarId)
const patent=(await lookup('Aurora checkpoint patent')).list[0]
assert.equal(patent.year,2024)
const project=(await lookup('Aurora checkpoint project')).list[0]
assert.equal((await api('/achievements/'+project.achievementId)).datePrecision.startDate,'MONTH')
const afterFour=(await stats()).byType
for(const type of ['PAPER','PATENT','PROJECT','AWARD']){
  assert.equal(afterFour.find(x=>x.type===type).count,before.byType.find(x=>x.type===type).count+1)
}
console.log('PASS four authorized formats and types, public search/metadata, simulation scope, statistics')

const original=JSON.parse(await fixture('papers.json')).records[0]
const updates=await json('DS-OPENALEX-FILE','paper-update.json',[
  {...original,updatedAt:'2026-11-26T09:00:00Z',paper:{...original.paper,citationCount:23}},
  {...original,updatedAt:'2026-11-24T09:00:00Z',paper:{...original.paper,citationCount:1}},
])
assert.equal(updates.updatedCount,1)
assert.equal(updates.staleCount,1)
assert.equal((await lookup('Aurora checkpoint paper')).list[0].citationCount,23)
const replay=await json('DS-OPENALEX-FILE','paper-replay.json',[
  {...original,updatedAt:'2026-11-26T09:00:00Z',paper:{...original.paper,citationCount:23}},
])
assert.equal(replay.unchangedCount,1)
assert.equal(replay.indexedCount,0)
const linked=await json('DS-DBLP-FILE','cross-source.json',[{...original,sourceIdentifier:'second-source-doi'}])
assert.equal(linked.linkedCount,1)
assert.equal((await api('/admin/achievement-sources/'+paper.achievementId)).bindings.length,2)

const quality=await json('DS-DBLP-FILE','weak-key.json',[
  {...original,sourceIdentifier:'weak-title',paper:{publicationYear:2024},
    source:{name:'DBLP teaching extract',recordUrl:'https://example.org/papers/aurora-split'}},
  {...original,sourceIdentifier:'homonym',title:'Aurora distinct person fixture',authors:['Lin Wei'],paper:{publicationYear:2024}},
])
assert.equal(quality.quarantinedCount,1)
assert.equal(quality.reviewCount,1)
const q=(await actions(quality,'QUARANTINED')).list[0]
assert.equal(q.issueType,'DUPLICATE_REVIEW')
const scored=q.candidateScores.find(candidate=>candidate.achievementId===paper.achievementId)
assert.ok(scored?.recommendation)
for(const metric of ['score','titleSim','authorOverlap','yearSim','venueSim','doiMatch']){
  assert.ok(typeof scored[metric]==='number'&&scored[metric]>=0&&scored[metric]<=1,metric)
}
await resolve(q,'LINK',{targetAchievementId:paper.achievementId})
const merged=await eventually(async()=>(await actions(quality,'RESOLVED')).list.find(v=>v.id===q.id),x=>x?.resolvedDecision==='LINK')
assert.equal((await api('/admin/achievement-sources/'+paper.achievementId)).bindings.length,3)
const splitFilter=new URLSearchParams({types:'PAPER',dataScope:'SIMULATED',yearFrom:'2024',yearTo:'2024',
  institutionIds:'I001',fieldIds:'F0812',sources:'DBLP teaching extract'})
const beforeSplit=await api('/stats/dashboard?'+splitFilter,{auth:false})
assert.equal(beforeSplit.achievementCount,0)
await resolve(merged,'SPLIT',{correction:{title:'Aurora split weak-key fixture'}})
const repaired=await eventually(()=>api('/search/achievements?'+splitFilter+'&q=Aurora+split+weak-key+fixture&authorIds='+paper.authors[0].scholarId,
  {auth:false}),x=>x.total===1)
const repairedDetail=await api('/achievements/'+repaired.list[0].achievementId,{auth:false})
assert.equal(repairedDetail.title,'Aurora split weak-key fixture')
assert.equal(repairedDetail.source.name,'DBLP teaching extract')
assert.equal(repairedDetail.source.recordUrl,'https://example.org/papers/aurora-split')
const afterSplit=await api('/stats/dashboard?'+splitFilter,{auth:false})
assert.equal(afterSplit.achievementCount,beforeSplit.achievementCount+1)
assert.notEqual(afterSplit.dataVersion,beforeSplit.dataVersion)
assert.deepEqual(afterSplit.byYear,[{year:2024,count:1}])
assert.equal((await api('/admin/achievement-sources/'+paper.achievementId)).bindings.length,2)
const pending=(await actions(quality,'PENDING_REVIEW')).list[0]
const homonym=(await lookup('Aurora distinct person fixture')).list[0]
assert.equal(homonym.authors[0].scholarId,null)
const verified=pending.warnings.find(v=>v.code==='PERSON_REVIEW').candidateIds[0]
await resolve(pending,'CORRECT',{correction:{authors:[{name:'Lin Wei',scholarId:verified,authorOrder:1,contributorRole:'AUTHOR',correspondingAuthor:false}]}})
await eventually(async()=>(await lookup('Aurora distinct person fixture')).list[0].authors[0].scholarId,x=>x===verified)
console.log('PASS replay, stale versions, strong-key source linking, weak-key manual link/split, same-name review')
console.log('PASS delivery flow: four authorized types, anomaly correction, visitor filtered detail/source, updated statistics')

const statRows=JSON.parse(await fixture('statistics.json')).records
const analyticsImport=await json('DS-OPENALEX-FILE','statistics.json',statRows)
assert.equal(analyticsImport.insertedCount,8)
assert.equal(analyticsImport.indexedCount,8)
const analyticsScope='dataScope=SIMULATED&yearFrom=2012&yearTo=2012'
const dashboard=await api('/stats/dashboard?'+analyticsScope,{auth:false})
assert.equal(dashboard.achievementCount,3)
assert.equal(dashboard.scholarCount,2)
assert.equal(dashboard.institutionCount,2)
assert.equal(dashboard.paperCitationCount,19)
assert.equal(dashboard.fieldAssignments,4)
assert.equal(dashboard.institutionAssignments,4)
assert.deepEqual(dashboard.byYear,[{year:2012,count:3}])
assert.deepEqual(dashboard.byType.map(b=>b.count),[3,0,0,0])
assert.equal(dashboard.fields.page,1)
assert.equal(dashboard.institutions.page,1)
assert.deepEqual(dashboard.fields.list.map(r=>[r.fieldId,r.achievementCount,r.rank]),[['F0812',2,1],['F0830',2,1]])
assert.deepEqual(dashboard.institutions.list.map(r=>[r.institutionId,r.achievementCount,r.rank]),[['I001',2,1],['I002',2,1]])
assert.equal((await api('/stats/institutions?'+analyticsScope+'&q=I002',{auth:false})).list[0].achievementCount,2)
assert.equal((await api('/stats/fields?'+analyticsScope,{auth:false})).dataVersion,dashboard.dataVersion)
for(const [suffix,count] of [['&types=PAPER',3],['&institutionIds=I002',2],['&fieldBucket=F0812',2],['&fieldIds=F08',3]]){
  assert.equal((await api('/search/achievements?'+analyticsScope+suffix,{auth:false})).total,count)
}
assert.equal((await api('/stats/dashboard?dataScope=REAL&yearFrom=2012&yearTo=2012',{auth:false})).achievementCount,0)

const hotspots=await api('/stats/hot-topics?dataScope=SIMULATED&yearFrom=2014&yearTo=2014',{auth:false})
assert.equal(hotspots.comparison,'COMPARABLE')
assert.deepEqual(hotspots.previousWindow.sources,hotspots.currentWindow.sources)
assert.deepEqual(hotspots.previousWindow.classificationVersions,hotspots.currentWindow.classificationVersions)
assert.deepEqual(hotspots.fields.map(r=>[r.fieldId,r.previousCount,r.currentCount,r.delta,r.growthPercent,r.comparison]),
  [['F0812',2,3,1,50,'COMPARABLE'],['F0830',0,1,1,null,'NO_BASELINE']])
assert.deepEqual(hotspots.keywords.find(topic=>topic.text==='signal lattice'),{text:'signal lattice',count:3,weight:1})
assert.equal(hotspots.cooccurrences.find(pair=>pair.first==='graph atlas'&&pair.second==='signal lattice').count,1)
const exactTopic='/stats/hot-topics?dataScope=SIMULATED&yearFrom=2014&yearTo=2014&fieldIds=F0812&limit=1&keyword='
const knownTopic=await api(exactTopic+encodeURIComponent(' SIGNAL   LATTICE '),{auth:false})
assert.deepEqual(knownTopic.topics.map(t=>[t.text,t.previousCount,t.currentCount,t.previousShare,t.currentShare,t.growthPercent]),
  [['signal lattice',2,3,1,1,50]])
const emerging=await api(exactTopic+encodeURIComponent('GRAPH ATLAS'),{auth:false})
assert.deepEqual(emerging.topics.map(t=>[t.text,t.previousCount,t.currentCount,t.currentShare,t.growthPercent,t.comparison]),
  [['graph atlas',0,1,1/3,null,'NO_BASELINE']])
const absent=await api(exactTopic+'absent',{auth:false})
assert.deepEqual(absent.topics.map(t=>[t.text,t.previousCount,t.currentCount]),[['absent',0,0]])
assert.equal((await api('/stats/hot-topics?dataScope=SIMULATED&yearFrom=2014&yearTo=2014&previousYearFrom=2012&previousYearTo=2012')).comparison,'WINDOW_MISMATCH')
await api('/stats/hot-topics?yearFrom=2014&previousYearFrom=2013',{auth:false,status:400})

const graph=await api('/stats/coauthor-network?fieldIds=F08&'+analyticsScope,{auth:false})
assert.deepEqual(await api('/stats/coauthor-network?fieldIds=F08&'+analyticsScope),graph)
assert.equal(graph.nodes.length,2)
assert.deepEqual(graph.nodes.map(n=>n.degreeCentrality),[1,1])
assert.equal(new Set(graph.nodes.map(n=>n.communityId)).size,1)
assert.deepEqual(graph.edges.map(e=>e.weight),[1])
assert.equal(graph.dataVersion,dashboard.dataVersion)
assert.equal((await api('/stats/coauthor-network?fieldId=F08&'+analyticsScope,{auth:false})).edges.length,0)
const selectedEdge=graph.edges[0]
const single=await api('/stats/coauthor-network?fieldIds=F08&'+analyticsScope+'&limit=1&scholarId='+selectedEdge.targetScholarId,{auth:false})
assert.equal(single.nodeTotal,2)
assert.equal(single.edgeTotal,1)
assert.equal(single.nodes[0].scholarId,selectedEdge.targetScholarId)
assert.equal(single.edges.length,0)
assert.equal(single.truncated,true)
const pairQuery=selectedEdge.sourceScholarId+'&coauthorIds='+selectedEdge.targetScholarId
const shared=await api('/search/achievements?'+analyticsScope+'&fieldIds=F08&coauthorIds='+pairQuery,{auth:false})
assert.equal(shared.total,1)
const bridge=shared.list[0]
const recommendation=await api('/achievements/'+bridge.achievementId+'/related',{auth:false})
assert.equal(recommendation.items[0].title,'Signal lattice archive atlas methods')
assert.ok(!recommendation.items.some(item=>item.achievementId===bridge.achievementId))
assert.ok(recommendation.explanations[0].reasons.includes('CONTENT_SIMILARITY'))

const changedCoverage=statRows.slice(0,2).map((row,i)=>({...row,sourceIdentifier:'alternate-coverage-'+i,
  title:i===0?'Engineering catalogue parent bucket':'Engineering catalogue child bucket',fields:[i===0?'F08':'F0812'],
  paper:{...row.paper,doi:'10.4242/demo-coverage-'+i,publicationYear:2015},source:{name:'Alternate analytics teaching extract'}}))
assert.equal((await json('DS-DBLP-FILE','statistics-coverage.json',changedCoverage)).insertedCount,2)
const sourceChange=await api('/stats/hot-topics?dataScope=SIMULATED&yearFrom=2015&yearTo=2015',{auth:false})
assert.equal(sourceChange.comparison,'SOURCE_COVERAGE_CHANGED')
assert.equal(sourceChange.previousWindow.achievementCount,3)
assert.equal(sourceChange.currentWindow.achievementCount,2)
assert.ok(sourceChange.fields.every(item=>item.growthPercent===null))
const parentFilter='dataScope=SIMULATED&yearFrom=2015&yearTo=2015&fieldIds=F08'
assert.equal((await api('/search/achievements?'+parentFilter,{auth:false})).total,2)
assert.equal((await api('/search/achievements?'+parentFilter+'&fieldBucket=F08',{auth:false})).total,1)
assert.notEqual((await api('/stats/dashboard?'+analyticsScope,{auth:false})).dataVersion,dashboard.dataVersion)
console.log('PASS AC-F13 tied ranks and exact chart drill-down, AC-F14 comparable windows, source changes, related records and coauthor evidence')

const mathTask=await json('DS-DBLP-FILE','mathematics.json',[
  {...original,sourceIdentifier:'fixture-math',title:'Synthetic mathematics F0701',fields:['F0701'],institutions:['BUAA'],
    authors:[{name:'Lin Wei',orcid:'0000-0002-1825-0097'}],paper:{doi:'10.4242/fixture-math',publicationYear:2024}},
  {...original,sourceIdentifier:'fixture-other',title:'Synthetic without a valid field',fields:['UNKNOWN'],
    authors:['Synthetic author'],paper:{doi:'10.4242/fixture-other',publicationYear:2024}},
])
const math=(await lookup('Synthetic mathematics F0701')).list[0]
assert.equal(math.fields[0].fieldId,'F0701')
assert.equal(math.institutions[0].institutionId,'I-BUAA')
assert.ok(math.authors[0].scholarId)
const issues=(await actions(mathTask,'PENDING_REVIEW')).list
assert.equal(issues.length,1)
assert.equal(issues[0].candidate.sourceIdentifier,'fixture-other')
assert.ok(issues[0].warnings.some(w=>w.code==='UNCLASSIFIED'))
assert.equal((await api('/admin/crawl-tasks/'+mathTask.taskId+'/report')).qualitySummary.unclassifiedCount,1)
console.log('PASS F0701, institution alias, ORCID link and unclassified report')

// Both old and secondary samples must be safe to classify after the primary record changes.
const stale={...original,sourceIdentifier:'review-primary',title:'Review provenance sample',authors:['Earlier contributor'],
  fields:[],paper:{doi:'10.4242/review-provenance',publicationYear:2024,citationCount:3}}
const earlier=await json('DS-OPENALEX-FILE','earlier.json',[stale])
const latest={...stale,title:'Review provenance latest',authors:['Current contributor'],fields:['F0812'],
  updatedAt:'2026-11-27T09:00:00Z',paper:{...stale.paper,citationCount:81}}
await json('DS-OPENALEX-FILE','latest.json',[latest])
const secondary=await json('DS-DBLP-FILE','secondary.json',[{...stale,title:latest.title,sourceIdentifier:'review-secondary',
  source:{name:'Secondary fixture'}}])
assert.equal(secondary.linkedCount,1)
const primaryId=(await lookup(latest.title)).list[0].achievementId
const bindings=async()=>(await api('/admin/achievement-sources/'+primaryId)).bindings
const baseline=await bindings()
const initialCitations=(await stats()).paperCitationCount
for(const [task,fieldId] of [[earlier,'F0701'],[secondary,'F0812']]){
  const pendingIssue=(await actions(task,'PENDING_REVIEW')).list[0]
  assert.equal(pendingIssue.achievementId,primaryId)
  await resolve(pendingIssue,'CORRECT',{correction:{fields:[{fieldId,name:fieldId}]}})
  await eventually(()=>actions(task,'RESOLVED'),r=>r.list.some(x=>x.id===pendingIssue.id))
  const item=await api('/achievements/'+primaryId)
  assert.equal(item.title,latest.title)
  assert.equal(item.authors[0].name,'Current contributor')
  assert.equal(item.source.name,latest.source.name)
  assert.equal(item.paper.citationCount,81)
  assert.equal(item.fields[0].fieldId,fieldId)
  assert.deepEqual(await bindings(),baseline)
  const indexed=await eventually(()=>lookup(latest.title),r=>r.list[0]?.fields[0]?.fieldId===fieldId)
  assert.equal(indexed.list[0].citationCount,81)
  assert.equal((await stats()).paperCitationCount,initialCitations)
}
console.log('PASS stale and secondary reviews preserve current authors, citations, index, totals and source bindings')
await api('/admin/index-reconciliation',{method:'POST',status:202})
const checked=await eventually(()=>api('/admin/index-reconciliation'),x=>['SUCCEEDED','FAILED'].includes(x.status))
assert.equal(checked.status,'SUCCEEDED',JSON.stringify(checked))
assert.ok(checked.catalogChecked>=9&&checked.indexChecked>=9)
assert.equal(checked.failedRepairs,0)
console.log('PASS authoritative catalog and index reconciliation')
