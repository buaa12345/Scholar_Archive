<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {randomSource} from './atlasModel'
import {referenceName,type RecordItem} from '../api'
import {clean,fmt,mapLink,neighborhood,papers,text,useQuery} from './data'
const route=useRoute(),router=useRouter()
const id=computed(()=>text(route.query.id))
const term=ref(''),selection=ref(''),cutoff=ref(2100)
const labels:Record<string,string>={CONTENT_SIMILARITY:'Similar content',SHARED_CONTRIBUTORS:'Shared contributors',SHARED_FIELDS:'Shared fields'}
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
// Lay out the complete neighborhood once. Changing the year only hides papers.
const rings=computed(()=>{
  const g=graph.value
  if(!g)return []
  const groups=fields.value.slice(0,palette.length+1).map(()=>[] as RecordItem[])
  for(const r of [g.center,...g.items])groups[Math.min(fields.value.indexOf(field(r)),palette.length)].push(r)
  const side=groups.length-1
  const cols=side===1?1:2
  const lines=Math.ceil(side/cols)
  return groups.map((items,i)=>{
    if(!i)return {items,x:side?172:330,y:215,radius:side?154:183}
    const row=Math.floor((i-1)/cols)
    const w=304/Math.min(cols,side-row*cols),h=408/lines
    return {items,x:346+((i-1)%cols+.5)*w,y:11+(row+.5)*h,radius:Math.min(w,h)*.45}
  })
})
const layout=computed(()=>rings.value.flatMap(({items,x,y,radius})=>items.map((r,i)=>{
  const angle=i*2.39996-3.1
  const distance=items.length<=1?0:radius*.78*Math.sqrt(i/(items.length-1))
  const size=5+Math.min(10,Math.log10(1+Math.max(0,citations(r)??0))*3)
  const scale=Math.min(1,radius/(Math.sqrt(items.length)*32))
  const dot=scale*(size+(r===graph.value?.center?9:0))
  return {r,x:x+Math.cos(angle)*distance,y:y+Math.sin(angle)*distance,dot}
})))
const nodes=computed(()=>layout.value.filter(n=>rows.value.includes(n.r)))
const rng=randomSource(2714)
// These faint dust paths decorate the chart. Only the labelled stars are records.
const dust=Array.from({length:3},()=>Array.from({length:400},()=>{
  const r=Math.sqrt(rng())*48,a=r*.12+rng()*.72+Math.floor(rng()*3)*2.094
  return 'M'+(Math.sin(a)*r).toFixed(1)+' '+(Math.cos(a)*r).toFixed(1)+'h.1'
}).join(''))
const sky=Array.from({length:760},()=>'M'+Math.floor(rng()*660)+' '+Math.floor(rng()*430)+'h.1').join('')
const isCenter=computed(()=>selected.value?.achievementId===graph.value?.center.achievementId)
</script>
<template>
  <RouterLink class="atlas-entry" :to="{path:'/discover/galaxy',query:{view:'atlas',id:id||undefined,sample:route.query.sample}}">
    <svg viewBox="0 0 100 70" aria-hidden="true"><path v-for="(d,i) in dust" :key="i" :d="d" :stroke="palette[i]" fill="none" stroke-linecap="round" transform="translate(50 35) rotate(-15) scale(.83 .61)" /></svg>
    <span>Field atlas</span> Explore simulated papers, patents, projects and awards →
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
          <g id="paper-dust" fill="none" stroke="currentColor" stroke-linecap="round">
            <path v-for="(d,i) in dust" :key="i" :d="d" :stroke-width=".45+i*.45" :opacity=".3+i*.2"/>
          </g>
        </defs>
        <path :d="sky" fill="none" stroke="#aabdea" stroke-linecap="round" opacity=".52"/>
        <circle v-for="(ring,i) in rings" :key="i" :cx="ring.x" :cy="ring.y" :r="ring.radius"
          fill="none" :stroke="color(ring.items[0])" opacity=".6" stroke-dasharray="4 5"/>
        <line v-for="n in nodes.slice(1)" :key="'line'+n.r.achievementId" :x1="nodes[0].x" :y1="nodes[0].y" :x2="n.x" :y2="n.y"
          :stroke="selected===n.r?color(n.r):'#557394'" :stroke-width="selected===n.r?2:1"/>
        <g v-for="(n,i) in nodes" :key="n.r.achievementId" :transform="'translate('+n.x+' '+n.y+')'"
           role="button" tabindex="0" :aria-pressed="selected===n.r" :aria-label="n.r.title"
           @click="selection=n.r.achievementId" @keydown.enter.prevent="selection=n.r.achievementId" @keydown.space.prevent="selection=n.r.achievementId">
          <title>{{n.r.title}} · {{n.r.year||'Undated'}}</title>
          <g :style="{color:color(n.r)}" pointer-events="none">
            <circle :r="n.dot*5" fill="url(#node-halo)"/>
            <use v-if="nodes.length<12" href="#paper-dust" :transform="'rotate('+i*74+') scale('+n.dot*.09+')'"/>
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
  <p v-if="graph" class="small muted method">Lines show similarities in content or metadata. The map samples related papers. The center is enlarged. Other stars scale with reported citations. Colors and dashed circles group the first listed fields. The year filter keeps the center paper fixed. Undated neighbors appear at the latest year.</p>
</template>
