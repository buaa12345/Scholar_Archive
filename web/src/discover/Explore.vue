<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {qs,referenceName,referenceNames} from '../api'
import {clean,fmt,mapLink,papers,sameTopic,searchLink,text,timeline,titleTerms,topicOK,useQuery} from './data'
import YearPlot from './YearPlot.vue'

const props=defineProps<{paired:boolean}>()
const router=useRouter(),route=useRoute()
const first=ref(''),second=ref(''),validation=ref(''),year=ref(0)
const a=computed(()=>text(route.query.q)),b=computed(()=>props.paired?text(route.query.with):'')
const q=computed(()=>clean(a.value+' '+b.value))
const examples=[['Machine learning','Agriculture'],['Computer vision','Archaeology'],['Knowledge','Graphs']]
function issue(left:string,right:string){
  if(props.paired&&(!topicOK(left)||!topicOK(right)))return 'Enter two topics with letters or numbers, up to 90 characters each.'
  if(props.paired&&sameTopic(left,right))return 'Choose two different topics.'
  if(!props.paired&&left&&(!/[\p{L}\p{N}]/u.test(left)||left.length>200))return 'Enter a topic with letters or numbers, up to 200 characters.'
  return ''
}
const valid=computed(()=>!issue(a.value,b.value))
watch(()=>route.fullPath,()=>{
  first.value=a.value;second.value=b.value;year.value=0
  validation.value=q.value&&(!props.paired||b.value)?issue(a.value,b.value):''
},{immediate:true})
function submit(left=first.value,right=second.value){
  validation.value=issue(clean(left),clean(right))
  if(validation.value)return
  first.value=clean(left);second.value=clean(right)
  router.push(route.path+qs({q:first.value,with:props.paired?second.value:''}))
}
const {data:history,busy,error,retry}=useQuery(()=>valid.value?'topic '+q.value:'',signal=>timeline(q.value,signal))
const years=computed(()=>history.value?.byYear??[])
watch(history,h=>{
  const values=h?.byYear??[]
  const from=Number(route.query.year)
  year.value=values.some(x=>x.year===from)?from:props.paired||from===0?0:
    values.reduce((best,x)=>x.count>=best.count?x:best,{year:0,count:0}).year
})
const hidden=computed(()=>history.value?(history.value.sample??history.value.total)-years.value.reduce((s,x)=>s+x.count,0):0)
const period=computed(()=>year.value||undefined)
const emptyYear=computed(()=>year.value&&!years.value.some(x=>x.year===year.value&&x.count>0))
const {data:page,busy:loading,error:paperError,retry:retryPapers}=useQuery(
  ()=>history.value?.total&&!emptyYear.value?q.value+'|'+year.value:'',
  signal=>papers(q.value,signal,{yearFrom:period.value,yearTo:period.value,sort:props.paired?'relevance':'citations_desc'}),220)
