<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {referenceName,type RecordItem} from '../api'
import {clean,fmt,mapLink,neighborhood,papers,text,useQuery} from './data'
const route=useRoute(),router=useRouter()
const id=computed(()=>text(route.query.id))
const term=ref(''),selection=ref(''),cutoff=ref(2100)
const labels:Record<string,string>={CONTENT_SIMILARITY:'Similar content',SHARED_CONTRIBUTORS:'Shared contributors',SHARED_FIELDS:'Shared fields'}
const palette=['#126760','#963346','#a06b25','#4c6197','#774e86','#59733c']
const field=(r:RecordItem)=>r.fields?.[0]?.name?referenceName(r.fields[0]):'Unclassified'
const {data:choices,busy:looking,error:lookupError,retry:findAgain}=useQuery(
  ()=>text(route.query.q),signal=>papers(text(route.query.q),signal,{pageSize:8}))
const {data:graph,busy,error,retry}=useQuery(
  ()=>text(route.query.q)?'':id.value+'|'+text(route.query.sample),
  async signal=>{
    const sample=route.query.sample==='1'
    if(id.value){
      if(!/^[A-Za-z0-9_.:-]{1,256}$/.test(id.value)||['.','..'].includes(id.value))throw Error('Invalid paper identifier.')
      return neighborhood(id.value,signal,sample)
    }
    const seed=(await papers('',signal,{sort:'citations_desc',pageSize:1})).list[0]
    if(!seed)throw Error('No published papers are available yet.')
    return neighborhood(seed.achievementId,signal,!!seed.isSimulated)
  })
watch(()=>route.fullPath,()=>{term.value=text(route.query.q)},{immediate:true})
function find(){
  if(clean(term.value))router.push({path:'/discover/galaxy',query:{q:clean(term.value)}})
}
const years=computed(()=>[...new Set(graph.value?.items.flatMap(r=>r.year?[r.year]:[])??[])].sort((a,b)=>a-b))
const first=computed(()=>years.value[0]??0),last=computed(()=>years.value.at(-1)??0)
watch(graph,g=>{selection.value=g?.center.achievementId??'';cutoff.value=last.value})
const visible=computed(()=>graph.value?.items.filter(row=>row.year?row.year<=cutoff.value:cutoff.value===last.value)??[])
const rows=computed(()=>graph.value?[graph.value.center,...visible.value]:[])
const selected=computed(()=>rows.value.find(r=>r.achievementId===selection.value)??graph.value?.center)
const fields=computed(()=>[...new Set([...(graph.value?[graph.value.center,...graph.value.items]:[])].map(field))])
function color(r:RecordItem){
  const i=fields.value.indexOf(field(r))
  return i>=0&&i<palette.length?palette[i]:'#72797d'
}
const reasons=computed(()=>graph.value?.explanations?.find(x=>x.achievementId===selected.value?.achievementId)
  ?.reasons.map(x=>labels[x]).filter(Boolean).join(' · '))
