import {ref} from 'vue'
import {api} from './api'

export function message(error:unknown){return error instanceof Error?error.message:'The request could not be completed.'}

export function useMutation(){
  const busy=ref(false),error=ref('')
  let previous='',key=''
  async function run(action:()=>Promise<void>){
    if(busy.value)return
    busy.value=true;error.value=''
    try{await action()}catch(e){error.value=message(e)}finally{busy.value=false}
  }
  async function write<T>(path:string,body:object,method='POST'){
    const fingerprint=JSON.stringify([path,method,body])
    if(fingerprint!==previous){key=crypto.randomUUID();previous=fingerprint}
    const data=await api<T>(path,{method,body,idem:key})
    previous=''
    return data
  }
  return {busy,error,run,write}
}

export async function uploadEvidence(scholarId:string,file:File,type='OTHER'){
  const body=new FormData()
  body.set('scholarId',scholarId);body.set('materialType',type);body.set('file',file)
  const uploaded=await api<Material>('/claim-materials',{method:'POST',body})
  return {...uploaded,materialType:uploaded.materialType??type}
}

export interface Material {materialId:string;fileName:string;materialType?:string}
export async function downloadEvidence(id:string){
  const {url}=await api<{url:string}>('/claim-materials/'+encodeURIComponent(id)+'/access')
  const target=new URL(url,location.origin)
  if(target.origin!==location.origin||!target.pathname.startsWith('/demo/materials/'))throw Error('Invalid download address.')
  location.assign(target.href)
}