const terms=computed(()=>titleTerms(page.value?.list??[],q.value))
const fields=computed(()=>{
  const counts=new Map<string,number>()
  for(const r of page.value?.list??[])for(const f of r.fields??[]){
    const name=referenceName(f)
    counts.set(name,(counts.get(name)??0)+1)
  }
  return [...counts].sort((a,b)=>b[1]-a[1]).slice(0,4)
})
</script>
<template>
  <form class="study-form" @submit.prevent="submit()">
    <label>{{paired?'First topic':'Research topic'}}
      <input type="search" v-model="first" :maxlength="paired?90:200" :placeholder="paired?'e.g. Machine learning':'All papers or enter a topic'" :required="paired">
    </label>
    <template v-if="paired">
      <span class="join-topics" aria-hidden="true">∩</span>
      <label>Second topic<input type="search" v-model="second" maxlength="90" placeholder="e.g. Agriculture" required></label>
    </template>
    <button class="primary">{{paired?'Find intersections':'View timeline'}}</button>
  </form>
  <p v-if="validation" role="alert" class="errorbox">{{validation}}</p>
  <div v-if="paired" class="ideas"><span>Try a pair</span>
    <button v-for="pair in examples" :key="pair[0]" @click="submit(pair[0],pair[1])">{{pair.join(' × ')}}</button>
  </div>
  <p v-if="busy" class="load" role="status">Reading publication history…</p>
  <p v-else-if="error" class="errorbox" role="alert">{{error}} <button @click="retry">Retry</button></p>
  <div v-else-if="paired&&!history" class="study-intro">
    <svg viewBox="0 0 250 142" aria-hidden="true"><circle cx="91" cy="71" r="63" fill="#14656216" stroke="#146562"/>
      <circle cx="159" cy="71" r="63" fill="#89243418" stroke="#892434"/>
      <path d="M125 18a63 63 0 0 1 0 106 63 63 0 0 1 0-106" fill="#892434"/>
      <g text-anchor="middle" font-family="Georgia" font-size="22"><text x="64" y="78">A</text><text x="185" y="78">B</text><text x="125" y="78" fill="white">∩</text></g>
    </svg>
    <div><h2>Where do two fields meet?</h2><p>Search for papers that match terms from both topics. Follow the timeline, inspect recurring title terms, then open a paper to explore its neighbors.</p></div>
  </div>
  <template v-if="history">
    <div class="study-summary">
      <h2>{{paired?a+' × '+b:a||'All papers'}}</h2>
      <strong>{{fmt(history.total)}} {{history.total===1?'paper':'papers'}}</strong>
      <span v-if="history.asOf" class="small muted">Index date {{history.asOf.slice(0,10)}}</span>
    </div>
    <p v-if="history.sample" class="notice">The chart covers the first {{history.sample}} matches in this catalog. The total above includes all results.</p>
    <p v-if="!history.total" class="empty">No matching papers. Try a shorter topic or a different spelling.</p>
    <template v-else>
      <div class="history-grid">
        <div>
          <YearPlot v-if="years.length" :years="years" :selected="year" @pick="year=$event"/>
          <p v-else class="empty">Publication years are unavailable.</p>
          <p class="small muted method">{{hidden>0?fmt(hidden)+' outside the dated range. ':''}}Counts use publication years. Citation totals reflect the current index.
            <button v-if="year" class="text-action" @click="year=0">Show all years</button>
          </p>
        </div>
        <aside class="study-note">
          <h2>Title terms</h2>
          <p class="small muted" v-if="page">From the {{page.list.length}} {{page.list.length===1?'paper':'papers'}} shown {{year?'for '+year:'across all years'}}.</p>
          <p v-if="loading" role="status">Finding papers…</p>
          <div v-else-if="terms.length" class="term-list">
            <RouterLink v-for="[term,n] of terms" :key="term" :to="searchLink(clean(q+' '+term).slice(0,200),period)">{{term}} <b>{{n}}</b></RouterLink>
          </div>
          <p v-else class="small muted">No additional title terms for this selection.</p>
          <template v-if="fields.length"><h3>Fields in this selection</h3>
            <div v-for="[name,n] in fields" :key="name" class="field-total">{{name}}<b>{{n}}</b></div>
          </template>
          <RouterLink v-if="paired" :to="{path:'/discover/gaps',query:{q:a,topics:b}}">Check research gaps →</RouterLink>
          <RouterLink v-else :to="{path:'/discover/intersections',query:{q:a.slice(0,90)}}">Connect another topic →</RouterLink>
        </aside>
      </div>
      <p v-if="paperError" class="errorbox" role="alert">{{paperError}} <button @click="retryPapers">Retry</button></p>
      <p v-if="emptyYear" class="empty">No papers {{history.sample?'in this sample ':''}}for {{year}}. Choose another year.</p>
      <section v-if="page" class="study-papers" aria-label="Selected papers">
        <div class="chart-top">
          <h2>{{paired?'Matching papers':'Most cited papers'}}{{year?' · '+year:''}}</h2>
          <RouterLink :to="searchLink(q,period)">View {{fmt(page.total)}} {{page.total===1?'result':'results'}} →</RouterLink>
        </div>
        <article v-for="row in page.list" :key="row.achievementId" class="result">
          <div class="record-line"><span>{{row.year||'Undated'}}</span>
            <span v-if="row.citationCount!=null">{{fmt(row.citationCount)}} {{row.citationCount===1?'citation':'citations'}}</span>
            <span v-if="row.isSimulated" class="simulated">Simulated</span>
            <RouterLink class="galaxy-link" :to="mapLink(row)">Explore in Galaxy →</RouterLink>
          </div>
          <h3><RouterLink :to="{name:'record',params:{id:row.achievementId},query:{from:route.path+qs({q:a,with:b,year})}}">{{row.title}}</RouterLink></h3>
          <div class="small muted">{{row.authors?.slice(0,6).map(p=>p.name).join(', ')||referenceNames(row.fields)}}</div>
        </article>
      </section>
    </template>
  </template>
</template>
