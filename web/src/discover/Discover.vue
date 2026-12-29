<script setup lang="ts">
import {computed} from 'vue'
import {useRoute} from 'vue-router'
import Explore from './Explore.vue'
import Gaps from './Gaps.vue'
import Galaxy from './Galaxy.vue'
import FieldAtlas from './FieldAtlas.vue'
import './discover.css'
const route=useRoute()
const tabs=[
  {id:'time',tab:'Time Machine',title:'Research Time Machine',icon:'M3 10a9 9 0 1 1 2 8M3 4v6h6m3-4v6l4 3',
    intro:'Trace a topic through publication years and revisit the papers behind each peak.'},
  {id:'intersections',tab:'Topic Intersections',title:'Topic Intersections',icon:'M15 12a6.5 6.5 0 1 1-13 0 6.5 6.5 0 1 1 13 0m7 0a6.5 6.5 0 1 1-13 0 6.5 6.5 0 1 1 13 0',
    intro:'Pair two research interests to find papers that connect them.'},
  {id:'gaps',tab:'Research Gaps',title:'Research Gap Explorer',icon:'M3 3v18h18M7 16v-3m5 3V6m5 10v-6',
    intro:'Compare how often different topics appear alongside your main research interest.'},
  {id:'galaxy',tab:'Academic Galaxy',title:'Academic Galaxy',icon:'M7 12l4-5m3 0 4 7M8 15l7 2M8 15a3 3 0 1 1-6 0 3 3 0 1 1 6 0M15 5a3 3 0 1 1-6 0 3 3 0 1 1 6 0M22 17a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
    intro:'Start with one paper and follow connections through related work.'},
]
const active=computed(()=>tabs.find(t=>t.id===route.params.tool)??tabs[0])
const atlas=computed(()=>active.value.id==='galaxy'&&(route.query.view==='atlas'||
  (!route.query.id&&!route.query.q&&route.query.view!=='papers')))
</script>
<template>
  <FieldAtlas v-if="atlas"/>
  <div v-else class="wrap study">
    <header class="study-head">
      <div class="kicker">Discover</div>
      <h1>{{active.title}}</h1>
      <p>{{active.intro}}</p>
      <svg class="atlas" viewBox="0 0 390 120" aria-hidden="true">
        <g fill="none" stroke="currentColor" stroke-width=".85">
          <ellipse v-for="n in 6" :key="n" cx="210" cy="66" :rx="86+14*n" :ry="13+n*3" :transform="'rotate('+(n*6-26)+' 210 66)'"/>
          <path d="M42 75L134 41L206 65L274 38L338 82" stroke-dasharray="3 3"/>
        </g>
        <g fill="var(--blue)"><circle cx="42" cy="75" r="3"/><circle cx="134" cy="41" r="4"/><circle cx="274" cy="38" r="3"/><circle cx="338" cy="82" r="4"/></g>
        <circle cx="206" cy="65" r="6" fill="var(--red)"/>
      </svg>
      <nav class="study-tabs" aria-label="Discovery tools">
        <RouterLink v-for="t in tabs" :key="t.id" :to="'/discover/'+t.id">
          <svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path :d="t.icon"/></svg>{{t.tab}}
        </RouterLink>
      </nav>
    </header>
    <Galaxy v-if="active.id==='galaxy'"/>
    <Gaps v-else-if="active.id==='gaps'"/>
    <Explore v-else :key="active.id" :paired="active.id==='intersections'"/>
  </div>
</template>
