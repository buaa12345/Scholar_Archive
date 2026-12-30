<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import type {LocationQueryRaw} from 'vue-router'
import {api,qs,referenceName} from './api'
import type {Page,Reference,Researcher,SearchPage} from './api'
import {catalogOptions,recordTypes,sourceLabel,typeLabel} from './catalog'
import {message} from './workflow'
import {percent} from './analytics'
import type {Change,Dashboard,HotTopics,Network} from './analytics'
import StatsRanking from './StatsRanking.vue'
import CollaborationGraph from './CollaborationGraph.vue'
import AdminNav from './AdminNav.vue'

const full=import.meta.env.VITE_FULL_INDEX==='1'
const route=useRoute(),router=useRouter()
const admin=computed(()=>route.path.startsWith('/admin/'))
const view=computed(()=>admin.value||(!full&&route.query.view==='network')?'network':route.query.view==='hotspots'?'hotspots':'overview')
const tabs=[{id:'overview',label:'Overview'},{id:'hotspots',label:full?'Compare years':'Field hotspots'},{id:'network',label:'Collaboration network'}].filter(tab=>!full||tab.id!=='network')
const dashboard=ref<Dashboard>(),hotspots=ref<HotTopics>(),network=ref<Network>()
const coverage=computed(()=>dashboard.value?.paperCoverage)
const metrics=[
  ['abstracts','Abstract available'],['citations','Citation count reported'],
  ['affiliations','Institution linked'],['linkedAuthors','At least one researcher linked']
] as const
const snapshot=computed(()=>dashboard.value??hotspots.value??network.value)
const busy=ref(false),error=ref(''),inputError=ref(''),revision=ref(0)
const catalogError=ref('')
const fieldOptions=ref<{value:string;label:string}[]>([]),institutionOptions=ref<Reference[]>([])
const sourceOptions=ref<string[]>([])
const researcherLookup=ref(''),researchers=ref<Researcher[]>([])
const warnings:Record<string,string>={
  NO_BASELINE:'No comparable baseline', WINDOW_MISMATCH:'Use consecutive windows of equal length to compare growth.',
  SOURCE_COVERAGE_CHANGED:'Source coverage changed. Apply a common source filter to compare growth.',
  CLASSIFICATION_CHANGED:'Classification versions differ. Use windows with a common classification to compare growth.',
  RULE_CHANGED:'Data processing rules differ. Compare windows processed under the same rules.',
}
const value=(key:string)=>String(route.query[key]??'')
function values(key:string){
  const item=route.query[key]
  return (Array.isArray(item)?item:[item]).filter((v):v is string=>typeof v==='string')
}
function applied(){
  return {
    dataScope:value('dataScope')||undefined,types:values('types'),sources:values('sources'),
    yearFrom:value('yearFrom')||undefined,yearTo:value('yearTo')||undefined,
    fieldIds:values('fieldIds'),institutionIds:values('institutionIds'),
  }
}
const searchQuery=computed(()=>applied())
const draft=ref({dataScope:'ALL',types:[] as string[],source:'',yearFrom:'',yearTo:'',fieldId:'',institutionId:'',
  previousYearFrom:'',previousYearTo:'',scholarId:'',keyword:''})
