<script setup lang="ts">
import {computed, onBeforeUnmount, onMounted, ref, shallowRef, watch} from 'vue'
import {useRoute} from 'vue-router'
import {fmt,text,neighborhood,useQuery,full} from './data'
import {api,type SearchPage} from '../api'
import {kinds,indexedFields,sampleFields,recordName,type Point,type Star} from './atlasModel'
import {painter,pick,placeFields,project,type Hit,type Region} from './atlasPaint'
import './atlas.css'

const route=useRoute()
const paperLink=computed(()=>({path:'/discover/galaxy',query:{view:'papers',id:text(route.query.id)||undefined,sample:route.query.sample}}))
const demo=ref(false)
const {data:network,busy,error,retry}=useQuery(()=>route.fullPath,async signal=>{
  const page=await api<SearchPage>('/search/achievements?pageSize=100&includeFacets=false',{public:true,signal})
  const seed=page.list.find(row=>row.type==='PAPER')
  const id=text(route.query.id)||seed?.achievementId
  if(id&&(!/^[A-Za-z0-9_.:-]{1,256}$/.test(id)||['.','..'].includes(id)))throw Error('Invalid paper identifier.')
  const sample=route.query.id?route.query.sample==='1':!!seed?.isSimulated
  const graph=id?await neighborhood(id,signal,full&&sample,true):undefined
  return indexedFields(page.list,graph)
})
const sample=computed(()=>sampleFields())
const fields=computed(()=>demo.value?sample.value:network.value??[])
const records=computed(()=>fields.value.flatMap(f=>f.stars))
const total=computed(()=>records.value.length)
const minYear=computed(()=>records.value.reduce((n,s)=>Math.min(n,s.year||n),2100))
const maxYear=computed(()=>records.value.reduce((n,s)=>Math.max(n,s.year),0))
const mode=computed(()=>demo.value?'simulated':'indexed')
function switchSource(){
  demo.value=!demo.value
  selected.value=undefined
  filters.value=false
}

const root=ref<HTMLElement>(), canvas=ref<HTMLCanvasElement>()
const width=ref(0),height=ref(0)
const filters=ref(false),labels=ref(true),fullscreen=ref(false)
const term=ref(''),field=ref(''),kind=ref(0),through=ref(2100)
const selected=shallowRef<{region:Region;star:Star}>(),hover=shallowRef<Hit>()
const pointer=ref<Point>({x:0,y:0})
const camera=ref({x:0,y:0,zoom:1})
const base=computed(()=>placeFields(fields.value,width.value,height.value))
const filtered=computed(()=>{
  const q=term.value.trim().toLowerCase()
  return base.value.filter(r=>!field.value||r.field.name===field.value).map(r=>{
    const wholeField=!q||r.field.name.toLowerCase().includes(q)
    const matches=r.field.clusters.filter(c=>c.topic.toLowerCase().includes(q))
    return {...r,stars:r.stars.filter(s=>(kind.value===-1||s.kind===kind.value)&&
      (s.year?s.year<=through.value:through.value===maxYear.value)&&
      (wholeField||matches.includes(s.cluster)||s.title.toLowerCase().includes(q)||s.key.toLowerCase()===q||(demo.value&&String(s.id)===q)))}
  }).filter(r=>r.stars.length)
})
const count=computed(()=>filtered.value.reduce((n,r)=>n+r.stars.length,0))
const matches=computed(()=>{
  const rows:{region:Region;star:Star}[]=[]
  for(const region of filtered.value)for(const star of region.stars){
    rows.push({region,star})
    if(rows.length>=matchLimit.value)return rows
  }
  return rows
})
const matchLimit=ref(10)
const shown=computed(()=>new Set(filtered.value.flatMap(r=>r.stars)))
const neighbors=computed(()=>selected.value?.star.links.filter(e=>shown.value.has(e.other))??[])
const linkedCount=computed(()=>{
  let links=0
  for(const s of shown.value)for(const e of s.links)if(s.id<e.other.id&&shown.value.has(e.other))links++
  return links
})
function follow(star:Star){
  const region=filtered.value.find(r=>r.stars.includes(star))
  if(region){inspect(region,star);focusField(region)}
}
const regions=computed(()=>filtered.value.map(r=>project(r,camera.value)))
const captions=computed(()=>{
  // Prefer larger landmarks when several labels would overlap on a small screen.
  const used:{x:number;y:number;half:number}[]=[]
  return regions.value.flatMap(r=>{
    const half=r.field.name.length*(width.value<650?3:3.7)+6
    const x=Math.max(half,Math.min(width.value-half,r.x)),y=r.y-r.radius
    if(r.radius<29||r.x<0||r.x>width.value||y<76||y>height.value-(width.value<660?106:61)||
      used.some(b=>Math.abs(b.y-y)<23&&Math.abs(b.x-x)<b.half+half))return []
    used.push({x,y,half})
    return [{r,x,y}]
  })
})

