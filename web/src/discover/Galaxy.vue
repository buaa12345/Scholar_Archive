<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {indexedFields,explanations} from './atlasModel'
import {referenceName,type RecordItem} from '../api'
import {clean,fmt,mapLink,neighborhood,papers,text,useQuery} from './data'
const route=useRoute(),router=useRouter()
const id=computed(()=>text(route.query.id))
const term=ref(''),selection=ref(''),cutoff=ref(2100)
const labels=explanations
const palette=['#64c9ff','#ffbd76','#61e5c2','#fe99c4','#bb9eff','#e5db83']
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
  return i>=0&&i<palette.length?palette[i]:'#cfdeea'
}
const reasons=computed(()=>graph.value?.explanations?.find(x=>x.achievementId===selected.value?.achievementId)
  ?.reasons.map(x=>labels[x]).filter(Boolean).join(' · '))
const citations=(r:RecordItem)=>r.citationCount??(typeof r.paper?.citationCount==='number'?r.paper.citationCount:null)
const citationLabel=(r:RecordItem)=>{
  const count=citations(r)
  return count==null?'Citations unavailable':fmt(count)+(count===1?' citation':' citations')
}
// Reuse the index-driven layout and edges. Filtering preserves every paper's position.
const network=computed(()=>graph.value?indexedFields([],graph.value):[])
const rings=computed(()=>network.value.map(f=>({
  ...f,x:330+(f.x-720)*.45,y:215+(f.y-350)*.45,radius:f.radius*.45,
})))
const nodes=computed(()=>rows.value.map(r=>{
  const ring=rings.value.find(f=>f.stars.some(s=>s.key===r.achievementId))!
  const star=ring.stars.find(s=>s.key===r.achievementId)!
  const dot=4+Math.min(13,star.size*1.6)
  return {r,star,x:ring.x+star.x*ring.radius,y:ring.y+star.y*ring.radius,dot:dot+(r===graph.value?.center?6:0)}
}))
const segments=computed(()=>nodes.value.flatMap(a=>a.star.links.flatMap(link=>{
  const b=nodes.value.find(n=>n.star===link.other)
  return b&&a.star.id<b.star.id?[{a,b,reason:link.reason}]:[]
})))
const isCenter=computed(()=>selected.value?.achievementId===graph.value?.center.achievementId)
</script>
<template>
  <RouterLink class="atlas-entry" :to="{path:'/discover/galaxy',query:{view:'atlas',id:id||undefined,sample:route.query.sample}}">
    <span>Field atlas</span> Explore indexed records and cross-field links →
  </RouterLink>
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
        <defs>
          <radialGradient id="node-halo">
            <stop stop-color="white" stop-opacity=".65"/>
            <stop offset=".28" stop-color="currentColor" stop-opacity=".28"/>
            <stop offset="1" stop-color="currentColor" stop-opacity="0"/>
          </radialGradient>
        </defs>
        <circle v-for="(ring,i) in rings" :key="i" :cx="ring.x" :cy="ring.y" :r="ring.radius"
          fill="none" :stroke="palette[fields.indexOf(ring.name)]||'#cfdeea'" opacity=".6" stroke-dasharray="4 5"/>
        <line v-for="{a,b,reason} in segments" :key="a.star.id+'-'+b.star.id" :x1="a.x" :y1="a.y" :x2="b.x" :y2="b.y"
          :stroke="a.star.area===b.star.area?'#75b6f6':'#61e5c2'" :opacity="selected===a.r||selected===b.r?1:.3">
          <title>{{reason}}</title>
        </line>
        <g v-for="(n,i) in nodes" :key="n.r.achievementId" :transform="'translate('+n.x+' '+n.y+')'"
           role="button" tabindex="0" :aria-pressed="selected===n.r" :aria-label="n.r.title"
           @click="selection=n.r.achievementId" @keydown.enter.prevent="selection=n.r.achievementId" @keydown.space.prevent="selection=n.r.achievementId">
          <title>{{n.r.title}} · {{n.r.year||'Undated'}}</title>
          <g :style="{color:color(n.r)}" pointer-events="none">
            <circle :r="n.dot*5" fill="url(#node-halo)"/>
            <circle class="selection-ring" :r="n.dot+8" fill="none" stroke="currentColor" stroke-width="2"/>
            <circle :r="n.dot" fill="currentColor" stroke="#f5fbff" stroke-width="1.2"/>
            <circle :r="n.dot*.46" fill="white"/>
          </g>
          <circle :r="Math.max(n.dot+8,16)" fill="transparent"/>
          <text v-if="!i||nodes.length<=8" text-anchor="middle" :y="n.dot+26">{{i?n.r.year||'Undated':'Center'}}</text>
        </g>
      </svg>
      <div class="map-legend"><span v-for="(f,i) in fields.slice(0,6)" :key="f"><i :style="{background:palette[i]}"></i>{{f}}</span>
        <span v-if="fields.length>6"><i style="background:#cfdeea"></i>Other fields</span>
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
        <p class="small muted">{{selected.year||'Undated'}} · {{citationLabel(selected)}}{{selected.isSimulated?' · Simulated':''}}</p>
        <p>{{field(selected)}}</p>
        <p v-if="!isCenter&&reasons" class="small">{{reasons}}</p>
      </div>
      <RouterLink v-if="!isCenter" class="action-link recenter" :to="mapLink(selected)">Make center paper</RouterLink>
      <RouterLink :to="{name:'record',params:{id:selected.achievementId},query:{from:route.fullPath}}">View paper →</RouterLink>
      <p v-if="!graph.items.length" class="small muted">No related papers were found. Try another starting paper.</p>
    </aside>
  </section>
  <p v-if="graph" class="small muted method">Lines show similarities in content or metadata. The map samples related papers. The center is enlarged. Other stars scale with reported citations and connections. Colors and dashed circles group the first listed fields. The year filter keeps the center paper fixed. Undated neighbors appear at the latest year.</p>
</template>
