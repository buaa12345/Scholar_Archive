import type {Researcher} from './api'
import type {Material} from './workflow'

export interface Claim {
  claimId:string;scholarId:string;scholarName:string;status:string;version:number;submittedAt:string;
  materials?:Material[];representativeAchievementIds?:string[];statement?:string;maskedEmail?:string;
  reviewComment?:string;reviewHistory?:{reviewId:string;decision:string;comment?:string;reviewedAt:string}[];
  appealDeadline?:string;appealCount?:number;allowedActions?:string[];emailVerified?:boolean;verifiedOrcid?:string|null;
}
export interface Draft extends Researcher {email:string;draftVersion:number;status:string;claimId?:string|null;claimVersion?:number|null}
export interface ClaimProgress {
  returnTo:string;scholarId:string;authorizationId:string;redirectUri:string;email:string;emailProof:string;
  materials:Material[];works:string[];statement:string;consent:boolean;orcidProof?:string;error?:string;
}
export const claimProgressKey='asap-orcid-claim'
export function claimProgress(){
  try{return JSON.parse(sessionStorage.getItem(claimProgressKey)??'null') as ClaimProgress|null}
  catch{return null}
}