let draw:ReturnType<typeof painter>, observer:ResizeObserver, frame=0
function repaint(){
  if(!frame)frame=requestAnimationFrame(()=>{
    frame=0
    draw.paint(regions.value,camera.value.zoom,selected.value?.star,labels.value,demo.value)
  })
}
watch([regions,selected,labels],repaint)
function fit(){
  if(filtered.value.length===1){
    const r=filtered.value[0]
    if(term.value.trim()&&r.stars.every(s=>s.cluster===r.stars[0].cluster)){
      // Fit the matching topic, which can be a tiny satellite of a much larger field.
      let left=1,right=-1,top=1,bottom=-1
      for(const s of r.stars){
        left=Math.min(left,s.x);right=Math.max(right,s.x)
        top=Math.min(top,s.y);bottom=Math.max(bottom,s.y)
      }
      return frameRegion(r,(left+right)/2,(top+bottom)/2,Math.max(.08,(right-left)/2,(bottom-top)/2)*1.14)
    }
    return focusField(r)
  }
  camera.value={x:0,y:0,zoom:1}
  hover.value=undefined
}
function resize(){
  width.value=canvas.value!.clientWidth
  height.value=canvas.value!.clientHeight
  if(!width.value||!height.value)return
  draw.resize(width.value,height.value)
  fit()
}
// A DOM marker lets pointer movement leave the star canvas untouched.
const marker=computed(()=>{
  if(!hover.value)return
  const {region:r,star:s}=hover.value
  const radius=s?Math.max(7,(demo.value?s.size:4+s.size*2)*Math.sqrt(camera.value.zoom)+4):r.radius
  return {left:r.x+(s?.x??0)*r.radius-radius+'px',top:r.y+(s?.y??0)*r.radius-radius+'px',
    width:radius*2+'px',height:radius*2+'px'}
})
function checkFullscreen(){fullscreen.value=!!document.fullscreenElement}
async function toggleFullscreen(){
  if(document.fullscreenElement)await document.exitFullscreen()
  else await root.value?.requestFullscreen()
}
function closePanel(){
  filters.value=false;selected.value=undefined
  if(filtered.value.length===1)fit()
}
function escape(e:KeyboardEvent){
  if(e.key!=='Escape')return
  if(filters.value||selected.value)closePanel()
  else fit()
}
onMounted(()=>{
  draw=painter(canvas.value!)
  observer=new ResizeObserver(resize)
  observer.observe(canvas.value!)
  window.addEventListener('keydown',escape)
  document.addEventListener('fullscreenchange',checkFullscreen)
})
onBeforeUnmount(()=>{
  observer.disconnect()
  cancelAnimationFrame(frame)
  window.removeEventListener('keydown',escape)
  document.removeEventListener('fullscreenchange',checkFullscreen)
})

