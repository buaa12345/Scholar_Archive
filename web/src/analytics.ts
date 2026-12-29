import type {Page} from './api'

export interface Snapshot {
  asOf:string;dataVersion:string;classificationVersion:string;algorithmVersion:string;dataScope:string;stale?:boolean
}
export interface YearCount {year:number;count:number}
export interface Rank {
  rank:number;name:string;fieldId?:string;institutionId?:string;achievementCount:number;
  paperCitationCount:number;byType:{type:string;count:number}[];trend:YearCount[]
}
export interface Dashboard extends Snapshot {
  paperCoverage?:{total:number;citations:number;abstracts:number;affiliations:number;linkedAuthors:number}|null
  authorMentions?:number;sources?:{key:string;count:number}[];achievementCount:number;scholarCount:number;institutionCount:number;paperCitationCount:number;
  fieldAssignments:number;institutionAssignments:number;undatedCount:number;
  byType:{type:string;count:number}[];byYear:YearCount[];fields:Page<Rank>;institutions:Page<Rank>
}
export interface Change {
  previousCount:number;currentCount:number;previousShare:number;currentShare:number;
  delta:number|null;growthPercent:number|null;comparison:string
}
export interface Window {
  yearFrom:number;yearTo:number;achievementCount:number;paperCount:number;sources:string[];classificationVersions:string[];ruleVersions:string[]
}
export interface HotTopics extends Snapshot {
  comparison:string;previousWindow:Window;currentWindow:Window;
  fields:(Change&{fieldId:string;name:string})[];topics:(Change&{text:string;trend:YearCount[];previousTrend:YearCount[]})[];
  cooccurrences:{first:string;second:string;count:number}[]
}
export interface Node {scholarId:string;name:string;institutionName?:string|null;weight:number;degree:number;degreeCentrality:number;communityId:string}
export interface Edge {sourceScholarId:string;targetScholarId:string;weight:number}
export interface Network extends Snapshot {nodes:Node[];edges:Edge[];nodeTotal:number;edgeTotal:number;truncated:boolean}
export const percent=(ratio:number)=>new Intl.NumberFormat('en',{maximumFractionDigits:1,style:'percent'}).format(ratio)
