<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import type {LocationQueryRaw} from 'vue-router'
import {percent} from './analytics'
import type {Edge,Network} from './analytics'

const props=defineProps<{network:Network;query:LocationQueryRaw;focus:string}>()
const selected=ref(''),start=ref(''),end=ref('')
const edgePage=ref(1),pageSize=12
watch(()=>props.network,()=>{
  selected.value=props.network.nodes.find(node=>node.scholarId===props.focus)?.scholarId??''
  start.value=selected.value;end.value='';edgePage.value=1
},{immediate:true})
const byId=computed(()=>new Map(props.network.nodes.map(n=>[n.scholarId,n])))
const person=computed(()=>byId.value.get(selected.value))
const neighbors=computed(()=>{
  const rows=new Map(props.network.nodes.map(n=>[n.scholarId,[] as string[]]))
  for(const edge of props.network.edges){
    rows.get(edge.sourceScholarId)?.push(edge.targetScholarId)
    rows.get(edge.targetScholarId)?.push(edge.sourceScholarId)
  }
  return rows
})
const path=computed(()=>{
  if(!start.value||!end.value)return []
  const queue=[start.value],previous=new Map([[start.value,'']])
  for(let i=0;i<queue.length&&queue[i]!==end.value;i++){
    const current=queue[i]!
    for(const next of neighbors.value.get(current)??[])if(!previous.has(next)){
      previous.set(next,current);queue.push(next)
    }
  }
  if(!previous.has(end.value))return []
  const route:string[]=[]
  for(let step=end.value;step;step=previous.get(step)??'')route.unshift(step)
  return route
})
const pathEdges=computed(()=>new Set(path.value.slice(1).map((id,i)=>[id,path.value[i]].sort().join('|'))))
const points=computed(()=>{
  const focus=props.network.nodes.find(n=>n.scholarId===props.focus)
  const groups=[...new Set(props.network.nodes.map(n=>n.communityId))].sort()
  const others=props.network.nodes.filter(n=>n!==focus).sort((a,b)=>a.communityId.localeCompare(b.communityId))
  const positioned=others.map((node,i)=>{
    const inner=others.length>24&&i<8
    const count=others.length>24?(inner?8:others.length-8):others.length
    const position=others.length>24&&!inner?i-8:i
    const angle=2*Math.PI*position/Math.max(count,1)-Math.PI/2
    const radius=inner?22:42
    return {node,x:50+radius*Math.cos(angle),y:50+radius*Math.sin(angle),community:groups.indexOf(node.communityId)%4}
  })
  if(focus)positioned.push({node:focus,x:50,y:50,community:groups.indexOf(focus.communityId)%4})
  return positioned
})
const lines=computed(()=>{
  const positioned=new Map(points.value.map(point=>[point.node.scholarId,point]))
  return props.network.edges.slice(0,250).flatMap(edge=>{
    const a=positioned.get(edge.sourceScholarId),b=positioned.get(edge.targetScholarId)
    if(!a||!b)return []
    return [{key:[edge.sourceScholarId,edge.targetScholarId].sort().join('|'),
      emphasized:[edge.sourceScholarId,edge.targetScholarId].includes(selected.value),
      x:a.x,y:a.y,width:Math.hypot(b.x-a.x,b.y-a.y),rotation:Math.atan2(b.y-a.y,b.x-a.x),weight:edge.weight}]
  })
})
const shownEdges=computed(()=>props.network.edges.filter(e=>!selected.value||[e.sourceScholarId,e.targetScholarId].includes(selected.value)))
const pageOfEdges=computed(()=>shownEdges.value.slice((edgePage.value-1)*pageSize,edgePage.value*pageSize))
function choose(id:string){selected.value=selected.value===id?'':id;edgePage.value=1}
function search(contributors:string[]){
  return {path:'/search',query:{...props.query,coauthorIds:[...new Set([...contributors,props.focus].filter(Boolean))]}}
}
function names(edge:Edge){return [edge.sourceScholarId,edge.targetScholarId].map(id=>byId.value.get(id)?.name??id).join(' and ')}
function initials(name:string){return name.trim().split(/\s+/).slice(0,2).map(part=>[...part][0]).join('')}
</script>

