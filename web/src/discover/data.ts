import {ref,shallowRef,watch,type WatchSource} from 'vue'
import {api,qs,type RecordItem,type SearchPage} from '../api'
import {message} from '../workflow'
import type {YearCount} from '../analytics'

export const full=import.meta.env.VITE_FULL_INDEX==='1'
export const fmt=(n:number)=>n.toLocaleString('en-US')
export const clean=(s:string)=>s.trim().replace(/\s+/g,' ')
export const text=(s:unknown)=>typeof s==='string'?clean(s):''
export const topicOK=(s:string)=>/[\p{L}\p{N}]/u.test(s)&&s.length<=90
export const sameTopic=(a:string,b:string)=>clean(a).toLowerCase()===clean(b).toLowerCase()
export const searchLink=(q:string,year?:number)=>'/search'+qs({q,types:'PAPER',yearFrom:year,yearTo:year})
export const galaxyLink=(id:string)=>'/discover/galaxy'+qs({id})
export interface Timeline {
  byYear:YearCount[]; total:number; asOf?:string; dataVersion?:string; sample?:number
}
export interface Graph {
  center:RecordItem; items:RecordItem[]
  explanations?:{achievementId:string;reasons:string[]}[]
}
export function papers(q:string,signal:AbortSignal,options:Record<string,unknown>={}){
  return api<SearchPage>('/search/achievements'+qs({q,types:'PAPER',pageSize:20,includeFacets:false,...options}),{public:true,signal})
}
export async function timeline(q:string,signal:AbortSignal):Promise<Timeline>{
  if(full)return api<Timeline>('/discovery/timeline'+qs({q}),{public:true,signal})
  if(!q){
    const stats=await api<{byYear:YearCount[];achievementCount:number;asOf:string}>('/stats/overview?types=PAPER',{public:true,signal})
    return {byYear:stats.byYear.filter(x=>x.year>=1000&&x.year<=2100),total:stats.achievementCount,asOf:stats.asOf}
  }
  // The portable catalog has no keyword histogram. Keep the sample explicit and bounded.
  const page=await papers(q,signal,{pageSize:100})
  const counts=new Map<number,number>()
  for(const row of page.list){
    if(row.year&&row.year>=1000&&row.year<=2100)counts.set(row.year,(counts.get(row.year)??0)+1)
  }
  return {byYear:[...counts].sort(([a],[b])=>a-b).map(([year,count])=>({year,count})),
    total:page.total,sample:page.total>page.list.length?page.list.length:undefined,asOf:page.dataUpdatedAt??undefined}
}
export async function neighborhood(id:string,signal:AbortSignal,simulated=false,allTypes=false):Promise<Graph>{
  const options={signal,public:true}
  if(full&&!simulated)return api<Graph>('/discovery/galaxy'+qs({id}),options)
  const path='/achievements/'+encodeURIComponent(id)
  const center=await api<RecordItem>(path,options)
  if(center.type!=='PAPER')throw Error('Choose a paper to start a map.')
  const related=await api<Omit<Graph,'center'>>(path+'/related?limit=20',options)
  return {...related,center,items:related.items.filter(x=>(allTypes||x.type==='PAPER')&&x.achievementId!==id)}
}
export const mapLink=(r:RecordItem)=>galaxyLink(r.achievementId)+(full&&r.isSimulated?'&sample=1':'')

// Cancel stale requests on navigation and while dragging a timeline.
export function useQuery<T>(key:WatchSource<string>,load:(signal:AbortSignal)=>Promise<T>,delay=0){
  const data=shallowRef<T>(),busy=ref(false),error=ref(''),attempt=ref(0)
  watch([key,attempt],([value],_,onCleanup)=>{
    data.value=undefined;error.value='';busy.value=!!value
    if(!value)return
    const ctl=new AbortController()
    const timer=setTimeout(async()=>{
      try{
        const result=await load(ctl.signal)
        if(!ctl.signal.aborted)data.value=result
      }catch(e){if(!ctl.signal.aborted)error.value=message(e)}
      finally{if(!ctl.signal.aborted)busy.value=false}
    },delay)
    onCleanup(()=>{clearTimeout(timer);ctl.abort()})
  },{immediate:true})
  return {data,busy,error,retry:()=>attempt.value++}
}
const stop=new Set('a an and as at by for from in into of on or the to with via using based study research approach analysis toward through'.split(' '))
export function words(s:string){
  return [...new Set((s.toLowerCase().match(/[\p{L}\p{N}]+/gu)??[]).filter(w=>w.length>2&&!stop.has(w)&&/\p{L}/u.test(w)))]
}
export function titleTerms(rows:RecordItem[],q:string){
  const ignored=words(q),count=new Map<string,number>()
  for(const r of rows)for(const term of words(r.title)){
    if(!ignored.includes(term))count.set(term,(count.get(term)??0)+1)
  }
  return [...count].sort((a,b)=>b[1]-a[1]||a[0].localeCompare(b[0])).slice(0,7)
}
