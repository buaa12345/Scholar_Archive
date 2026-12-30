<script setup lang="ts">
import {computed, ref, watch} from 'vue'
import {useRoute} from 'vue-router'
import {api, referenceNames} from './api'
import type {RecordItem, RecordType} from './api'
import {citation, defaultRoles, detailFields, externalLink, label, sourceLabel, typeKey, typeLabel} from './catalog'
import {message} from './workflow'
import {mapLink} from './discover/data'

const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const route=useRoute()
const record=ref<RecordItem|null>(null),related=ref<RecordItem[]>([])
const explanations=ref<Record<string,string[]>>({})
const recommendationLabels:Record<string,string>={CONTENT_SIMILARITY:'Similar content',SHARED_CONTRIBUTORS:'Shared contributors',SHARED_FIELDS:'Shared fields'}
const error=ref(''),relatedError=ref(''),busy=ref(false),loadingRelated=ref(false),showCitation=ref(false),copied=ref(false)
const preview=import.meta.env.VITE_READ_ONLY==='1'
const discover=!preview||import.meta.env.VITE_FULL_INDEX==='1'
const back=computed(()=>typeof route.query.from==='string'&&/^\/(search|scholar\/[^/?#]+|discover\/(time|intersections|galaxy|gaps))(\?|$)/.test(route.query.from)?route.query.from:'/search')
const details=computed(()=>{
  if(!record.value)return []
  const kind=record.value.type as RecordType
  const data=record.value[typeKey(kind)]??{}
  return (detailFields[kind]??[]).map(field=>({...field,value:Array.isArray(data[field.key])?(data[field.key] as string[]).join(', '):data[field.key]}))
})
watch(()=>route.params.id,async(id,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  const options={signal:ctl.signal,public:true},path='/achievements/'+encodeURIComponent(String(id))
  record.value=null;related.value=[];explanations.value={};error.value='';relatedError.value='';busy.value=true;showCitation.value=false;copied.value=false
  try{
    const detail=await api<RecordItem>(path,options)
    if(ctl.signal.aborted)return
    record.value=detail;busy.value=false;loadingRelated.value=true
    const neighbors=await api<{items:RecordItem[];explanations?:{achievementId:string;reasons:string[]}[]}>(path+'/related',options)
    if(!ctl.signal.aborted){
      related.value=neighbors.items
      explanations.value=Object.fromEntries((neighbors.explanations??[]).map(item=>[item.achievementId,item.reasons.map(reason=>recommendationLabels[reason]??reason)]))
    }
  }catch(e){if(!ctl.signal.aborted){if(record.value)relatedError.value=message(e);else error.value=message(e)}}
  finally{if(!ctl.signal.aborted){busy.value=false;loadingRelated.value=false}}
},{immediate:true})

async function copy(){
  if(!record.value)return
  showCitation.value=true;copied.value=false
  try{await navigator.clipboard.writeText(citation(record.value));copied.value=true}catch{ /* The visible citation can be copied manually. */ }
}
</script>

<template>
  <div class="wrap">
    <div class="crumb"><RouterLink :to="back">Back to results</RouterLink> / Record detail</div>
    <p v-if="busy" class="load" role="status">Loading record…</p>
    <p v-if="error" class="errorbox" role="alert">{{error}}</p>
    <template v-if="record">
      <h1>{{record.title}}</h1>
      <p><span class="tag">{{typeLabel(record.type)}}</span><span v-if="record.isSimulated" class="tag orange">Simulated</span><span class="small muted">{{record.year??'Year unavailable'}}</span></p>
      <div class="rightgrid section-gap">
        <article>
          <div class="author-links"><span v-for="(person,i) in record.authors" :key="i">
            <RouterLink v-if="person.scholarId" :to="`/scholar/${encodeURIComponent(person.scholarId)}`">{{person.name}}</RouterLink>
            <span v-else>{{person.name}}</span>
            <small class="muted"> ({{label(person.contributorRole??defaultRoles[record.type as RecordType]??'Contributor')}}{{person.correspondingAuthor?', corresponding author':''}})</small>
          </span></div>
          <p class="small muted">{{referenceNames(record.institutions)}} · {{referenceNames(record.fields)}}</p>
          <section class="abstract"><h2>Abstract</h2><p class="preline">{{record.abstractText||'No abstract available.'}}</p></section>
          <section class="section-gap"><h2>{{typeLabel(record.type)}} metadata</h2>
            <dl class="kv"><template v-for="field in details" :key="field.key"><dt>{{field.label}}</dt><dd>{{field.value??(field.key==='citationCount'?'Not reported':'—')}}</dd></template></dl>
          </section>
          <div class="form-actions"><button type="button" @click="copy">Copy citation</button>
            <RouterLink v-if="discover&&record.type==='PAPER'" :to="mapLink(record)">Explore in Academic Galaxy</RouterLink>
            <RouterLink v-if="!preview&&(!demo||record.isSimulated)" :to="{path:'/change/new',query:{achievementId:record.achievementId}}">Suggest a correction</RouterLink>
          </div>
          <label v-if="showCitation" class="field pad-top">Citation<textarea :value="citation(record)" readonly rows="3" @focus="($event.target as HTMLTextAreaElement).select()"></textarea></label>
          <p v-if="copied" class="small muted" role="status">Citation copied.</p>
        </article>
        <aside>
          <section class="card"><h2>Source and dates</h2><dl class="kv">
            <dt>Source</dt><dd>{{sourceLabel(record.source?.name??'—')}}</dd>
            <dt>Last updated</dt><dd>{{record.updatedAt??'—'}}</dd>
            <template v-if="record.source?.collectedAt"><dt>Collected</dt><dd>{{record.source.collectedAt}}</dd></template>
          </dl><a v-if="externalLink(record.source?.recordUrl)" :href="externalLink(record.source?.recordUrl)??undefined" target="_blank" rel="noopener noreferrer">View source record ↗</a></section>
          <section class="card"><h2>Related records</h2><p v-if="loadingRelated" class="small muted" role="status">Finding related records…</p>
            <p v-else-if="relatedError" class="small muted">Related records are temporarily unavailable.</p>
            <p v-else-if="!related.length" class="small muted">No related records available.</p>
            <ul v-else class="rowlist"><li v-for="item in related" :key="item.achievementId">
              <RouterLink :to="{name:'record',params:{id:item.achievementId},query:{from:back}}">{{item.title}}</RouterLink>
              <p v-if="explanations[item.achievementId]?.length" class="small muted">{{explanations[item.achievementId]?.join(' · ')}}</p>
            </li></ul>
          </section>
        </aside>
      </div>
    </template>
  </div>
</template>
