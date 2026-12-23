import type {Material} from './workflow'

export interface ChangeRequest {
  applicationId:string;scholarId:string;achievementId?:string|null;achievementType:string;
  changeType:'CREATE'|'CORRECTION';status:string;version:number;submittedAt:string;title?:string;
  changeContent?:Record<string,unknown>;reviewBaseContent?:Record<string,unknown>|null;
  statement?:string;reviewComment?:string;reviewSyncStatus?:string;expectedAchievementVersion?:number;
  indexSyncStatus?:string;
  materials?:Material[];allowedActions?:string[];
  reviewHistory?:{reviewId:string;decision:string;comment?:string;reviewedAt:string}[];
}
export interface OwnedProfile {scholarId:string;name:string}

export function changeStatus(item:ChangeRequest){
  if(item.reviewSyncStatus==='FAILED')return 'Returned after publication failed'
  if(item.status==='APPROVED'&&item.reviewSyncStatus==='PENDING')return 'Approved · publishing'
  if(item.status==='APPLIED'){
    if(item.indexSyncStatus==='PENDING')return 'Published · updating search'
    if(item.indexSyncStatus==='FAILED')return 'Published · search update failed'
    return 'Published'
  }
  if(item.status==='PENDING_REVIEW')return 'Pending review'
  if(item.status==='RETURNED')return 'Returned for changes'
  return item.status.charAt(0)+item.status.slice(1).toLowerCase()
}
