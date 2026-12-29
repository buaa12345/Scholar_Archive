<script setup lang="ts">
import {computed, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import {api, qs, referenceName, referenceNames} from './api'
import type {Bucket, Page, Researcher, SearchPage} from './api'
import {catalogOptions, recordTypes, sourceLabel, typeLabel} from './catalog'
import {message} from './workflow'

const full=import.meta.env.VITE_FULL_INDEX==='1'
const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const route=useRoute(),router=useRouter()
const page=ref<SearchPage|null>(null),busy=ref(false),error=ref(''),filterError=ref(''),revision=ref(0)
const keyword=ref(''),authorName=ref(''),authorLookup=ref(''),institutionLookup=ref('')
const yearFrom=ref(''),yearTo=ref(''),sort=ref('relevance'),size=ref('20')
const dataScope=ref('ALL')
const fieldBucket=ref(''),coauthorIds=ref<string[]>([])
const groups=[['types','Record type','types'],['institutionIds','Institutions','institutions'],['fieldIds','Research fields','fields'],
  ['authorIds','Authors','authors'],['sources','Sources','sources']] as const
type Group=typeof groups[number][0]
const selected=ref<Record<Group,string[]>>({types:[],institutionIds:[],fieldIds:[],authorIds:[],sources:[]})
const labels=ref<Record<string,string>>({})
const institutionChoices=ref<{value:string;label:string}[]>([]),fieldChoices=ref<{value:string;label:string}[]>([])
const authorChoices=ref<Researcher[]>([])
const showSuggestions=ref(false)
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
function choose(key:Group,id:string,name:string){
  const entries=selected.value[key]
  if(!entries.includes(id)&&entries.length>=20){filterError.value='Select at most 20 values in a filter.';return}
  labels.value[`${key}:${id}`]=name
  selected.value[key]=entries.includes(id)?entries.filter(value=>value!==id):[...entries,id]
  submit()
}
const facetLabel=(key:Group,id:string)=>key==='types'?typeLabel(id):key==='sources'?sourceLabel(id):labels.value[`${key}:${id}`]??id
const visibleGroups=computed(()=>groups.filter(([key])=>!full||demo&&dataScope.value==='SIMULATED'||!['types','authorIds'].includes(key)))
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
  return key==='institutionIds'&&institutionLookup.value.trim()?found.filter(x=>x.label.toLowerCase().includes(institutionLookup.value.trim().toLowerCase())||selected.value[key].includes(x.key)):found
}

