import {ref} from 'vue'

export interface Account {accountId:string; username:string; email?:string|null; roles:string[]; permissions:string[]; authorizedPortalIds?:string[]}
export interface Token {accessToken:string; refreshToken?:string; expiresIn?:number}
interface Envelope<T>{code:number;msg:string;data:T;traceId:string}
export interface Page<T>{list:T[];total:number;page:number;pageSize:number}
export interface Reference {fieldId?:string; institutionId?:string; name:string; children?:Reference[]}
export interface Researcher{
  scholarId:string;name:string;title?:string|null;orcid?:string|null;institutions:Reference[];fields:Reference[];
  bindingStatus?:string;portal?:{portalId:string;bindingStatus:string}|null;
  biography?:string;achievementCounts?:Record<string,number>;
  viewerContext?:{canClaim?:boolean;canManage?:boolean;activeClaimId?:string|null}|null
}
export type RecordType='PAPER'|'PATENT'|'PROJECT'|'AWARD'
export interface Author {name:string;scholarId?:string|null;authorOrder?:number;order?:number;contributorRole?:string;correspondingAuthor?:boolean}
export interface RecordItem {
  achievementId:string;type:string;title:string;year?:number;abstractText?:string;
  authors?:Author[];institutions?:Reference[];fields?:Reference[];
  source?:{name?:string;recordUrl?:string|null;collectedAt?:string};updatedAt?:string;citationCount?:number|null;version?:number;
  paper?:Record<string,unknown>;patent?:Record<string,unknown>;project?:Record<string,unknown>;award?:Record<string,unknown>;
  hiddenOnProfile?:boolean;
  isSimulated?:boolean;datePrecision?:Record<string,string>;
}
export interface Bucket {key:string;label:string;count:number}
export interface SearchPage extends Page<RecordItem>{facets?:Record<string,Bucket[]>|null;dataUpdatedAt?:string|null}
export interface Job {
  taskId:string;sourceId:string;sourceName?:string;mode?:string;status:string;phase:string;progress:number|null;version:number;
  createdAt?:string;fetchedCount?:number;processedCount?:number;acceptedCount?:number;indexedCount?:number;quarantinedCount?:number;errorCode?:string;
  allowedActions?:string[];
  insertedCount?:number;updatedCount?:number;linkedCount?:number;unchangedCount?:number;staleCount?:number;
  filteredCount?:number;reviewCount?:number;fetchBatches?:number;governBatch?:number;truncated?:boolean;hasBacklog?:boolean;
  checkpoint?:{batchNo:number;fetchedBatches?:number;records?:number;savedAt:string};
}
export interface CrawlTaskSummary {
  runningCount:number;completedTodayCount:number;attentionCount:number;indexedTodayCount:number;backlogCount?:number;summaryAsOf:string;
}
export interface CrawlTaskPage extends Page<Job>{summary?:CrawlTaskSummary}
export interface Source {sourceId:string;name:string;accessMode:string;enabled:boolean;supportedTypes:string[];licenseSummary?:string;available?:boolean}
export interface Diagnostic {category:string;errorCode?:string;response?:{httpStatus?:number;contentType?:string};endpoint?:string;
  checks?:{key:string;status:string}[];allowedAlternativeSourceIds?:string[];canRetry?:boolean}

const load=()=>{try{return JSON.parse(sessionStorage.getItem('asap-session')??'null') as Token|null}catch{return null}};
const tokens=ref<Token|null>(load())
export const current=ref<Account|null>(null)
const save=(t:Token|null)=>{tokens.value=t;if(t)sessionStorage.setItem('asap-session',JSON.stringify(t));else sessionStorage.removeItem('asap-session')}
let refresh:Promise<void>|null=null

export async function api<T=unknown>(path:string, options:{method?:string;body?:unknown;idem?:string;public?:boolean;signal?:AbortSignal}={},retried=false):Promise<T>{
  const headers:Record<string,string>={'X-Trace-Id':crypto.randomUUID()}
  if(tokens.value&&!options.public)headers.Authorization='Bearer '+tokens.value.accessToken
  if(options.idem)headers['Idempotency-Key']=options.idem
  if(options.body!==undefined&&!(options.body instanceof FormData))headers['Content-Type']='application/json'
  const r=await fetch('/api/v1'+path,{method:options.method??'GET',headers,signal:options.signal,body:options.body instanceof FormData?options.body:
    options.body===undefined?undefined:JSON.stringify(options.body)})
  if(r.status===401&&!options.public&&!retried&&tokens.value?.refreshToken){
    if(!refresh){
      const renewal=tokens.value.refreshToken
      refresh=api<Token>('/auth/refresh',{method:'POST',body:{refreshToken:renewal},public:true})
        .then(t=>save(t)).catch(e=>{save(null);current.value=null;throw e}).finally(()=>{refresh=null})
    }
    await refresh
    return api<T>(path,options,true)
  }
  if(r.status===204)return undefined as T
  const out:Envelope<T>=await r.json().catch(()=>({code:r.status,msg:'The Java service returned a non-JSON response.',data:null,traceId:''}))
  if(!r.ok||out.code!==0)throw Error(out.msg+(out.traceId?' ('+out.traceId+')':''))
  return out.data
}
export async function loadAccount(){if(tokens.value)try{current.value=await api<Account>('/auth/me')}catch{save(null);current.value=null}}
let initialAccount:Promise<void>|undefined
export function initializeAccount(){return initialAccount??=loadAccount()}
export async function login(username:string,password:string){save(await api<Token>('/auth/login',{method:'POST',body:{username,password},public:true}));await loadAccount()}
export async function logout(){try{await api('/auth/logout',{method:'POST'})}finally{save(null);current.value=null}}
export function qs(input:Record<string,unknown>){
  const q=new URLSearchParams()
  for(const [k,v] of Object.entries(input))if(v!=null&&v!==''){
    if(Array.isArray(v))v.forEach(item=>q.append(k,String(item)))
    else q.set(k,String(v))
  }
  const s=q.toString();return s?'?'+s:''
}
const aliases:Record<string,string>={I001:'Example University',I002:'Open Research Institute',F08:'Engineering and Information Science',F0812:'Computer Science and Technology',F0830:'Environmental Science and Engineering','F-OTHER':'Other'}
export const referenceName=(item:Reference)=>aliases[item.fieldId??item.institutionId??'']??item.name
export const referenceNames=(v?:Reference[])=>v?.map(referenceName).join(', ')||'—'
