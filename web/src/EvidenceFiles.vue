<script setup lang="ts">
import {ref} from 'vue'
import {downloadEvidence, message, uploadEvidence} from './workflow'
import type {Material} from './workflow'

const props=defineProps<{scholarId:string;editable?:boolean;institution?:boolean}>()
const files=defineModel<Material[]>({required:true})
const emit=defineEmits<{uploading:[value:boolean]}>()
const busy=ref(false),error=ref('')

async function add(event:Event){
  const input=event.target as HTMLInputElement
  const file=input.files?.[0]
  if(!file||busy.value)return
  busy.value=true;emit('uploading',true);error.value=''
  try{files.value=[...files.value,await uploadEvidence(props.scholarId,file,props.institution?'INSTITUTION_PROOF':'OTHER')]}
  catch(e){error.value=message(e)}
  finally{busy.value=false;emit('uploading',false);input.value=''}
}
async function download(item:Material){
  error.value=''
  try{await downloadEvidence(item.materialId)}catch(e){error.value=message(e)}
}
</script>

<template>
  <div>
    <ul v-if="files.length" class="rowlist">
      <li v-for="item in files" :key="item.materialId" class="row">
        <button type="button" @click="download(item)">Download {{item.fileName}}</button>
        <button v-if="editable" type="button" :disabled="busy" :aria-label="`Remove ${item.fileName}`" @click="files=files.filter(other=>other.materialId!==item.materialId)">Remove</button>
      </li>
    </ul>
    <label v-if="editable" class="upload field">{{institution?'Upload evidence of affiliation':'Upload supporting evidence'}}
      <input type="file" accept="application/pdf,image/png,image/jpeg" :disabled="busy||files.length>=5" @change="add">
      <span class="small muted">PDF, JPEG or PNG, up to 10 MB per file.</span>
    </label>
    <p v-if="busy" class="load" role="status">Uploading evidence…</p>
    <p v-if="error" class="errorbox" role="alert">{{error}}</p>
  </div>
</template>