<template>
  <p v-if="!network.nodes.length" class="empty">No public researchers found in this scope.</p>
  <template v-else>
    <p class="small muted">{{network.nodes.length}} of {{network.nodeTotal}} researchers · {{network.edges.length}} of {{network.edgeTotal}} relationships.
      <span v-if="network.truncated">Refine the filters to see a less restricted graph.</span>
    </p>
    <div class="network-grid">
      <div>
        <div class="network-plot" role="group" aria-label="Collaboration graph">
          <span v-for="line in lines" :key="line.key" aria-hidden="true" class="graph-edge"
            :class="{emphasized:line.emphasized,onpath:pathEdges.has(line.key)}"
            :style="{left:line.x+'%',top:line.y+'%',width:line.width+'%',transform:'rotate('+line.rotation+'rad)',height:Math.min(5,1+line.weight)+'px'}"></span>
          <button v-for="point in points" :key="point.node.scholarId" class="graph-node" :data-community="point.community"
            :style="{left:point.x+'%',top:point.y+'%'}" :aria-label="point.node.name" :aria-pressed="point.node.scholarId===selected"
            :title="point.node.name" :class="{onpath:path.includes(point.node.scholarId)}" @click="choose(point.node.scholarId)">
            {{initials(point.node.name)}}
          </button>
        </div>
        <p class="small muted">Node colors show collaboration communities. Line thickness shows shared record count.
          <span v-if="network.edges.length>250">The diagram draws the 250 strongest relationships.</span>
        </p>
      </div>
      <div>
        <div class="network-field">
          <label for="graph-researcher">Researcher</label>
          <select id="graph-researcher" :value="selected" @change="selected=($event.target as HTMLSelectElement).value;edgePage=1">
            <option value="">All researchers</option>
            <option v-for="node in network.nodes" :key="node.scholarId" :value="node.scholarId">{{node.name}}</option>
          </select>
        </div>
        <div v-if="person" class="pad-top">
          <RouterLink :to="'/scholar/'+encodeURIComponent(person.scholarId)">{{person.name}}</RouterLink>
          <p class="small muted">{{person.institutionName}}</p>
          <p class="small">{{person.degree}} neighbors · {{percent(person.degreeCentrality)}} degree centrality in this graph</p>
          <RouterLink :to="search([person.scholarId])">View {{person.weight}} records</RouterLink>
        </div>
        <h3>Shared records</h3>
        <p v-if="!shownEdges.length" class="empty">No collaboration pairs in this selection.</p>
        <ul v-else class="rowlist">
          <li v-for="edge in pageOfEdges" :key="edge.sourceScholarId+'|'+edge.targetScholarId">
            <RouterLink :to="search([edge.sourceScholarId,edge.targetScholarId])">{{names(edge)}}</RouterLink> · {{edge.weight}}
          </li>
        </ul>
        <div class="row" v-if="shownEdges.length>pageSize">
          <button :disabled="edgePage===1" @click="edgePage--">Previous</button>
          <button :disabled="edgePage*pageSize>=shownEdges.length" @click="edgePage++">Next</button>
        </div>
      </div>
    </div>
    <h3>Shortest collaboration path</h3>
    <div class="row">
      <div class="network-field"><label for="graph-from">From</label><select id="graph-from" v-model="start"><option value="">Select researcher</option>
        <option v-for="node in network.nodes" :key="node.scholarId" :value="node.scholarId">{{node.name}}</option></select></div>
      <div class="network-field"><label for="graph-to">To</label><select id="graph-to" v-model="end"><option value="">Select researcher</option>
        <option v-for="node in network.nodes" :key="node.scholarId" :value="node.scholarId">{{node.name}}</option></select></div>
    </div>
    <p v-if="start&&end" aria-live="polite">{{path.length ? path.map(id=>byId.get(id)?.name).join(' → ')+' · '+(path.length-1)+(path.length===2?' link':' links') : 'No path in this graph.'}}</p>
  </template>
</template>

<style scoped>
.network-grid{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:1.5rem}
.network-plot{position:relative;aspect-ratio:1;max-width:500px;background:var(--paper,#faf6ef);border:1px solid #e4d9cc;border-radius:.65rem}
.graph-edge{position:absolute;transform-origin:0 50%;background:#c6b1a5;opacity:.48;pointer-events:none}
.graph-edge.emphasized,.graph-edge.onpath{opacity:1;background:#8b2131}
.graph-node{position:absolute;transform:translate(-50%,-50%);border-radius:50%;min-width:1.85rem;height:1.85rem;padding:0 .22rem;font-size:.7rem;color:white;background:#8b2131;border:1px solid white}
.graph-node[data-community="1"]{background:#365e54}
.graph-node[data-community="2"]{background:#654830}
.graph-node[data-community="3"]{background:#545174}
.graph-node[aria-pressed="true"],.graph-node.onpath,.graph-node:focus-visible{z-index:1;outline:2px solid #291b19;outline-offset:2px}
.network-field{display:grid;gap:.2rem}
.network-field select{max-width:100%}
@media(max-width:750px){.network-grid{grid-template-columns:minmax(0,1fr);gap:1rem}.network-plot{max-width:380px}}
</style>