const radius=(r:RecordItem)=>5+Math.min(8,Math.log10(1+Math.max(0,r.citationCount??0))*2)
const nodes=computed(()=>{
  if(!graph.value)return []
  const all=graph.value.items
  const placed=all.map((r,i)=>{
    const ring=i<8?0:i<24?1:2
    const start=[0,8,24][ring]
    const angle=(i-start)/Math.min(all.length-start,[8,16,26][ring])*Math.PI*2-1.3+ring*.22
    const scale=all.length<=8?0.68:[.37,.67,.98][ring]
    return {r,x:330+Math.cos(angle)*scale*282,y:215+Math.sin(angle)*scale*181}
  })
  return [{r:graph.value.center,x:330,y:215},...placed.filter(n=>visible.value.includes(n.r))]
})
const isCenter=computed(()=>selected.value?.achievementId===graph.value?.center.achievementId)
</script>
<template>
  <form class="study-form" @submit.prevent="find">
    <label>Find a starting paper<input type="search" v-model="term" placeholder="Search by title, topic or DOI" maxlength="200" required></label>
    <button class="primary">Find papers</button>
  </form>
  <p v-if="busy||looking" class="load" role="status">Looking up papers…</p>
  <p v-if="error||lookupError" class="errorbox" role="alert">{{error||lookupError}}
    <button @click="lookupError?findAgain():retry()">Retry</button> <RouterLink to="/discover/galaxy">Reset map</RouterLink></p>
  <template v-if="choices">
    <p v-if="!choices.list.length" class="empty">No matching papers. Try a shorter query.</p>
    <article class="result" v-for="row in choices.list" :key="row.achievementId">
      <span class="small muted">{{row.year||'Undated'}} · {{field(row)}}{{row.isSimulated?' · Simulated':''}}</span>
      <h3><RouterLink :to="mapLink(row)">{{row.title}}</RouterLink></h3>
    </article>
  </template>
  <section v-if="graph&&selected" class="galaxy-grid" aria-label="Related papers">
    <div class="chart-box constellation">
      <div class="chart-top"><h2>Paper neighborhood</h2><span class="small muted">{{visible.length}} related {{visible.length===1?'paper':'papers'}}</span></div>
      <svg viewBox="0 0 660 430" role="group" aria-label="Paper similarity map">
        <ellipse v-for="n in [.37,.67,.98]" :key="n" cx="330" cy="215" :rx="282*n" :ry="181*n" fill="none" stroke="#d5d8cc" stroke-dasharray="3 5"/>
        <line v-for="n in nodes.slice(1)" :key="'line'+n.r.achievementId" x1="330" y1="215" :x2="n.x" :y2="n.y"
          :stroke="selected===n.r?color(n.r):'#c0ccc6'" :stroke-width="selected===n.r?2:1"/>
        <g v-for="(n,i) in nodes" :key="n.r.achievementId" :transform="'translate('+n.x+' '+n.y+')'"
           role="button" tabindex="0" :aria-pressed="selected===n.r" :aria-label="n.r.title"
           @click="selection=n.r.achievementId" @keydown.enter.prevent="selection=n.r.achievementId" @keydown.space.prevent="selection=n.r.achievementId">
          <title>{{n.r.title}} · {{n.r.year||'Undated'}}</title>
          <circle r="18" fill="transparent"/>
          <circle class="selection-ring" :r="radius(n.r)+6" fill="none" :stroke="color(n.r)" stroke-width="2"/>
          <circle :r="radius(n.r)" :fill="color(n.r)" stroke="white" stroke-width="1.5"/>
          <circle v-if="!i" :r="radius(n.r)+3" fill="none" :stroke="color(n.r)" stroke-width="1.4"/>
          <text v-if="!i||nodes.length<=9" text-anchor="middle" :y="radius(n.r)+23">{{i?n.r.year||'Undated':'Center'}}</text>
        </g>
      </svg>
      <div class="map-legend"><span v-for="(f,i) in fields.slice(0,6)" :key="f"><i :style="{background:palette[i]}"></i>{{f}}</span>
        <span v-if="fields.length>6"><i style="background:#72797d"></i>Other fields</span>
      </div>
      <label class="year-cut" v-if="first<last">Related papers through {{cutoff}}
        <input type="range" :min="first" :max="last" v-model.number="cutoff" aria-label="Related papers through year">
      </label>
    </div>
    <aside class="study-note map-notes">
      <label>Inspect a paper
        <select aria-label="Inspect a paper" :value="selected.achievementId" @change="selection=($event.target as HTMLSelectElement).value">
          <option v-for="(item,i) in rows" :key="item.achievementId" :value="item.achievementId">{{i+1}} · {{item.title}}</option>
        </select>
      </label>
      <div aria-live="polite">
        <p class="kicker">{{isCenter?'Center paper':'Selected paper'}}</p>
        <h2>{{selected.title}}</h2>
        <p class="small muted">{{selected.year||'Undated'}} · {{selected.citationCount!=null?fmt(selected.citationCount)+(selected.citationCount===1?' citation':' citations'):'Citations unavailable'}}{{selected.isSimulated?' · Simulated':''}}</p>
        <p>{{field(selected)}}</p>
        <p v-if="!isCenter&&reasons" class="small">{{reasons}}</p>
      </div>
      <RouterLink v-if="!isCenter" class="action-link recenter" :to="mapLink(selected)">Make center paper</RouterLink>
      <RouterLink :to="{name:'record',params:{id:selected.achievementId},query:{from:route.fullPath}}">View paper →</RouterLink>
      <p v-if="!graph.items.length" class="small muted">No related papers were found. Try another starting paper.</p>
    </aside>
  </section>
  <p v-if="graph" class="small muted method">Lines show similarities in content or metadata. The map samples related papers. Node size reflects current citations where available. Colors indicate the first listed field. The year filter keeps the center paper fixed. Undated neighbors appear at the latest year.</p>
</template>
