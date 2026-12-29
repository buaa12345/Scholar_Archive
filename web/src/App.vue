<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { current, initializeAccount, logout } from './api'
import './archive.css'
const router=useRouter()
const route=useRoute()
const menuOpen=ref(false)
watch(()=>route.fullPath,()=>{menuOpen.value=false})
const admin=computed(()=>current.value?.roles.includes('ADMIN')??false)
const full=import.meta.env.VITE_FULL_INDEX==='1'
const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const preview=import.meta.env.VITE_READ_ONLY==='1'
const feed=ref<{records:number,authors:number,import?:{total?:number,time?:string}}>()
let timer:number|undefined
async function refresh(){
  try{const r=await fetch('/healthz',{cache:'no-store'});if(r.ok)feed.value=await r.json()}catch{/* keep the last timestamped count */}
}
onMounted(()=>{if(preview||demo){refresh();timer=window.setInterval(refresh,60000)}if(!preview)initializeAccount()})
onUnmounted(()=>window.clearInterval(timer))
async function signOut(){try{await logout()}finally{await router.push('/search')}}
function skip(){document.getElementById('app-main')?.focus()}
</script>
<template>
  <a class="skip-link" href="#app-main" @click.prevent="skip">Skip to content</a>
  <div v-if="preview||demo" class="demo">
    <span>{{demo?'Course demo':full?'Read-only archive':'Read-only preview'}} · {{feed?.records?.toLocaleString('en-US')??'…'}} {{full?'indexed records':'public records'}}</span>
    <span v-if="feed?.import?.total">{{full?'Snapshot':'Imported '+feed.import.total.toLocaleString('en-US')+' ·'}} {{feed.import.time}} CST</span>
  </div>
  <header class="top" :class="{'menu-open':menuOpen,'signed-in':current}" @keydown.esc="menuOpen=false">
    <RouterLink class="brand" to="/search" aria-label="Scholar Archive home">
      <img src="/assets/archive.svg" width="37" height="37" alt="">Scholar Archive
    </RouterLink>
    <button type="button" class="menu-toggle" :aria-controls="preview?'navigation':'navigation account'" :aria-expanded="menuOpen" @click="menuOpen=!menuOpen">
      <svg viewBox="0 0 24 24" class="icon" aria-hidden="true"><path :d="menuOpen?'M5 5l14 14M19 5L5 19':'M3 6h18M3 12h18M3 18h18'"/></svg>
      Menu
    </button>
    <nav class="navlinks" id="navigation" aria-label="Main navigation" @click="menuOpen=false">
      <RouterLink to="/search" :class="{active:route.name==='record'}">Search</RouterLink>
      <RouterLink v-if="!preview||full" to="/discover/time" :class="{active:route.path.startsWith('/discover/')}">Discover</RouterLink>
      <RouterLink v-if="!preview||feed?.authors" to="/scholar" :class="{active:route.path.startsWith('/scholar/')}">{{preview?'Authors':'Researcher Profiles'}}</RouterLink>
      <RouterLink v-if="!preview" to="/profile-claim">Profile Claim</RouterLink><RouterLink to="/stats">Research Statistics</RouterLink>
      <RouterLink v-if="admin" to="/admin/tasks">Harvesting Jobs</RouterLink>
      <RouterLink v-if="admin" to="/admin/claims">Administration</RouterLink>
      <template v-else-if="current"><RouterLink to="/claims">My Claims</RouterLink><RouterLink to="/workspace">My Workspace</RouterLink></template>
    </nav>
    <div class="spacer"></div>
    <div v-if="!preview" id="account" class="navlinks account-links" @click="menuOpen=false">
      <template v-if="current">
        <RouterLink to="/notifications">Notifications</RouterLink><span class="who small muted">{{current.username}}</span>
        <button type="button" @click="signOut">Sign out</button>
      </template>
      <template v-else>
        <RouterLink to="/login">Sign in</RouterLink><RouterLink class="join" to="/register">Create account</RouterLink>
      </template>
    </div>
  </header>
  <main id="app-main" tabindex="-1"><RouterView /></main>
  <footer class="footer">Academic Achievement Sharing Platform <a v-if="!preview" href="/openapi.json" target="_blank" rel="noopener">API reference</a></footer>
</template>
