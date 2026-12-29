<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api,referenceName} from './api'
import type {Author,RecordItem,RecordType,Reference} from './api'
import {catalogOptions,defaultRoles,detailFields,externalLink,label,recordRoles,recordTypes,typeKey,typeLabel} from './catalog'
import type {ChangeRequest,OwnedProfile} from './changes'
import EvidenceFiles from './EvidenceFiles.vue'
import {message,useMutation} from './workflow'
import type {Material} from './workflow'

const route=useRoute(),router=useRouter()
const existing=ref<ChangeRequest|null>(null),record=ref<RecordItem|null>(null),profiles=ref<OwnedProfile[]>([]),owner=ref(''),kind=ref<RecordType>('PAPER')
const title=ref(''),year=ref(''),abstractText=ref(''),sourceUrl=ref(''),statement=ref('')
const detail=ref<Record<string,string|number>>({}),authors=ref<Author[]>([]),materials=ref<Material[]>([]),institutionIds=ref<string[]>([]),fieldIds=ref<string[]>([])
const fields=ref<{value:string;label:string}[]>([]),institutions=ref<Reference[]>([]),displayId=ref('')
const loading=ref(false),loadError=ref(''),uploading=ref(false)
const {busy,error,run,write}=useMutation()
const correction=computed(()=>!!record.value)
const editableFields=computed(()=>detailFields[kind.value].filter(field=>field.key!=='publicationYear'))
const eligible=computed(()=>record.value?profiles.value.filter(profile=>record.value?.authors?.some(author=>author.scholarId===profile.scholarId)):profiles.value)
const recordValue=(key:string)=>record.value?.[typeKey(kind.value)]?.[key]

// A returned patch can explicitly clear a field. Only omitted keys inherit the published value.
function proposed(patch:Record<string,unknown>|undefined,key:string,fallback:unknown){
  return patch&&Object.hasOwn(patch,key)?patch[key]:fallback
}
function fill(saved?:ChangeRequest){
  const patch=saved?.changeContent??{},rec=record.value
  const proposedDetails=patch[typeKey(kind.value)] as Record<string,unknown>|undefined
  title.value=String(patch.title??rec?.title??'')
  year.value=String(patch.year??proposedDetails?.publicationYear??rec?.year??rec?.paper?.publicationYear??'')
  abstractText.value=String(proposed(patch,'abstractText',rec?.abstractText)??'')
  sourceUrl.value=String(proposed(patch.source as Record<string,unknown>|undefined,'recordUrl',rec?.source?.recordUrl)??'')
  statement.value=saved?.statement??'';materials.value=saved?.materials??[]
  authors.value=((patch.authors as Author[]|undefined)??rec?.authors??[]).map(a=>({...a}))
  institutionIds.value=((patch.institutions as Reference[]|undefined)??rec?.institutions??[]).flatMap(item=>item.institutionId?[item.institutionId]:[])
  fieldIds.value=((patch.fields as Reference[]|undefined)??rec?.fields??[]).flatMap(item=>item.fieldId?[item.fieldId]:[])
  detail.value=Object.fromEntries(editableFields.value.map(field=>{
    const initial=proposed(proposedDetails,field.key,recordValue(field.key))
    return [field.key,Array.isArray(initial)?initial.join(', '):String(initial??'')]
  }))
}
watch(()=>route.fullPath,async(_path,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  const options={signal:ctl.signal}
  loading.value=true;loadError.value='';existing.value=null;record.value=null;owner.value='';kind.value='PAPER';displayId.value=''
  try{
    const id=route.params.id?encodeURIComponent(String(route.params.id)):''
    const [owned,catalog,saved]=await Promise.all([api<{list:OwnedProfile[]}>('/profile-workspace',options),catalogOptions(ctl.signal),
      id?api<ChangeRequest>('/change-applications/'+id,options):Promise.resolve(undefined)])
    if(ctl.signal.aborted)return
    profiles.value=owned.list;fields.value=catalog.fields;institutions.value=catalog.institutions
    if(saved){
      if(!saved.allowedActions?.includes('RESUBMIT'))throw Error('This request is unavailable for resubmission.')
      existing.value=saved;displayId.value=saved.applicationId
    }
    const target=saved?saved.changeType==='CORRECTION'?saved.achievementId:null:route.query.achievementId
    if(typeof target==='string'&&target){
      const found=await api<RecordItem>('/achievements/'+encodeURIComponent(target),options)
      if(ctl.signal.aborted)return
      record.value=found
    }
    kind.value=(record.value?.type??saved?.achievementType??'PAPER') as RecordType
    const selected=String(saved?.scholarId??route.query.scholarId??'')
    owner.value=eligible.value.find(person=>person.scholarId===selected)?.scholarId??(eligible.value.length===1?eligible.value[0]!.scholarId:'')
    fill(saved)
  }catch(e){if(!ctl.signal.aborted)loadError.value=message(e)}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})