const center=()=>({x:width.value/2,y:height.value/2})
function move(x:number,y:number,zoom:number){
  const bound=(p:number,side:number)=>Math.min(side*.8,Math.max(side*(.2-zoom),p))
  camera.value={x:bound(x,width.value),y:bound(y,height.value),zoom}
  hover.value=undefined
}
function zoomBy(ratio:number,p=center(),to=p){
  const c=camera.value,z=Math.min(18,Math.max(1,c.zoom*ratio))
  if(z===1)return move(0,0,1)
  move(to.x-(p.x-c.x)*z/c.zoom,to.y-(p.y-c.y)*z/c.zoom,z)
}
function frameRegion(r:Region,dx:number,dy:number,extent:number){
  const original=base.value.find(b=>b.field===r.field)!
  const room=filters.value&&width.value>800?370:0
  const {x,y}=center()
  const zoom=Math.min(18,Math.max(1,Math.min(x-room/2-16,y-100)/(original.radius*extent)))
  move(x-room/2-(original.x+dx*original.radius)*zoom,y-(original.y+dy*original.radius)*zoom,zoom)
}
function focusField(r:Region){frameRegion(r,0,0,1)}
function toggleFilters(){
  selected.value=undefined
  filters.value=!filters.value
  if(filtered.value.length===1)fit()
}
function reset(){
  kind.value=-1;field.value='';through.value=maxYear.value;term.value=''
  fit()
}
watch(fields,()=>{reset();kind.value=0})
watch([term,field,kind,through],()=>{
  matchLimit.value=10
  selected.value=hover.value=undefined
  fit()
})
function toggleKind(i:number){kind.value=i}
function inspect(region:Region,star:Star){
  if(filters.value&&filtered.value.length>1)focusField(region)
  filters.value=false
  selected.value={region,star}
  hover.value=undefined
}

const touches=new Map<number,Point>()
let drag=false,start:Point={x:0,y:0}
function down(e:PointerEvent){
  if(e.button!==0)return
  canvas.value!.setPointerCapture(e.pointerId)
  start={x:e.offsetX,y:e.offsetY}
  touches.set(e.pointerId,start)
  drag=touches.size>1
  hover.value=undefined
}
function motion(e:PointerEvent){
  const p={x:e.offsetX,y:e.offsetY}
  const last=touches.get(e.pointerId)
  if(!last){
    if(e.pointerType==='mouse'){
      pointer.value=p
      const h=pick(regions.value,p,hitRange())
      if(h?.region!==hover.value?.region||h?.star!==hover.value?.star)hover.value=h
    }
    return
  }
  if(!drag&&Math.hypot(p.x-start.x,p.y-start.y)<4)return
  drag=true
  touches.set(e.pointerId,p)
  const other=[...touches.values()].find(t=>t!==p)
  if(other){
    const distance=(a:Point)=>Math.max(1,Math.hypot(a.x-other.x,a.y-other.y))
    const mid=(a:Point)=>({x:(a.x+other.x)/2,y:(a.y+other.y)/2})
    zoomBy(distance(p)/distance(last),mid(last),mid(p))
  }else move(camera.value.x+p.x-last.x,camera.value.y+p.y-last.y,camera.value.zoom)
}
function hitRange(touch=false){return demo.value?Math.max(touch?10:4,Math.sqrt(camera.value.zoom)*3):Math.min(22,14*camera.value.zoom)}
function up(e:PointerEvent){
  if(!touches.delete(e.pointerId)||drag)return
  const hit=pick(regions.value,{x:e.offsetX,y:e.offsetY},hitRange(e.pointerType==='touch'))
  if(!hit)return closePanel()
  if(hit.star)inspect(hit.region,hit.star)
  else focusField(hit.region)
}
function keyboard(e:KeyboardEvent){
  const c=camera.value
  if(e.key==='+'||e.key==='=')zoomBy(1.4)
  else if(e.key==='-')zoomBy(.7)
  else if(e.key==='Home')fit()
  else if(e.key.startsWith('Arrow'))move(c.x+(e.key==='ArrowLeft'?60:e.key==='ArrowRight'?-60:0),
    c.y+(e.key==='ArrowUp'?60:e.key==='ArrowDown'?-60:0),c.zoom)
  else return
  e.preventDefault()
}
</script>

