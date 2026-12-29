<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {qs} from '../api'
import {clean,fmt,full,papers,sameTopic,text,timeline,titleTerms,topicOK,useQuery} from './data'

const route=useRoute(),router=useRouter()
const latest=new Date().getFullYear()-1
const anchor=ref(''),targets=ref(''),end=ref(latest),problem=ref('')
const base=computed(()=>text(route.query.q))
const topics=computed(()=>text(route.query.topics).split(',').map(clean).filter(Boolean))
const last=computed(()=>Number(route.query.end||latest))
const previous=computed(()=>(last.value-5)+'–'+(last.value-3))
const recent=computed(()=>(last.value-2)+'–'+last.value)
const seed=ref('')
watch(anchor,()=>{seed.value=''})
const suggested=useQuery(()=>seed.value,signal=>papers(seed.value,signal))
const suggestions=computed(()=>titleTerms(suggested.data.value?.list??[],seed.value).filter(([term])=>topicOK(term)))
function suggest(){
  if(!topicOK(clean(anchor.value))){problem.value='Enter a main topic to find suggestions.';return}
  problem.value=''
  seed.value=clean(anchor.value)
}
function add(term:string){
  const list=targets.value.split(',').map(clean).filter(Boolean)
  if(list.some(t=>sameTopic(term,t)))return
  if(list.length>=4){problem.value='Remove a topic before adding a fifth.';return}
  problem.value=''
  targets.value=[...list,term].join(', ')
}
function validate(a:string,list:string[],year:number){
  if(!topicOK(a)||list.length<1||list.length>4||!list.every(topicOK))return 'Enter one main topic and one to four comparison topics, up to 90 characters each.'
  const normalized=[a,...list].map(s=>clean(s).toLowerCase())
  if(new Set(normalized).size!==normalized.length)return 'Use a different term for each topic.'
  if(!Number.isInteger(year)||year<1005||year>latest)return 'Choose a final year between 1005 and '+latest+'.'
  return ''
}
watch(()=>route.fullPath,()=>{
  anchor.value=base.value;targets.value=topics.value.join(', ');end.value=last.value
  problem.value=base.value&&topics.value.length?validate(base.value,topics.value,last.value):''
},{immediate:true})
function run(){
  const a=clean(anchor.value),list=targets.value.split(',').map(clean).filter(Boolean)
  problem.value=validate(a,list,end.value)
  if(!problem.value)router.push('/discover/gaps'+qs({q:a,topics:list.join(', '),end:end.value}))
}
function example(){
  anchor.value='Machine learning';targets.value='Healthcare, Agriculture, Archaeology';end.value=latest;run()
}
async function windows(q:string,year:number,signal:AbortSignal){
  if(full){
    const t=await timeline(q,signal)
    const sum=(y:number)=>t.byYear.reduce((n,x)=>n+(x.year>=y-2&&x.year<=y?x.count:0),0)
    return {before:sum(year-3),now:sum(year),version:t.dataVersion}
  }
  const count=async(y:number)=>(await papers(q,signal,{yearFrom:y-2,yearTo:y,pageSize:1})).total
  return {before:await count(year-3),now:await count(year),version:undefined}
}
const percentage=(v:number|null)=>v===null?'—':v>0&&v<0.0001?'<0.01%':(v*100).toFixed(2)+'%'
function change(before:number,now:number){
  const delta=now-before
  if(!delta)return 'Unchanged paper count'
  const ratio=Math.abs(delta)/before
  const rate=ratio<0.001?'<0.1%':new Intl.NumberFormat('en-US',{style:'percent',maximumFractionDigits:1}).format(ratio)
  return fmt(Math.abs(delta))+(delta>0?' more':' fewer')+(Math.abs(delta)===1?' paper':' papers')+' · '+rate+(delta>0?' growth':' decline')
}
const {data,busy,error,retry}=useQuery(
  ()=>validate(base.value,topics.value,last.value)?'':route.fullPath,
  async signal=>{
    const a=base.value,list=topics.value,year=last.value
    const totals=await windows(a,year,signal)
    async function compare(term:string){
      const pair=await windows(a+' '+term,year,signal)
      if(pair.version!==totals.version||pair.now>totals.now||pair.before>totals.before)
        throw Error('The index changed during this comparison. Run it again.')
      const share=totals.now?pair.now/totals.now:null
      const prior=totals.before?pair.before/totals.before:null
      const rising=prior!==null&&share!==null&&share>prior&&pair.now>pair.before
      const limited=pair.before<5||pair.now<5
      const lead=!limited&&rising&&share!==null&&share<0.01
      const status=!pair.now&&!pair.before?'No matches':limited?'Limited evidence':
        lead?'Small, growing share':rising?'Growing share':share===prior?'Stable share':
        (share??0)>(prior??0)?'Higher share, fewer or equal papers':'Declining share'
      const growth=limited?null:change(pair.before,pair.now)
      return {...pair,share,prior,term,lead,status,growth}
    }
    const rows=[]
    for(let i=0;i<list.length;i+=2){
      signal.throwIfAborted()
      rows.push(...await Promise.all(list.slice(i,i+2).map(compare)))
    }
    return {totals,rows:rows.sort((x,y)=>Number(y.lead)-Number(x.lead)||x.now-y.now)}
  })
