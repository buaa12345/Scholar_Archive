<script setup lang="ts">
import {computed, ref, shallowRef, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import {api, qs, referenceName, referenceNames} from './api'
import type {Bucket, Page, Researcher, SearchPage} from './api'
import {catalogOptions, recordTypes, sourceLabel, typeLabel} from './catalog'
import {message} from './workflow'
import {mapLink} from './discover/data'

const full=import.meta.env.VITE_FULL_INDEX==='1'
const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const discover=full||import.meta.env.VITE_READ_ONLY!=='1'
const route=useRoute(),router=useRouter()
const page=shallowRef<SearchPage|null>(null),busy=ref(false),error=ref(''),filterError=ref(''),revision=ref(0)
const keyword=ref(''),authorName=ref(''),authorLookup=ref(''),institutionLookup=ref('')
const yearFrom=ref(''),yearTo=ref(''),sort=ref('relevance'),size=ref('20')
const dataScope=ref('ALL')
const fieldBucket=ref(''),coauthorIds=ref<string[]>([])
const groups=[['types','Record type','types'],['institutionIds','Institutions','institutions'],['fieldIds','Research fields','fields'],
  ['authorIds','Authors','authors'],['sources','Sources','sources']] as const
type Group=typeof groups[number][0]
const selected=ref<Record<Group,string[]>>({types:[],institutionIds:[],fieldIds:[],authorIds:[],sources:[]})
const visibleCounts=ref<Partial<Record<Group,number>>>({})
const batchSize=40
const labels=ref<Record<string,string>>({})
const institutionChoices=ref<{value:string;label:string}[]>([]),fieldChoices=ref<{value:string;label:string}[]>([])
const authorChoices=ref<Researcher[]>([])
const showSuggestions=ref(false),filtersOpen=ref(false)
function leaveSearch(event:FocusEvent){
  if(!(event.currentTarget as HTMLElement).contains(event.relatedTarget as Node|null))showSuggestions.value=false
}
const suggestions=ref<{text:string;kind:string;resourceId?:string|null}[]>([])

const value=(key:string)=>String(route.query[key]??'')
function list(key:string){const item=route.query[key];return (Array.isArray(item)?item:[item]).filter((x):x is string=>typeof x==='string')}
function queryPage(p=1){
  return '/search'+qs({q:keyword.value.trim(),...selected.value,authorName:authorName.value.trim(),
    fieldBucket:fieldBucket.value,coauthorIds:coauthorIds.value,
    yearFrom:yearFrom.value,yearTo:yearTo.value,dataScope:dataScope.value==='ALL'?'':dataScope.value,sort:sort.value,page:p,pageSize:size.value})
}
function submit(){
  if(yearFrom.value&&yearTo.value&&Number(yearFrom.value)>Number(yearTo.value)){
    filterError.value='The start year must not be later than the end year.';return
  }
  filterError.value='';showSuggestions.value=false
  router.push(queryPage())
}
function clearFilters(){
  institutionLookup.value='';authorLookup.value=''
  if(route.fullPath==='/search')revision.value++
}
function choose(key:Group,id:string,name:string){
  const entries=selected.value[key]
  if(!entries.includes(id)&&entries.length>=20){filterError.value='Select at most 20 values in a filter.';return}
  labels.value[`${key}:${id}`]=name
  selected.value[key]=entries.includes(id)?entries.filter(value=>value!==id):[...entries,id]
  submit()
}
const facetLabel=(key:Group,id:string)=>key==='types'?typeLabel(id):key==='sources'?sourceLabel(id):labels.value[`${key}:${id}`]??id
const visibleGroups=computed(()=>groups.filter(([key])=>!full||demo&&dataScope.value==='SIMULATED'||key!=='authorIds'))
const chips=computed(()=>groups.flatMap(([key])=>selected.value[key].map(id=>({key,id,label:facetLabel(key,id)}))))
function options(key:Group,facet:string){
  const results=new Map<string,Omit<Bucket,'count'>&{count?:number}>((page.value?.facets?.[facet]??[]).map(entry=>[entry.key,entry]))
  const all=key==='types'?Object.entries(recordTypes).map(([value,label])=>({value,label})):
    key==='fieldIds'?fieldChoices.value:key==='institutionIds'?institutionChoices.value:
    key==='authorIds'?authorChoices.value.map(a=>({value:a.scholarId,label:`${a.name} · ${referenceNames(a.institutions)}`})):[]
  for(const item of all){
    const existing=results.get(item.value)
    results.set(item.value,{key:item.value,label:item.label,count:existing?.count})
  }
  for(const id of selected.value[key])if(!results.has(id))results.set(id,{key:id,label:facetLabel(key,id)})
  const found=[...results.values()]
  const term=(key==='institutionIds'?institutionLookup.value:key==='authorIds'?authorLookup.value:'').trim().toLowerCase()
  if(!term)return found
  return found.filter(x=>x.label.toLowerCase().includes(term)||selected.value[key].includes(x.key)||
    (key==='authorIds'&&authorChoices.value.some(a=>a.scholarId===x.key)))
}

const facetOptions=computed(()=>Object.fromEntries(groups.map(([key,,facet])=>[key,options(key,facet)])))
const activeFilters=computed(()=>chips.value.length+Number(!!(yearFrom.value||yearTo.value))+Number(!!authorName.value)
  +Number(!!fieldBucket.value)+Number(!!coauthorIds.value.length)+Number(dataScope.value!=='ALL'))
const indexDate=computed(()=>{
  const stamp=page.value?.dataUpdatedAt
  if(!stamp)return ''
  const date=new Date(stamp.slice(0,10)+'T00:00:00')
  return Number.isNaN(date.getTime())?stamp:date.toLocaleDateString('en-GB',{day:'numeric',month:'short',year:'numeric'})
})
watch(()=>[route.fullPath,revision.value],async(_path,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  keyword.value=value('q');authorName.value=value('authorName');yearFrom.value=value('yearFrom');yearTo.value=value('yearTo')
  sort.value=value('sort')||'relevance';size.value=value('pageSize')||'20'
  dataScope.value=value('dataScope')||'ALL'
  fieldBucket.value=value('fieldBucket');coauthorIds.value=list('coauthorIds')
  for(const [key] of groups)selected.value[key]=list(key)
  busy.value=true;error.value='';filterError.value=''
  try{
    const found=await api<SearchPage>('/search/achievements'+queryPage(Number(value('page')||1)).slice('/search'.length),{signal:ctl.signal,public:true})
    if(ctl.signal.aborted)return
    for(const [key,,facet] of groups)for(const entry of found.facets?.[facet]??[]){
      if(selected.value[key].includes(entry.key))labels.value[`${key}:${entry.key}`]=entry.label
    }
    visibleCounts.value={}
    page.value=found
  }catch(e){if(!ctl.signal.aborted)error.value=message(e)}
  finally{if(!ctl.signal.aborted)busy.value=false}
},{immediate:true})

catalogOptions().then(({fields,institutions})=>{
  fieldChoices.value=fields
  institutionChoices.value=institutions.map(i=>({value:i.institutionId??'',label:referenceName(i)}))
  for(const [group,items] of [['fieldIds',fieldChoices.value],['institutionIds',institutionChoices.value]] as const){
    for(const item of items)labels.value[`${group}:${item.value}`]=item.label.trim()
  }
}).catch(e=>{filterError.value=message(e)})

watch(institutionLookup,(term,_old,onCleanup)=>{
  if(!term.trim())return
  const ctl=new AbortController()
  const timer=setTimeout(async()=>{
    try{
      const {list}=await api<Page<{institutionId:string;name:string}>>('/institutions'+qs({q:term.trim(),pageSize:30}),{signal:ctl.signal})
      if(ctl.signal.aborted)return
      const choices=new Map(institutionChoices.value.map(item=>[item.value,item]))
      for(const item of list)choices.set(item.institutionId,{value:item.institutionId,label:referenceName(item)})
      institutionChoices.value=[...choices.values()]
    }catch(e){if(!ctl.signal.aborted)filterError.value=message(e)}
  },250)
  onCleanup(()=>{clearTimeout(timer);ctl.abort()})
})
watch(authorLookup,(term,_old,onCleanup)=>{
  authorChoices.value=[]
  if(!term.trim())return
  const ctl=new AbortController()
  const timer=setTimeout(async()=>{
    try{
      const result=await api<Page<Researcher>>('/scholars'+qs({q:term.trim(),pageSize:15}),{signal:ctl.signal})
      if(!ctl.signal.aborted)authorChoices.value=result.list
    }catch(e){if(!ctl.signal.aborted)filterError.value=message(e)}
  },250)
  onCleanup(()=>{clearTimeout(timer);ctl.abort()})
})
watch([keyword,showSuggestions],([term,open],_old,onCleanup)=>{
  suggestions.value=[]
  if(!open||term.trim().length<2)return
  const ctl=new AbortController()
  const timer=setTimeout(async()=>{
    try{
      const data=await api<{suggestions:typeof suggestions.value}>('/search/suggest'+qs({q:term.trim().slice(0,100),limit:6}),{signal:ctl.signal,public:true})
      if(!ctl.signal.aborted)suggestions.value=data.suggestions
    }catch{ /* The search form remains usable when suggestions are unavailable. */ }
  },240)
  onCleanup(()=>{clearTimeout(timer);ctl.abort()})
})
function useSuggestion(suggestion:typeof suggestions.value[number]){
  if(suggestion.kind==='AUTHOR'&&suggestion.resourceId){
    keyword.value='';authorName.value=''
    if(selected.value.authorIds.includes(suggestion.resourceId))submit()
    else choose('authorIds',suggestion.resourceId,suggestion.text)
  }else{keyword.value=suggestion.text;submit()}
}
const pageLimit=computed(()=>page.value?Math.max(1,Math.min(Math.ceil(page.value.total/page.value.pageSize),Math.floor(10000/page.value.pageSize))):1)
</script>

<template>
  <div class="wrap discovery">
    <div class="search-head" @focusout="leaveSearch" @keydown.esc="showSuggestions=false">
    <p class="kicker">Open research index</p>
    <h1>Search academic records</h1>
    <form class="search" role="search" @submit.prevent="submit">
      <svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><circle cx="10.5" cy="10.5" r="7"/><path d="m16 16 5 5"/></svg>
      <input v-model="keyword" type="search" aria-label="Search keywords" maxlength="200" :placeholder="full?'Title, author or identifier':'Title, author or keyword'" :title="full?'Search by title, abstract, contributor, keyword or record number':undefined" @focus="showSuggestions=true" @input="showSuggestions=true">
      <button class="primary">Search <svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 12h16m-7-7 7 7-7 7"/></svg></button>
    </form>
    <ul v-if="suggestions.length" class="suggestions" aria-label="Search suggestions">
      <li v-for="s in suggestions" :key="`${s.kind}:${s.resourceId}:${s.text}`"><button type="button" @mousedown.prevent @click="useSuggestion(s)">
        <span class="tag">{{s.kind==='AUTHOR'?'Author':'Title'}}</span>{{s.text}}</button></li>
    </ul>
    </div>
    <div class="grid">
      <aside class="filter" aria-label="Search filters" :class="{'is-open':filtersOpen}">
        <div class="between">
          <h2><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M3 7h4m4 0h10M3 17h10m4 0h4"/><circle cx="9" cy="7" r="2.2"/><circle cx="15" cy="17" r="2.2"/></svg>
            <span>Filters</span>
            <button type="button" aria-controls="filter-panel" :aria-expanded="filtersOpen" @click="filtersOpen=!filtersOpen">
              Filters{{activeFilters?' ('+activeFilters+')':''}} <svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>
            </button>
          </h2>
          <RouterLink to="/search" @click="clearFilters">Clear all</RouterLink>
        </div>
        <div id="filter-panel">
        <form @submit.prevent="submit">
          <fieldset class="facet-group"><legend>Year range</legend><div class="year-range">
            <input id="year-from" aria-label="From" placeholder="From" v-model="yearFrom" type="number" min="1000" max="2100">
            <span aria-hidden="true">–</span>
            <input id="year-to" aria-label="To" placeholder="To" v-model="yearTo" type="number" min="1000" max="2100">
          </div></fieldset>
          <label for="author-name">{{full?'Author name':'Author name contains'}}</label><input id="author-name" v-model="authorName" placeholder="Enter a name" type="text" maxlength="100">
          <button class="pad-top">Apply filters</button>
        </form>
        <p v-if="filterError" class="errorbox" role="alert">{{filterError}}</p>
        <template v-if="!full||demo"><label for="search-data-scope">Data scope</label><select id="search-data-scope" v-model="dataScope" @change="submit">
          <option value="ALL">{{demo?'Full archive':'All public records'}}</option><option v-if="!demo" value="REAL">Real metadata</option><option value="SIMULATED">{{demo?"Demo records":"Simulated records"}}</option></select></template>
        <fieldset v-for="[key,title] in visibleGroups" :key="key" class="facet-group" :data-facet="key">
          <legend>{{title}}</legend>
          <input v-if="key==='authorIds'" v-model="authorLookup" type="search" aria-label="Find researcher" placeholder="Find a researcher">
          <input v-if="key==='institutionIds'" v-model="institutionLookup" type="search" aria-label="Find institution" placeholder="Find an institution">
          <div class="facet-options">
            <label v-for="entry in facetOptions[key].slice(0,visibleCounts[key]??batchSize)" :key="entry.key" class="facet-option">
              <input type="checkbox" :checked="selected[key].includes(entry.key)" @change="choose(key,entry.key,entry.label)">
              {{key==='types'?typeLabel(entry.key):key==='sources'?sourceLabel(entry.label):entry.label}} <span v-if="entry.count!=null">{{entry.count.toLocaleString('en-US')}}</span>
            </label>
            <button v-if="facetOptions[key].length>(visibleCounts[key]??batchSize)" type="button"
              @click="visibleCounts[key]=(visibleCounts[key]??batchSize)+batchSize">Show more {{title.toLowerCase()}}</button>
            <p v-if="!facetOptions[key].length" class="small muted">No matching options.</p>
          </div>
        </fieldset>
        </div>
      </aside>
      <section class="results" :aria-busy="busy">
        <div class="between result-tools"><div><strong aria-live="polite">{{page ? `${page.total.toLocaleString('en-US')} matching ${page.total===1?'record':'records'}` : 'Search results'}}</strong>
          <span v-if="indexDate" class="small muted updated" :title="page?.dataUpdatedAt??''">Index updated {{indexDate}}</span></div>
          <div class="row"><label for="record-sort">Sort by</label><select id="record-sort" v-model="sort" @change="submit">
            <option value="relevance">Relevance</option><option value="year_desc">Newest year</option>
            <option value="citations_desc">Citations</option><option value="updated_desc">Last updated</option>
          </select></div>
        </div>
        <div v-if="chips.length||yearFrom||yearTo||authorName||fieldBucket||coauthorIds.length" class="filter-chips pad-top" aria-label="Selected filters">
          <button v-for="chip in chips" :key="`${chip.key}:${chip.id}`" :aria-label="`Remove ${chip.label}`" @click="choose(chip.key,chip.id,chip.label)">{{chip.label}} ×</button>
          <button v-if="yearFrom||yearTo" @click="yearFrom='';yearTo='';submit()">Years {{yearFrom||'Any'}}–{{yearTo||'Any'}} ×</button>
          <button v-if="authorName" @click="authorName='';submit()">Author: {{authorName}} ×</button>
          <button v-if="fieldBucket" @click="fieldBucket='';submit()">Exact field: {{facetLabel('fieldIds',fieldBucket)}} ×</button>
          <button v-if="coauthorIds.length" @click="coauthorIds=[];submit()">
            {{coauthorIds.length>1?'Shared records':'Contributor'}}: {{coauthorIds.map(id=>facetLabel('authorIds',id)).join(' + ')}} ×
          </button>
        </div>
        <p v-if="busy" class="load" role="status">{{page?'Updating results…':'Loading records…'}}</p>
        <p v-if="error" class="errorbox" role="alert">{{error}} <button type="button" @click="revision++">Retry</button></p>
        <template v-if="page&&!error&&!busy">
          <p v-if="!page.list.length&&!busy" class="empty">No matching records. Try a shorter query or clear a filter.</p>
          <article v-for="r in page.list" :key="r.achievementId" class="result" :data-type="r.type">
            <div class="record-line">
              <span class="record-kind">
                <svg class="icon" viewBox="0 0 24 24" aria-hidden="true">
                  <path v-if="r.type==='AWARD'" d="M8 14 6 22l6-3 6 3-2-8M19 9a7 7 0 1 1-14 0 7 7 0 0 1 14 0Z"/>
                  <path v-else-if="r.type==='PATENT'" d="M9 18h6m-5 3h4m-5-6c0-2-4-3-4-7a7 7 0 0 1 14 0c0 4-4 5-4 7Z"/>
                  <path v-else-if="r.type==='PROJECT'" d="M2 5h8l2 3h10v12H2Zm0 6h20"/>
                  <path v-else d="M5 2h9l5 5v15H5Zm8 0v6h6M9 12h6m-6 4h6"/>
                </svg>{{typeLabel(r.type)}}
              </span>
              <span v-if="r.year">{{r.year}}</span>
              <span v-if="r.isSimulated" class="simulated">Simulated</span>
              <RouterLink v-if="discover&&r.type==='PAPER'" class="galaxy-link" :to="mapLink(r)" :aria-label="'Explore in Academic Galaxy · '+r.title">
                <svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><circle cx="5" cy="15" r="3"/><circle cx="12" cy="5" r="2.5"/><circle cx="19" cy="17" r="3.5"/><path d="M7 12l4-5m3 0 4 7M8 15l7 2"/></svg>Explore
              </RouterLink>
            </div>
            <h3><RouterLink :to="{name:'record',params:{id:r.achievementId},query:{from:route.fullPath}}">{{r.title}}</RouterLink></h3>
            <div class="author-links small"><template v-for="(author,i) in (full?r.authors?.slice(0,12):r.authors)" :key="i">
              <RouterLink v-if="author.scholarId" :to="`/scholar/${encodeURIComponent(author.scholarId)}`">{{author.name}}</RouterLink>
              <span v-else>{{author.name}}</span></template><span v-if="full&&(r.authors?.length??0)>12">+{{(r.authors?.length??0)-12}} more</span></div>
            <p class="small muted record-meta">
              <span v-if="r.institutions?.length">{{referenceNames(r.institutions)}}</span>
              <span>{{sourceLabel(r.source?.name??'Source unavailable')}}</span>
              <span v-if="r.citationCount!=null">{{r.citationCount.toLocaleString('en-US')}} {{r.citationCount===1?'citation':'citations'}}</span>
              <span v-else-if="r.type==='PAPER'">Citations unavailable</span>
            </p>
          </article>
          <div class="pager"><span>Page {{page.page}} of {{pageLimit}}</span><div class="row">
            <label for="page-size">Per page</label><select id="page-size" v-model="size" @change="submit"><option v-for="n in [10,20,50,100]" :key="n">{{n}}</option></select>
            <RouterLink v-if="page.page>1" class="pager-link" :to="queryPage(page.page-1)">Previous</RouterLink>
            <RouterLink v-if="page.page<pageLimit" class="pager-link" :to="queryPage(page.page+1)">Next</RouterLink>
          </div></div>
          <p v-if="page.total>10000" class="small muted">Narrow the filters to browse beyond the first 10,000 matches.</p>
        </template>
      </section>
    </div>
  </div>
</template>
