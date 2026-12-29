import {api, referenceName} from './api'
import type {Page, RecordItem, RecordType, Reference} from './api'

export const recordTypes:Record<RecordType,string>={PAPER:'Paper',PATENT:'Patent',PROJECT:'Research project',AWARD:'Award'}
export const typeLabel=(key:string)=>recordTypes[key as RecordType]??key
export const sourceLabel=(name:string)=>name==='课程模拟数据'?'Course sample data':name
export const label=(key:string)=>key.toLowerCase().replaceAll('_',' ').replace(/^./,letter=>letter.toUpperCase())

type DetailField={key:string; label:string; type?:'date'|'number'|'keywords'}
export const detailFields:Record<RecordType,DetailField[]>={
  PAPER:[{key:'doi',label:'DOI'},{key:'journalOrConference',label:'Journal or conference'},
    {key:'publicationYear',label:'Publication year',type:'number'},{key:'publicationDate',label:'Publication date'},{key:'volume',label:'Volume'},{key:'issue',label:'Issue'},
    {key:'pages',label:'Pages'},{key:'citationCount',label:'Citations',type:'number'},{key:'keywords',label:'Keywords',type:'keywords'}],
  PATENT:[{key:'patentNumber',label:'Patent number'},{key:'publicationNumber',label:'Publication number'},{key:'jurisdiction',label:'Jurisdiction'},
    {key:'publicationDate',label:'Publication date'},{key:'applicationDate',label:'Application date',type:'date'},
    {key:'authorizationDate',label:'Authorization date',type:'date'},{key:'status',label:'Patent status'}],
  PROJECT:[{key:'projectNumber',label:'Project number'},{key:'fundingSource',label:'Funding source'},
    {key:'fundingAmount',label:'Funding amount'},{key:'currency',label:'Currency'},{key:'status',label:'Project status'},
    {key:'startDate',label:'Start date',type:'date'},{key:'endDate',label:'End date',type:'date'}],
  AWARD:[{key:'awardName',label:'Award name'},{key:'awardNumber',label:'Award number'},{key:'awardingBody',label:'Awarding body'},
    {key:'awardLevel',label:'Award level'},{key:'awardDate',label:'Award date',type:'date'}],
}
export const typeKey=(type:string)=>type.toLowerCase() as 'paper'|'patent'|'project'|'award'
export const defaultRoles:Record<RecordType,string>={PAPER:'AUTHOR',PATENT:'INVENTOR',PROJECT:'PROJECT_MEMBER',AWARD:'AWARD_RECIPIENT'}
export const recordRoles:Record<RecordType,string[]>={PAPER:['AUTHOR'],PATENT:['INVENTOR'],PROJECT:['PROJECT_LEADER','PROJECT_MEMBER'],AWARD:['AWARD_RECIPIENT']}
export function citation(record:RecordItem){
  const details=record[typeKey(record.type)]
  const venue=details?.journalOrConference??details?.patentNumber??details?.projectNumber??details?.awardName
  const doi=record.paper?.doi
  return [record.authors?.map(author=>author.name).join(', '),record.year?`(${record.year})`:null,record.title,
    venue,doi?`DOI: ${doi}`:externalLink(record.source?.recordUrl)].filter(Boolean).join('. ')
}
export function externalLink(url?:string|null){
  try{const link=new URL(url??'');return link.protocol==='https:'&&!link.username&&!link.password?link.href:null}
  catch{return null}
}
export function fieldChoices(tree:Reference[],depth=0):{value:string; label:string}[]{
  return tree.flatMap(field=>[{value:field.fieldId??'',label:'\u00a0\u00a0'.repeat(depth)+referenceName(field)},...fieldChoices(field.children??[],depth+1)])
}
export async function catalogOptions(signal?:AbortSignal,workflow=false){
  const demoCatalog=workflow&&import.meta.env.VITE_WORKFLOW_DEMO==='1'
  const [fields,institutions]=await Promise.all([
    api<{list:Reference[]}>('/fields?includeChildren=true',{signal,demoCatalog}),
    api<Page<Reference>>('/institutions?pageSize=100',{signal,demoCatalog}),
  ])
  return {fields:fieldChoices(fields.list),institutions:institutions.list}
}