function submit(){
  const f=draft.value
  if(f.yearFrom&&f.yearTo&&Number(f.yearTo)<Number(f.yearFrom)){
    inputError.value='The end year must be on or after the start year.';return
  }
  if(view.value==='hotspots'&&(Boolean(f.previousYearFrom)!==Boolean(f.previousYearTo)||Number(f.previousYearFrom)>Number(f.previousYearTo))){
    inputError.value='Enter both comparison years in ascending order.';return
  }
  if(view.value==='network'&&!f.fieldId&&!f.scholarId){
    inputError.value='Select a research field or a researcher.';return
  }
  router.push({query:{
    view:!admin.value&&view.value!=='overview'?view.value:undefined,dataScope:f.dataScope==='ALL'?undefined:f.dataScope,
    types:f.types,sources:f.source||undefined,yearFrom:f.yearFrom||undefined,yearTo:f.yearTo||undefined,
    fieldIds:f.fieldId||undefined,institutionIds:f.institutionId||undefined,
    previousYearFrom:view.value==='hotspots'?f.previousYearFrom||undefined:undefined,
    previousYearTo:view.value==='hotspots'?f.previousYearTo||undefined:undefined,
    keyword:view.value==='hotspots'?f.keyword.trim()||undefined:undefined,
    scholarId:view.value==='network'?f.scholarId||undefined:undefined,
  }})
}
function switchView(id:string){
  return {path:'/stats',query:{...applied(),view:id==='overview'?undefined:id}}
}
function drill(bucket:LocationQueryRaw){
  return {path:'/search',query:{...searchQuery.value,...bucket}}
}
const appliedField=computed(()=>values('fieldIds')[0]??'')
const selectedTopic=computed(()=>value('keyword').trim()?hotspots.value?.topics[0]:undefined)
const keywordWindows=computed(()=>{
  const topic=selectedTopic.value
  if(!topic)return []
  return [{label:'Comparison window',count:topic.previousCount,share:topic.previousShare},
    {label:'Current window',count:topic.currentCount,share:topic.currentShare}]
})
function hotField(fieldId:string,period:{yearFrom:number;yearTo:number}){
  return drill({fieldBucket:fieldId,yearFrom:period.yearFrom,yearTo:period.yearTo})
}
function changeLabel(item:Change){
  if(item.growthPercent===null)return item.comparison==='NO_BASELINE'?warnings.NO_BASELINE:'Not comparable'
  const delta=item.delta??0
  return (delta>0?'+':'')+delta+' ('+(item.growthPercent>0?'+':'')+percent(item.growthPercent/100)+')'
}
const byYear=computed(()=>{
  const years=dashboard.value?.byYear??[]
  const first=years[0]?.year,last=years.at(-1)?.year
  if(first==null||last==null||last-first>100)return years
  const counts=new Map(years.map(y=>[y.year,y.count]))
  return Array.from({length:last-first+1},(_,i)=>({year:first+i,count:counts.get(first+i)??0}))
})
const maxYearCount=computed(()=>Math.max(1,...byYear.value.map(y=>y.count)))
const maxTypeCount=computed(()=>Math.max(1,...(dashboard.value?.byType??[]).map(t=>t.count)))

watch(()=>[route.fullPath,revision.value],async(_new,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  const filters=applied(),selected=view.value
  draft.value={dataScope:filters.dataScope??'ALL',types:filters.types,source:filters.sources[0]??'',yearFrom:filters.yearFrom??'',
    yearTo:filters.yearTo??'',fieldId:filters.fieldIds[0]??'',institutionId:filters.institutionIds[0]??'',
    previousYearFrom:value('previousYearFrom'),previousYearTo:value('previousYearTo'),scholarId:value('scholarId'),keyword:value('keyword')}
  dashboard.value=undefined;hotspots.value=undefined;network.value=undefined
  error.value='';inputError.value='';busy.value=false
  if(selected==='network'&&!filters.fieldIds.length&&!draft.value.scholarId)return
  busy.value=true
  try{
    const options={signal:ctl.signal}
    if(selected==='overview'){
      const found=await api<Dashboard>('/stats/dashboard'+qs({...filters,fieldPage:value('fieldPage'),institutionPage:value('institutionPage')}),options)
      if(!ctl.signal.aborted)dashboard.value=found
    }else if(selected==='hotspots'){
      const found=await api<HotTopics>('/stats/hot-topics'+qs({...filters,compareLatest:true,
        previousYearFrom:draft.value.previousYearFrom,previousYearTo:draft.value.previousYearTo,keyword:draft.value.keyword}),options)
      if(!ctl.signal.aborted)hotspots.value=found
    }else{
      const found=await api<Network>('/stats/coauthor-network'+qs({...filters,limit:40,scholarId:draft.value.scholarId}),options)
      if(!ctl.signal.aborted)network.value=found
    }
  }catch(e){if(!ctl.signal.aborted)error.value=message(e)}
  finally{if(!ctl.signal.aborted)busy.value=false}
},{immediate:true})