watch(()=>[route.fullPath,revision.value],async(_path,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  keyword.value=value('q');authorName.value=value('authorName');yearFrom.value=value('yearFrom');yearTo.value=value('yearTo')
  sort.value=value('sort')||'relevance';size.value=value('pageSize')||'20'
  dataScope.value=value('dataScope')||'ALL'
  fieldBucket.value=value('fieldBucket');coauthorIds.value=list('coauthorIds')
  for(const [key] of groups)selected.value[key]=list(key)
  busy.value=true;error.value='';filterError.value=''
  try{
    const found=await api<SearchPage>('/search/achievements'+queryPage(Number(value('page')||1)).slice('/search'.length),{signal:ctl.signal})
    if(ctl.signal.aborted)return
    for(const [key,,facet] of groups)for(const entry of found.facets?.[facet]??[])labels.value[`${key}:${entry.key}`]=entry.label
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
      const data=await api<{suggestions:typeof suggestions.value}>('/search/suggest'+qs({q:term.trim().slice(0,100),limit:6}),{signal:ctl.signal})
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
  <div class="wrap">
    <div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / Public portal</div>
    <h1>Search academic records</h1>
    <form class="search" @submit.prevent="submit" @keydown.esc="showSuggestions=false">
      <input v-model="keyword" type="search" aria-label="Search keywords" maxlength="200" :placeholder="full?'Title, abstract, author, keyword or DOI':'Title, author or keyword'" @focus="showSuggestions=true" @input="showSuggestions=true">
      <button class="primary">Search</button>
    </form>
    <ul v-if="suggestions.length" class="suggestions" aria-label="Search suggestions">
      <li v-for="s in suggestions" :key="`${s.kind}:${s.resourceId}:${s.text}`"><button type="button" @click="useSuggestion(s)">
        <span class="tag">{{s.kind==='AUTHOR'?'Author':'Title'}}</span>{{s.text}}</button></li>
    </ul>
    <div class="grid">
      <aside class="filter" aria-label="Search filters">
        <div class="between"><h2>Filters</h2><RouterLink to="/search">Clear all</RouterLink></div>
        <form @submit.prevent="submit">
          <fieldset class="facet-group"><legend>Year range</legend><div class="year-range">
            <label for="year-from">From <input id="year-from" v-model="yearFrom" type="number" min="1000" max="2100"></label>
            <label for="year-to">To <input id="year-to" v-model="yearTo" type="number" min="1000" max="2100"></label>
          </div></fieldset>
          <label for="author-name">{{full?'Author name':'Author name contains'}}</label><input id="author-name" v-model="authorName" type="text" maxlength="100">
          <button class="pad-top">Apply filters</button>
        </form>
        <p v-if="filterError" class="errorbox" role="alert">{{filterError}}</p>
        <template v-if="!full||demo"><label for="search-data-scope">Data scope</label><select id="search-data-scope" v-model="dataScope" @change="submit">
          <option value="ALL">{{demo?'Full paper archive':'All public records'}}</option><option v-if="!demo" value="REAL">Real metadata</option><option value="SIMULATED">{{demo?"Demo records":"Simulated records"}}</option></select></template>
        <fieldset v-for="[key,title,facet] in visibleGroups" :key="key" class="facet-group" :data-facet="key">
          <legend>{{title}}</legend>
          <input v-if="key==='authorIds'" v-model="authorLookup" type="search" aria-label="Find researcher" placeholder="Find a researcher">
          <input v-if="key==='institutionIds'" v-model="institutionLookup" type="search" aria-label="Find institution" placeholder="Find an institution">
          <div class="facet-options">
            <label v-for="entry in options(key,facet)" :key="entry.key" class="facet-option">
              <input type="checkbox" :checked="selected[key].includes(entry.key)" @change="choose(key,entry.key,entry.label)">
              {{key==='types'?typeLabel(entry.key):key==='sources'?sourceLabel(entry.label):entry.label}} <span v-if="entry.count!=null">{{entry.count.toLocaleString('en-US')}}</span>
            </label>
            <p v-if="!options(key,facet).length" class="small muted">No matching options.</p>
          </div>
        </fieldset>
      </aside>
      <section class="results" :aria-busy="busy">
        <div class="between"><div><strong aria-live="polite">{{page ? `${page.total.toLocaleString('en-US')} matching records` : 'Search results'}}</strong>
          <span v-if="page?.dataUpdatedAt" class="small muted"> · Index updated {{page.dataUpdatedAt}}</span></div>
          <div class="row"><label for="record-sort">Sort</label><select id="record-sort" v-model="sort" @change="submit">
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
        <p v-if="busy" class="load" role="status">Loading records…</p>
        <p v-if="error" class="errorbox" role="alert">{{error}} <button type="button" @click="revision++">Retry</button></p>
        <template v-if="page&&!error">
          <p v-if="!page.list.length&&!busy" class="empty">No matching records. Try a shorter query or clear a filter.</p>
          <article v-for="r in page.list" :key="r.achievementId" class="result">
            <div class="between"><h3><RouterLink :to="{name:'record',params:{id:r.achievementId},query:{from:route.fullPath}}">{{r.title}}</RouterLink></h3>
              <div><span v-if="r.isSimulated" class="tag orange">Simulated</span><span class="tag">{{typeLabel(r.type)}}</span></div></div>
            <div class="author-links small"><template v-for="(author,i) in (full?r.authors?.slice(0,12):r.authors)" :key="i">
              <RouterLink v-if="author.scholarId" :to="`/scholar/${encodeURIComponent(author.scholarId)}`">{{author.name}}</RouterLink>
              <span v-else>{{author.name}}</span></template><span v-if="full&&(r.authors?.length??0)>12">+{{(r.authors?.length??0)-12}} more</span></div>
            <p class="small muted">{{r.year??'—'}}<template v-if="!full||r.institutions?.length"> · {{referenceNames(r.institutions)}}</template> · {{sourceLabel(r.source?.name??'Source unavailable')}}<span v-if="full&&r.citationCount!=null"> · {{r.citationCount.toLocaleString('en-US')}} citations</span></p>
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