<template>
  <section class="field-atlas" ref="root" aria-label="Academic Galaxy">
    <canvas ref="canvas" tabindex="0" :class="{pointing:hover}" aria-label="Research network. Use arrow keys to pan, plus and minus to zoom, or Home to fit."
      @keydown="keyboard" @wheel.prevent="zoomBy(Math.exp(-$event.deltaY*.0015),{x:$event.offsetX,y:$event.offsetY})"
      @pointerdown="down" @pointermove="motion" @pointerup="up" @pointerleave="hover=undefined"
      @lostpointercapture="touches.delete($event.pointerId)"/>
    <div v-if="hover" class="atlas-marker" :class="{outer:!hover.star}" :style="marker"></div>
    <template v-if="labels">
      <button class="field-name" v-for="{r,x,y} in captions" :key="r.field.name"
        :style="{left:x+'px',top:y+'px','--label':Math.min(17,12+r.field.radius/38)+'px'}"
        @click="focusField(r)" :title="'Zoom to '+r.field.name+' · '+fmt(r.stars.length)+' records'">{{r.field.name}}</button>
    </template>
    <div class="atlas-heading">
      <RouterLink class="glass" to="/discover/time" aria-label="Back to Discover" title="Back to Discover">
        <svg class="icon" viewBox="0 0 24 24"><path d="M20 12H4m7-7-7 7 7 7"/></svg>
      </RouterLink>
      <div><h1>Academic Galaxy</h1>
        <p aria-live="polite">{{fmt(count)}} {{mode}} records <span>·</span> {{fmt(linkedCount)}} links</p>
      </div>
    </div>
    <nav class="atlas-tools glass" aria-label="Map controls">
      <button class="source-toggle" @click="switchSource">{{demo?'Index':'Demo network'}}</button>
      <RouterLink :to="paperLink" title="Paper map" aria-label="Paper map">
        <svg class="icon" viewBox="0 0 24 24"><circle cx="5" cy="14" r="3"/><circle cx="14" cy="5" r="3"/><circle cx="19" cy="18" r="3"/><path d="m7 12 5-5m3 1 3 7m-10 0 8 2"/></svg><span>Paper map</span>
      </RouterLink>
      <button @click="toggleFilters" :aria-expanded="filters" aria-label="Search & filters" title="Search & filters">
        <svg class="icon" viewBox="0 0 24 24"><circle cx="10.5" cy="10.5" r="7.5"/><path d="m16 16 5 5"/></svg><span>Search &amp; filters</span>
        <i v-if="count!==total"></i>
      </button>
      <button @click="labels=!labels" :aria-pressed="labels" :aria-label="labels?'Hide labels':'Show labels'" :title="labels?'Hide labels':'Show labels'">
        <svg class="icon" viewBox="0 0 24 24"><path d="M2 12Q12 -4 22 12Q12 28 2 12Z"/><circle cx="12" cy="12" r="3"/><path v-if="!labels" d="m3 3 18 18"/></svg>
      </button>
      <button v-if="root?.ownerDocument.fullscreenEnabled" @click="toggleFullscreen" :aria-label="fullscreen?'Exit full screen':'Full screen'" :title="fullscreen?'Exit full screen':'Full screen'">
        <svg class="icon" viewBox="0 0 24 24"><path :d="fullscreen?'M3 8h5V3m8 0v5h5M3 16h5v5m8 0v-5h5':'M3 9V3h6m6 0h6v6M3 15v6h6m6 0h6v-6'"/></svg>
      </button>
    </nav>

    <div class="atlas-zoom glass">
      <button @click="zoomBy(1.5)" aria-label="Zoom in"><svg class="icon" viewBox="0 0 24 24"><path d="M4 12h16M12 4v16"/></svg></button>
      <output>{{Math.round(camera.zoom*100)}}%</output>
      <button @click="zoomBy(1/1.5)" aria-label="Zoom out"><svg class="icon" viewBox="0 0 24 24"><path d="M4 12h16"/></svg></button>
      <button @click="fit">Fit map</button>
    </div>
    <div class="atlas-legend glass" role="group" aria-label="Record types">
      <button @click="kind=-1" :aria-pressed="kind===-1">All</button>
      <button v-for="(k,i) in kinds" :key="k.type" @click="toggleKind(i)" :aria-pressed="kind===i" :class="{dim:kind>=0&&kind!==i}">
        <i :class="k.type" :style="{background:k.color}"></i>{{k.name}}s
      </button>
    </div>
    <div v-if="hover" class="atlas-tip glass" :style="{left:Math.min(pointer.x+16,width-260)+'px',top:Math.min(pointer.y+16,height-88)+'px'}">
      <b>{{hover.star?recordName(hover.star):hover.region.field.name}}</b>
      <span>{{hover.star?hover.region.field.name+' · '+(hover.star.year||'Undated'):fmt(hover.region.stars.length)+' records · Click to zoom'}}</span>
    </div>
    <div class="atlas-empty glass" v-if="!demo&&busy" role="status">Reading the archive index…</div>
    <div class="atlas-empty glass" v-else-if="!demo&&error" role="alert">{{error}} <button @click="retry">Retry</button></div>
    <div class="atlas-empty glass" v-else-if="!count&&!filters">
      No matching records. <button @click="reset">Clear filters</button>
    </div>
    <aside v-if="filters||selected" class="atlas-panel glass" :aria-label="filters?'Search & filters':'Record details'">
      <button class="atlas-close" aria-label="Close panel" @click="closePanel">
        <svg class="icon" viewBox="0 0 24 24"><path d="m6 6 12 12M6 18 18 6"/></svg>
      </button>
      <template v-if="filters">
        <h2>Search &amp; filters</h2>
        <p role="status">{{count?fmt(count)+' of '+fmt(total)+' '+mode+' records':'No matching records.'}}</p>
        <label>Search the map<input type="search" aria-label="Search the map" v-model="term" maxlength="100" placeholder="Field, title or record ID"></label>
        <label>Research field<select aria-label="Research field" v-model="field">
          <option value="">All fields</option><option v-for="f in fields" :key="f.name">{{f.name}}</option>
        </select></label>
        <div class="atlas-types">
          <button @click="kind=-1" :aria-pressed="kind===-1">All types</button>
          <button v-for="(k,i) in kinds" :key="k.type" @click="toggleKind(i)" :aria-pressed="kind===i"><i :class="k.type" :style="{background:k.color}"></i>{{k.name}}</button>
        </div>
        <label v-if="minYear<maxYear">Through {{through}}<input aria-label="Records through year" type="range" :min="minYear" :max="maxYear" v-model.number="through"></label>
        <button class="atlas-action" @click="reset">Clear filters</button>
        <div class="atlas-matches" v-if="count">
          <button v-for="{region,star:s} in matches" :key="s.key" @click="inspect(region,s)">
            <i :class="kinds[s.kind].type" :style="{background:kinds[s.kind].color}"></i>{{recordName(s)}}
          </button>
          <button class="atlas-action" v-if="count>matchLimit" @click="matchLimit+=20">Show more records</button>
        </div>
        <p>Rings show primary fields. Size reflects connections and reported citations in the sample. Blue lines connect records within a field, teal lines cross fields.</p>
        <p v-if="demo">This separate teaching network uses simulated references. No generated records enter the archive.</p>
        <p v-else>One search page and a paper neighborhood. Links use indexed similarities, contributor IDs, shared title terms or overlapping fields. They do not establish citations.</p>
      </template>
      <template v-else-if="selected">
        <div class="atlas-tag"><i :class="kinds[selected.star.kind].type" :style="{background:kinds[selected.star.kind].color}"></i>{{selected.star.simulated?'Simulated':'Indexed'}} {{kinds[selected.star.kind].name.toLowerCase()}}</div>
        <h2>{{selected.star.title}}</h2>
        <p>{{selected.star.area}} · {{selected.star.year||'Undated'}} · {{selected.star.key}}</p>
        <RouterLink v-if="!demo" :to="{name:'record',params:{id:selected.star.key},query:{from:route.fullPath}}">View record →</RouterLink>
        <button class="atlas-action" @click="focusField(selected.region);selected=undefined">Zoom to field</button>
        <p>{{neighbors.length}} visible connections</p>
        <div v-if="neighbors.length" class="atlas-matches">
          <button class="atlas-edge" v-for="edge in neighbors" :key="edge.other.key" @click="follow(edge.other)">
            {{edge.other.title}}<small>{{edge.reason}}</small>
          </button>
        </div>
        <RouterLink v-if="demo" :to="{path:'/search',query:{q:selected.star.cluster.topic}}">Search the archive →</RouterLink>
      </template>
    </aside>
  </section>
</template>