catalogOptions().then(({fields,institutions})=>{fieldOptions.value=fields;institutionOptions.value=institutions})
  .catch(e=>{catalogError.value=message(e)})
api<SearchPage>('/search/achievements?pageSize=1').then(page=>{sourceOptions.value=page.facets?.sources?.map(s=>s.key)??[]}).catch(()=>{})
watch([researcherLookup,()=>draft.value.scholarId],([term,id],_old,onCleanup)=>{
  const ctl=new AbortController()
  const timer=setTimeout(async()=>{
    try{
      if(!term.trim()){
        const item=id?await api<Researcher>('/scholars/'+encodeURIComponent(id),{signal:ctl.signal}):null
        if(!ctl.signal.aborted)researchers.value=item?[item]:[]
        return
      }
      const result=await api<Page<Researcher>>('/scholars'+qs({q:term.trim(),pageSize:15}),{signal:ctl.signal})
      if(!ctl.signal.aborted)researchers.value=result.list
    }catch(e){if(!ctl.signal.aborted)inputError.value=message(e)}
  },250)
  onCleanup(()=>{clearTimeout(timer);ctl.abort()})
},{immediate:true})
</script>

<template>
  <div class="wrap">
    <div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / {{admin?'Administration':'Public portal'}}</div>
    <h1>{{admin?'Collaboration Network':'Research Statistics'}}</h1>
    <div :class="{admin}">
      <AdminNav v-if="admin"/>
      <div class="analytics-content">
        <nav v-if="!admin" class="tabs" aria-label="Statistics views">
          <RouterLink v-for="tab in tabs" :key="tab.id" :to="switchView(tab.id)" custom v-slot="{href,navigate}">
            <a :href="href" :aria-current="tab.id===view?'page':undefined" @click="navigate">{{tab.label}}</a>
          </RouterLink>
        </nav>
        <form class="card analytics-filters" @submit.prevent="submit">
          <div class="analytics-controls">
            <label v-if="!full">Data scope <select v-model="draft.dataScope">
              <option value="ALL">All public records</option><option value="REAL">Real metadata</option><option value="SIMULATED">Simulated records</option>
            </select></label>
            <label>Research field <select v-model="draft.fieldId">
              <option value="">All fields</option>
              <option v-for="field in fieldOptions" :key="field.value" :value="field.value">{{field.label}}</option>
            </select></label>
            <label>Institution <select v-model="draft.institutionId">
              <option value="">All institutions</option>
              <option v-for="item in institutionOptions" :key="item.institutionId" :value="item.institutionId">{{referenceName(item)}}</option>
            </select></label>
            <label>Source <select v-model="draft.source"><option value="">All sources</option>
              <option v-if="draft.source&&!sourceOptions.includes(draft.source)" :value="draft.source">{{sourceLabel(draft.source)}}</option>
              <option v-for="source in sourceOptions" :key="source" :value="source">{{sourceLabel(source)}}</option>
            </select></label>
            <label>From year <input v-model="draft.yearFrom" type="number" min="1000" max="2100"></label>
            <label>To year <input v-model="draft.yearTo" type="number" min="1000" max="2100"></label>
            <template v-if="view==='hotspots'">
              <label>{{full?'Search terms':'Paper keyword'}} <input v-model="draft.keyword" type="search" maxlength="160" :placeholder="full?'Optional keywords':'Exact keyword, optional'" ></label>
              <label>Comparison from year <input v-model="draft.previousYearFrom" type="number" min="1000" max="2100"></label>
              <label>Comparison to year <input v-model="draft.previousYearTo" type="number" min="1000" max="2100"></label>
            </template>
            <template v-if="view==='network'">
              <label>Find researcher <input v-model="researcherLookup" type="search" maxlength="100" placeholder="Name or ORCID"></label>
              <label>Focus researcher <select v-model="draft.scholarId">
                <option value="">Any researcher in the field</option>
                <option v-if="draft.scholarId&&!researchers.some(r=>r.scholarId===draft.scholarId)" :value="draft.scholarId">{{draft.scholarId}}</option>
                <option v-for="person in researchers" :key="person.scholarId" :value="person.scholarId">{{person.name}}</option>
              </select></label>
            </template>
          </div>
          <fieldset class="analytics-types"><legend>Record types</legend>
            <label v-for="(name,key) in recordTypes" :key="key"><input v-model="draft.types" :value="key" type="checkbox"> {{name}}</label>
          </fieldset>
          <p v-if="inputError||catalogError" class="errorbox" role="alert">{{inputError||catalogError}}</p>
          <button class="primary">Apply filters</button>
        </form>
        <p v-if="busy" class="load" role="status">Loading statistics…</p>
        <p v-if="error" class="errorbox" role="alert">{{error}} <button @click="revision++">Retry</button></p>
        <p v-if="snapshot?.stale" class="errorbox" role="status">Showing the last available dashboard. <button @click="revision++">Retry</button></p>
        <p v-if="snapshot" class="small muted analytics-snapshot">
          As of {{snapshot.asOf}} · {{snapshot.dataScope==='ALL'?'All public records':snapshot.dataScope==='REAL'?'Real metadata':'Simulated records'}}
          · Snapshot <span :title="snapshot.dataVersion">{{snapshot.dataVersion.slice(0,12)}}</span>
          · Classification {{snapshot.classificationVersion}} · {{snapshot.algorithmVersion}}
        </p>

        <template v-if="dashboard">
          <div class="stats">
            <div class="stat"><strong>{{dashboard.achievementCount.toLocaleString('en-US')}}</strong><span>Published records</span></div>
            <div v-if="full" class="stat"><strong>{{dashboard.authorMentions?.toLocaleString('en-US')}}</strong><span>Author credits</span></div>
            <div v-else class="stat"><strong>{{dashboard.scholarCount}}</strong><span>Researchers</span></div>
            <div class="stat"><strong>{{dashboard.institutionCount.toLocaleString('en-US')}}</strong><span>Institutions</span></div>
            <div class="stat"><strong>{{dashboard.paperCoverage?.citations===0?'—':dashboard.paperCitationCount.toLocaleString('en-US')}}</strong><span>Paper citations</span></div>
          </div>
          <div class="analytics-pair">
            <section class="card">
              <h2 v-if="full">Records by source</h2>
              <ul v-if="full" class="type-bars">
                <li v-for="entry in dashboard.sources" :key="entry.key">
                  <div class="between"><RouterLink :to="drill({sources:entry.key})">{{entry.key}}</RouterLink>
                    <strong>{{entry.count.toLocaleString('en-US')}}</strong></div>
                  <div class="bar-track" aria-hidden="true"><i :style="{width:percent(entry.count/Math.max(1,dashboard.achievementCount))}"></i></div>
                </li>
              </ul>
              <h2 :class="{'pad-top':full}">Records by type</h2>
              <ul class="type-bars">
                <li v-for="item in dashboard.byType" :key="item.type">
                  <div class="between">
                    <RouterLink v-if="item.count" :to="drill({types:item.type})">{{typeLabel(item.type)}}</RouterLink>
                    <span v-else>{{typeLabel(item.type)}}</span><strong>{{item.count.toLocaleString('en-US')}}</strong>
                  </div>
                  <div class="bar-track" aria-hidden="true"><i :style="{width:(100*item.count/maxTypeCount)+'%'}"></i></div>
                </li>
              </ul>
            </section>
            <section class="card">
              <h2>Records by year</h2>
              <div v-if="byYear.length" class="year-chart" :class="{recent:full}" aria-label="Published records by year">
                <component v-for="item in (full?[...byYear].reverse():byYear)" :key="item.year" :is="item.count?'RouterLink':'span'" class="year-bar"
                  :to="item.count?drill({yearFrom:item.year,yearTo:item.year}):undefined" :aria-label="item.year+', '+item.count+' records'">
                  <strong>{{item.count.toLocaleString('en-US')}}</strong>
                  <span class="year-fill" aria-hidden="true" :style="{height:(7*item.count/maxYearCount)+'rem'}"></span>
                  <span>{{item.year}}</span>
                </component>
              </div>
              <p v-else class="empty">No dated records in this scope.</p>
              <p v-if="dashboard.undatedCount" class="small muted">{{dashboard.undatedCount}} records have no year.</p>
            </section>
          </div>
          <section v-if="full&&coverage&&coverage.total" class="card coverage">
            <h2>Paper metadata coverage</h2>
            <p class="small muted">Across {{coverage.total.toLocaleString('en-US')}} papers in this selection. Reported counts include zero citations.</p>
            <ul class="type-bars">
              <li v-for="[key,name] in metrics" :key="key">
                <div class="between"><span>{{name}}</span>
                  <strong>{{coverage[key].toLocaleString('en-US')}} · {{percent(coverage[key]/coverage.total)}}</strong></div>
                <div class="bar-track" aria-hidden="true"><i :style="{width:percent(coverage[key]/coverage.total)}"></i></div>
              </li>
            </ul>
          </section>
          <p class="small muted"><template v-if="full">Each byline counts as one author credit. A person may receive credit on several records. Rankings cover only reported affiliations and fields. </template>Each record counts once in the overview and once per assigned institution or field.
            {{dashboard.institutionAssignments}} institution assignments · {{dashboard.fieldAssignments}} field assignments.</p>
          <div class="analytics-pair">
            <StatsRanking title="Research field ranking" :list="dashboard.fields" :query="searchQuery" page-key="fieldPage" :route-query="route.query"/>
            <StatsRanking title="Institution ranking" :list="dashboard.institutions" :query="searchQuery" page-key="institutionPage" :route-query="route.query"/>
          </div>
        </template>

        <template v-if="hotspots">
          <div class="analytics-pair">
            <section v-for="[caption,period] in [['Comparison window',hotspots.previousWindow],['Current window',hotspots.currentWindow]] as const"
              :key="caption" class="card">
              <h2>{{caption}} · {{period.yearFrom}}–{{period.yearTo}}</h2>
              <p>{{period.achievementCount}} records · {{period.paperCount}} papers</p>
              <p class="small muted">Sources: {{period.sources.map(sourceLabel).join(', ')||'None'}}</p>
              <p class="small muted">Classification {{period.classificationVersions.join(', ')||'unavailable'}}
                · Processing rules {{period.ruleVersions.join(', ')||'unavailable'}}</p>
            </section>
          </div>
          <p v-if="warnings[hotspots.comparison]" class="notice" role="status">{{warnings[hotspots.comparison]}}</p>
          <section class="card pad-top">
            <div class="between"><h2>Field activity</h2>
              <RouterLink v-if="!full&&appliedField" :to="{path:'/stats',query:{...searchQuery,view:'network'}}">View field network</RouterLink>
            </div>
            <p v-if="!hotspots.fields.length" class="empty">No field activity in these windows.</p>
            <div v-else class="analytics-table"><table>
              <thead><tr><th scope="col">Field</th><th scope="col">Comparison</th><th scope="col">Current</th><th scope="col">Change</th></tr></thead>
              <tbody><tr v-for="item in hotspots.fields" :key="item.fieldId">
                <th scope="row">{{referenceName(item)}}</th>
                <td><RouterLink v-if="item.previousCount" :to="hotField(item.fieldId,hotspots.previousWindow)">{{item.previousCount}} · {{percent(item.previousShare)}}</RouterLink><span v-else>0</span></td>
                <td><RouterLink v-if="item.currentCount" :to="hotField(item.fieldId,hotspots.currentWindow)">{{item.currentCount}} · {{percent(item.currentShare)}}</RouterLink><span v-else>0</span></td>
                <td>{{changeLabel(item)}}</td>
              </tr></tbody>
            </table></div>
          </section>
          <div v-if="!full" class="analytics-pair">
            <section class="card">
              <h2>Paper keywords</h2>
              <p v-if="!hotspots.topics.length" class="empty">No indexed paper keywords in these windows.</p>
              <div v-else-if="selectedTopic" aria-live="polite">
                <h3>{{selectedTopic.text}}</h3>
                <ul class="type-bars">
                  <li v-for="period in keywordWindows" :key="period.label">
                    <div class="between"><span>{{period.label}}</span><strong>{{period.count}} · {{percent(period.share)}}</strong></div>
                    <div class="bar-track" aria-hidden="true"><i :style="{width:percent(period.share)}"></i></div>
                  </li>
                </ul>
                <p>{{changeLabel(selectedTopic)}}</p>
              </div>
              <div v-else class="analytics-table"><table>
                <thead><tr><th scope="col">Keyword</th><th scope="col">Comparison</th><th scope="col">Current</th><th scope="col">Change</th></tr></thead>
                <tbody><tr v-for="item in hotspots.topics" :key="item.text">
                  <th scope="row">{{item.text}}
                    <span v-for="point in [...item.previousTrend,...item.trend]" :key="point.year" class="keyword-year">{{point.year}} · {{point.count}}</span>
                  </th>
                  <td>{{item.previousCount}} · {{percent(item.previousShare)}}</td><td>{{item.currentCount}} · {{percent(item.currentShare)}}</td><td>{{changeLabel(item)}}</td>
                </tr></tbody>
              </table></div>
            </section>
            <section class="card">
              <h2>Keywords appearing together</h2>
              <p v-if="!hotspots.cooccurrences.length" class="empty">No keyword pairs in the current window.</p>
              <ul v-else class="rowlist">
                <li v-for="pair in hotspots.cooccurrences" :key="pair.first+'|'+pair.second">{{pair.first}} + {{pair.second}} · {{pair.count}} papers</li>
              </ul>
            </section>
          </div>
        </template>

        <section v-if="view==='network'&&!error&&!busy" class="card">
          <h2 v-if="!admin">Collaboration network</h2>
          <CollaborationGraph v-if="network" :network="network" :query="searchQuery" :focus="value('scholarId')"/>
          <p v-else class="empty">Select a field or a researcher to explore shared records.</p>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.analytics-content{min-width:0}