</script>
<template>
  <form class="study-form gap-inputs" @submit.prevent="run">
    <label>Main topic<input v-model="anchor" maxlength="90" placeholder="Machine learning" required></label>
    <label>Comparison topics · separate with commas<input v-model="targets" maxlength="368" placeholder="Healthcare, Agriculture, Archaeology" required></label>
    <label>Last year<input type="number" min="1005" :max="latest" required v-model.number="end"></label>
    <button class="primary">Compare topics</button>
  </form>
  <div class="ideas"><button @click="suggest">Suggest topics</button><button @click="example">Try an example</button><span>Compare up to four topics over six publication years.</span></div>
  <p v-if="suggested.busy.value" role="status">Reading titles…</p>
  <p v-if="suggested.error.value" class="errorbox" role="alert">{{suggested.error.value}} <button @click="suggested.retry">Retry</button></p>
  <div v-if="suggested.data.value" class="ideas topic-ideas">
    <span v-if="suggestions.length">From {{suggested.data.value.list.length}} matching {{suggested.data.value.list.length===1?'title':'titles'}}</span>
    <span v-else>No additional topics found. Enter a comparison topic above.</span>
    <button v-for="[term] in suggestions" :key="term" @click="add(term)">+ {{term}}</button>
  </div>
  <p v-if="problem" class="errorbox" role="alert">{{problem}}</p>
  <p v-if="busy" class="load" role="status">Counting papers in both periods…</p>
  <p v-if="error" class="errorbox" role="alert">{{error}} <button @click="retry">Retry</button></p>
  <section v-if="data" aria-label="Research gap results">
    <div class="study-summary"><h2>{{base}}</h2><span>{{previous}} · {{fmt(data.totals.before)}} papers</span>
      <span>{{recent}} · {{fmt(data.totals.now)}} papers</span></div>
    <p v-if="!data.totals.now||!data.totals.before" class="notice">The main topic has no papers in at least one period. Shares for that period are unavailable.</p>
    <div class="gap-rows">
      <article v-for="item in data.rows" :key="item.term">
        <div><h3>{{item.term}}</h3><span class="signal" :class="{lead:item.lead}">{{item.status}}</span>
          <span v-if="item.growth" class="small muted">{{item.growth}}</span></div>
        <div class="share-lines">
          <div v-for="p in [{label:previous,n:item.before,share:item.prior},{label:recent,n:item.now,share:item.share}]" :key="p.label">
            <span>{{p.label}}</span><b>{{fmt(p.n)}} {{p.n===1?'paper':'papers'}}</b>
            <span class="share-meter"><i :style="{width:(p.share??0)*100+'%'}"></i></span><strong>{{percentage(p.share)}}</strong>
          </div>
        </div>
        <RouterLink :to="{path:'/discover/intersections',query:{q:base,with:item.term}}">Explore all years →</RouterLink>
      </article>
    </div>
  </section>
  <aside class="study-note gap-method">
    <h2>Reading the evidence</h2>
    <p>Each share divides papers matching both topics by all papers matching the main topic in the same three years. Only dated records count.</p>
    <p>We highlight a possible lead when the recent share is below 1%, both count and share increased, and each period has at least five matching papers. Smaller samples are marked as limited evidence.</p>
    <p>Low counts can reflect vocabulary or incomplete coverage. Check synonyms and read the papers before drawing conclusions about a research gap.</p>
  </aside>
</template>