function changeOwner(){materials.value=[]}
function addAuthor(){authors.value.push({name:'',scholarId:null,contributorRole:defaultRoles[kind.value]})}
function addOwner(){
  const person=eligible.value.find(item=>item.scholarId===owner.value)
  if(person&&!authors.value.some(author=>author.scholarId===person.scholarId))authors.value.push({...person,contributorRole:defaultRoles[kind.value]})
}
function typeChanged(){
  detail.value={}
  for(const author of authors.value){author.contributorRole=defaultRoles[kind.value];author.correspondingAuthor=false}
}
function content(){
  const changes:Record<string,unknown>={}
  const before=record.value
  const specific:Record<string,unknown>={}
  for(const field of editableFields.value){
    const raw=String(detail.value[field.key]??'').trim()
    const old=recordValue(field.key)
    const oldInput=Array.isArray(old)?old.join(', '):String(old??'')
    if(raw===oldInput)continue
    if(field.type==='keywords')specific[field.key]=raw.split(',').map(value=>value.trim()).filter(Boolean)
    else if(field.type==='number'){
      if(raw)specific[field.key]=Number(raw)
      else if(field.key==='citationCount')specific[field.key]=null
      else if(oldInput)throw Error(`${field.label} requires a value.`)
    }else specific[field.key]=raw||null
  }
  if(kind.value==='PAPER'&&year.value&&Number(year.value)!==before?.year)specific.publicationYear=Number(year.value)
  if(Object.keys(specific).length)changes[typeKey(kind.value)]=specific
  if(title.value.trim()!==String(before?.title??''))changes.title=title.value.trim()
  if(abstractText.value.trim()!==String(before?.abstractText??''))changes.abstractText=abstractText.value.trim()||null
  if(year.value&&Number(year.value)!==before?.year)changes.year=Number(year.value)
  if(!year.value&&before?.year)throw Error('Enter the corrected record year.')
  if(sourceUrl.value.trim()!==String(before?.source?.recordUrl??'')){
    const recordUrl=sourceUrl.value.trim()?externalLink(sourceUrl.value.trim()):null
    if(sourceUrl.value.trim()&&!recordUrl)throw Error('Use an HTTPS address for the public source.')
    changes.source={...before?.source,recordUrl}
  }
  if(institutionIds.value.join()!==(before?.institutions??[]).map(i=>i.institutionId).join())changes.institutions=institutionIds.value.map(id=>({institutionId:id,name:institutions.value.find(i=>i.institutionId===id)?.name??id}))
  if(fieldIds.value.join()!==(before?.fields??[]).map(i=>i.fieldId).join())changes.fields=fieldIds.value.map(id=>({fieldId:id,name:fields.value.find(i=>i.value===id)?.label.trim()??id}))
  if(JSON.stringify(authors.value)!==JSON.stringify(before?.authors??[]))changes.authors=authors.value.map((a,i)=>({name:a.name.trim(),scholarId:a.scholarId?.trim()||null,
    authorOrder:i+1,contributorRole:a.contributorRole??defaultRoles[kind.value],correspondingAuthor:kind.value==='PAPER'&&!!a.correspondingAuthor}))
  return changes
}
function submit(){return run(async()=>{
  if(!owner.value)throw Error('Choose an authorized profile.')
  const patch=content(),materialIds=materials.value.map(item=>item.materialId)
  if(!Object.keys(patch).length)throw Error('Enter at least one metadata change.')
  if(!correction.value&&!patch[typeKey(kind.value)])throw Error('Complete at least one type-specific metadata field.')
  const body={changeContent:patch,materialIds,statement:statement.value.trim()}
  let saved:ChangeRequest
  if(existing.value){
    saved=await write('/change-applications/'+existing.value.applicationId,{...body,expectedVersion:existing.value.version,
      ...(record.value?{expectedAchievementVersion:record.value.version}:{})},'PUT')
  }else{
    saved=await write('/change-applications',{...body,scholarId:owner.value,achievementType:kind.value,changeType:correction.value?'CORRECTION':'CREATE',
      ...(record.value?{achievementId:record.value.achievementId,expectedVersion:record.value.version}:{})})
  }
  await router.push('/changes/'+saved.applicationId)
})}
</script>

