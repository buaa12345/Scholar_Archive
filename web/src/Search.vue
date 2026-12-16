<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter,RouterLink} from 'vue-router'
import {api,qs,reference,referenceNames} from './api'
import type {RecordItem,SearchPage} from './api'
const route=useRoute(),router=useRouter()
const keyword=ref(''),type=ref(''),sort=ref('relevance')
const page=ref<SearchPage|null>(null),record=ref<RecordItem|null>(null),stats=ref<Record<string,number>|null>(null),related=ref<RecordItem[]>([])
const status=ref(''),busy=ref(false)
const titles={PAPER:'Paper',PATENT:'Patent',PROJECT:'Research project',AWARD:'Award'} as Record<string,string>
const title=computed(()=>route.path==='/stats'?'Research Statistics':record.value?.title??'Search')
function queryPage(p=1){return '/search'+qs({q:keyword.value,types:type.value,sort:sort.value,page:p,pageSize:10})}
async function submit(){await router.push(queryPage())}
watch(()=>route.fullPath,async(_url,_prev,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort());const options={signal:ctl.signal}
  busy.value=true;status.value='';record.value=null;stats.value=null;page.value=null;related.value=[]
  try{
    if(route.path==='/stats'){const data=await api<Record<string,number>>('/stats/overview',options);if(!ctl.signal.aborted)stats.value=data}
    else if(route.params.id){
      const id=encodeURIComponent(String(route.params.id))
      const [found,rec]=await Promise.all([api<RecordItem>('/achievements/'+id,options),api<{items:RecordItem[]}>('/achievements/'+id+'/related',options)])
      if(!ctl.signal.aborted){record.value=found;related.value=rec.items}
    }else{
      keyword.value=String(route.query.q??'');type.value=String(route.query.types??'');sort.value=String(route.query.sort??'relevance')
      const data=await api<SearchPage>('/search/achievements'+qs({q:keyword.value,types:type.value,sort:sort.value,page:route.query.page??1,pageSize:10}),options)
      if(!ctl.signal.aborted)page.value=data
    }
  }catch(e){if(!ctl.signal.aborted)status.value=e instanceof Error?e.message:'Unable to load.'}
  finally{if(!ctl.signal.aborted)busy.value=false}
},{immediate:true})
const counts=[['achievementCount','Published records'],['scholarCount','Researchers'],['institutionCount','Institutions'],['paperCitationCount','Paper citations']]
function safe(u?:string|null){try{if(!u)return null;const r=new URL(u);return r.protocol==='https:'?r.href:null}catch{return null}}
</script>
<template>
<div class="wrap">
  <div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / Public portal</div>
  <h1>{{title}}</h1>
  <p v-if="status" class="errorbox" role="alert">{{status}}</p>
  <p v-if="busy" class="load" role="status">Loading…</p>
  <section v-if="stats">
    <div class="stats"><div v-for="[key,label] in counts" :key="key" class="stat"><strong>{{stats[key]??0}}</strong><span>{{label}}</span></div></div>
    <a :href="reference('/stats')">Open detailed fields, institutions and co-authorship statistics</a>
  </section>
  <div v-if="record" class="rightgrid section-gap">
    <article><p class="tag">{{titles[record.type]??record.type}}</p>
      <p class="author-links"><span v-for="(a,i) in record.authors" :key="i">
        <RouterLink v-if="a.scholarId" :to="'/scholar/'+encodeURIComponent(a.scholarId)">{{a.name}}</RouterLink><span v-else>{{a.name}}</span>{{i+1!==(record.authors?.length??0)?', ':''}}
      </span></p>
      <p class="small muted">{{referenceNames(record.institutions)}} · {{record.year??'—'}}</p>
      <div class="abstract"><h2>Abstract</h2><p>{{record.abstractText||'No abstract available.'}}</p></div>
      <p class="row"><a :href="reference('/record/'+encodeURIComponent(record.achievementId))">Open full metadata and citation options</a>
        <a :href="reference('/change/new?achievementId='+encodeURIComponent(record.achievementId))">Suggest a correction</a></p>
    </article><aside><section class="card"><h2>Source and dates</h2><p>{{record.source?.name}}</p><p>{{record.updatedAt}}</p>
      <a v-if="safe(record.source?.recordUrl)" :href="safe(record.source?.recordUrl)??undefined" rel="noopener noreferrer" target="_blank">View source record</a>
    </section><section class="card"><h2>Related records</h2><ul class="rowlist"><li v-for="r in related" :key="r.achievementId">
      <RouterLink :to="'/record/'+encodeURIComponent(r.achievementId)">{{r.title}}</RouterLink></li></ul></section></aside>
  </div>
  <template v-if="route.path==='/search'">
    <p class="small muted">Find academic records by title, author or record type.</p>
    <form class="search" @submit.prevent="submit"><input aria-label="Search keywords" v-model="keyword" type="search" maxlength="200" placeholder="e.g. Knowledge graphs"><button>Search</button></form>
    <div class="grid"><aside class="filter"><h2>Filters</h2>
      <label for="record-type">Record type</label><select id="record-type" v-model="type" @change="submit"><option value="">All types</option>
        <option v-for="(label,key) in titles" :key="key" :value="key">{{label}}</option></select>
      <label for="record-sort">Sort</label><select id="record-sort" v-model="sort" @change="submit">
        <option value="relevance">Relevance</option><option value="year_desc">Newest year</option><option value="citations_desc">Citations</option><option value="updated_desc">Last updated</option>
      </select><p><a :href="reference('/search')">Open all search filters</a></p>
    </aside>
    <section class="results" v-if="page"><div class="between"><strong aria-live="polite">{{page.total}} matching records</strong></div>
      <p v-if="!page.list.length" class="empty">No matching records.</p>
      <article class="result" v-for="r in page.list" :key="r.achievementId">
        <div class="between"><h3><RouterLink :to="'/record/'+encodeURIComponent(r.achievementId)">{{r.title}}</RouterLink></h3><span class="tag">{{titles[r.type]??r.type}}</span></div>
        <p>{{r.authors?.map(a=>a.name).join(', ')}}</p><p class="small muted">{{r.year??'—'}} · {{referenceNames(r.institutions)}}</p>
      </article>
      <div class="pager"><span>Page {{page.page}} of {{Math.max(1,Math.ceil(page.total/page.pageSize))}}</span><div class="row">
        <RouterLink v-if="page.page>1" class="pager-link" :to="queryPage(page.page-1)">Previous</RouterLink>
        <RouterLink v-if="page.page*page.pageSize<page.total" class="pager-link" :to="queryPage(page.page+1)">Next</RouterLink>
      </div></div>
    </section></div>
  </template>
</div>
</template>