.tabs [aria-current="page"]{border-bottom:2px solid var(--red);color:var(--red)}
.analytics-filters{margin:1rem 0}
.analytics-controls{display:grid;grid-template-columns:repeat(auto-fit,minmax(10.5rem,1fr));gap:.8rem}
.analytics-controls label{display:grid;align-content:start;gap:.25rem}
.analytics-controls input,.analytics-controls select{width:100%;min-width:0}
.coverage{margin-top:1rem}
.coverage ul{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,22rem),1fr));gap:1rem 2rem}
.analytics-types{display:flex;flex-wrap:wrap;gap:.4rem 1.2rem;margin:1rem 0;padding:.45rem .75rem;border:1px solid #e5d9cc}
.analytics-types label{display:inline-flex;align-items:center;gap:.3rem}
.analytics-snapshot{overflow-wrap:anywhere}
.analytics-pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:1rem;margin:1rem 0}
.type-bars{padding:0;margin:0;list-style:none}
.type-bars li{position:relative;margin:.5rem 0 .8rem}
.type-bars a::after{position:absolute;inset:0;content:''}
.bar-track{height:.55rem;border-radius:2px;background:#eee2d7;margin-top:.25rem}
.bar-track i,.year-fill{display:block;background:#8b2131;border-radius:2px}
.bar-track i{height:100%}
.stat strong{font-size:clamp(1.1rem,2vw,1.7rem);font-variant-numeric:tabular-nums}
.year-chart.recent{flex-direction:row-reverse;justify-content:flex-start}
.year-chart.recent .year-bar{min-width:5.2rem}
.year-chart{display:flex;align-items:flex-end;gap:.4rem;min-height:10rem;overflow-x:auto;padding:.35rem}
.year-bar{display:grid;justify-items:center;gap:.22rem;flex:1 0 2.9rem;max-width:6rem;font-size:.85rem;text-align:center}
.year-fill{width:100%;min-height:2px}
.analytics-table{overflow-x:auto}
.analytics-table table{width:100%;border-collapse:collapse}
.analytics-table td,.analytics-table th{text-align:left;padding:.52rem;border-bottom:1px solid #e9ded4}
.keyword-year{display:inline-block;margin:.13rem .35rem .13rem 0;font-size:.8rem;font-weight:normal}
@media(max-width:760px){.analytics-pair{grid-template-columns:minmax(0,1fr)}}
</style>