<template>
  <div class="wrap">
    <div class="crumb"><RouterLink to="/changes">My record requests</RouterLink> / {{existing?'Resubmit':'New request'}}</div>
    <h1>{{existing?'Revise record request':correction?'Suggest a correction':'Add a research record'}}</h1>
    <p v-if="loading" class="load" role="status">Loading record details…</p>
    <p v-if="loadError||error" class="errorbox" role="alert">{{loadError||error}}</p>
    <p v-if="existing?.reviewComment" class="notice">Reviewer feedback · {{existing.reviewComment}}</p>
    <p v-if="record&&existing?.expectedAchievementVersion&&existing.expectedAchievementVersion!==record.version" class="notice">This record changed after your earlier request. Review the latest metadata before resubmitting.</p>
    <div v-if="!loading&&!loadError" class="rightgrid section-gap">
      <section>
        <p v-if="!eligible.length" class="notice">An approved profile associated with this request is required. <RouterLink to="/profile-claim">Start a profile claim</RouterLink></p>
        <form v-else class="compact-form" @submit.prevent="submit">
          <div class="field"><label for="change-profile">Profile</label><select id="change-profile" v-model="owner" required :disabled="!!existing" @change="changeOwner"><option value="">Select a profile</option>
            <option v-for="option in eligible" :key="option.scholarId" :value="option.scholarId">{{option.name}}</option></select></div>
          <div class="field"><label for="change-record-type">Record type</label><select id="change-record-type" v-model="kind" :disabled="correction||!!existing" @change="typeChanged">
            <option v-for="(name,id) in recordTypes" :key="id" :value="id">{{name}}</option></select></div>
          <label class="field">Title <input v-model="title" required maxlength="700"></label>
          <label class="field">{{kind==='PAPER'?'Publication year':'Record year'}} <input v-model="year" type="number" min="1000" max="2100"></label>
          <label class="field">Abstract <textarea v-model="abstractText" maxlength="10000" rows="4"></textarea></label>
          <label class="field">Public source URL <input v-model="sourceUrl" type="url" maxlength="1000"></label>
          <section class="section-gap"><h2>{{typeLabel(kind)}} metadata</h2><div class="two">
            <label v-for="field in editableFields" :key="field.key" class="field">{{field.label}}
              <input v-model="detail[field.key]" :type="field.type==='keywords'?'text':field.type??'text'" :min="field.type==='number'?0:undefined"
                :placeholder="field.type==='keywords'?'Separate keywords with commas':undefined"></label>
          </div></section>
          <label class="field">Institutions <select v-model="institutionIds" multiple size="3">
            <option v-for="item in institutions" :key="item.institutionId" :value="item.institutionId">{{referenceName(item)}}</option></select></label>
          <label class="field">Research fields <select v-model="fieldIds" multiple size="4">
            <option v-for="item in fields" :key="item.value" :value="item.value">{{item.label}}</option></select></label>
          <section class="section-gap"><h2>Contributors</h2>
            <p v-if="!authors.length&&!correction" class="small muted">Your selected profile is added automatically if you leave the contributor list empty.</p>
            <div class="action-box" v-for="(author,i) in authors" :key="i">
              <div class="two"><label class="field">Contributor name <input v-model="author.name" required maxlength="150"></label>
                <label class="field">Researcher ID (optional) <input v-model="author.scholarId" maxlength="256"></label></div>
              <div class="row"><label>Role <select v-model="author.contributorRole"><option :value="undefined" disabled>Select a role</option>
                <option v-for="role in recordRoles[kind]" :key="role" :value="role">{{label(role)}}</option></select></label>
                <label v-if="kind==='PAPER'"><input type="checkbox" v-model="author.correspondingAuthor"> Corresponding author</label>
                <button type="button" @click="authors.splice(i,1)">Remove contributor</button></div>
            </div>
            <div class="row"><button type="button" @click="addAuthor">Add contributor</button><button v-if="owner" type="button" @click="addOwner">Add my profile</button></div>
          </section>
          <section class="section-gap"><h2>Evidence and explanation</h2>
            <label class="field">Supporting statement <textarea v-model="statement" maxlength="2000" rows="3"></textarea></label>
            <EvidenceFiles v-if="owner" v-model="materials" :scholar-id="owner" editable @uploading="uploading=$event" />
          </section>
          <button class="primary pad-top" :disabled="busy||uploading">{{existing?'Resubmit for review':'Submit for review'}}</button>
        </form>
      </section>
      <aside><section class="card"><h2>Publication workflow</h2><p>A reviewer will compare the proposed metadata and supporting evidence before publishing.</p>
        <RouterLink v-if="displayId" :to="`/changes/${displayId}`">View the previous decision</RouterLink>
      </section></aside>
    </div>
  </div>
</template>
