import {kinds,randomSource,type Field,type Point,type Star} from './atlasModel'

export interface Region extends Point {field:Field; radius:number; stars:Star[]}
export interface Camera extends Point {zoom:number}
export interface Hit {region:Region; star?:Star}
const tau = Math.PI*2

// Leave room for the floating controls. Rotate the layout, never the text, on phones.
export function placeFields(fields:Field[],width:number,height:number):Region[] {
  const portrait = width < height*.93
  const sx = (width-16)/(portrait?700:1440)
  const sy = Math.max(height-(width<660?200:148),160)/(portrait?1440:700)
  const radius = Math.min(sx,sy)
  return fields.map(field=>({
    field,stars:field.stars, radius:field.radius*radius,
    x:width/2+((portrait?field.y:field.x)-(portrait?350:720))*sx,
    y:height/2-(width<660?19:0)+((portrait?field.x:field.y)-(portrait?720:350))*sy
  }))
}
export function project(r:Region,c:Camera):Region {
  return {...r,x:r.x*c.zoom+c.x,y:r.y*c.zoom+c.y,radius:r.radius*c.zoom}
}
export function pick(regions:Region[],p:Point,range:number):Hit|undefined {
  for(const region of regions) {
    if(!region.stars.length||Math.hypot(p.x-region.x,p.y-region.y)>region.radius)continue
    let star:Star|undefined
    for(const s of region.stars) {
      const d=Math.hypot(region.x+s.x*region.radius-p.x,region.y+s.y*region.radius-p.y)
      if(d<range){range=d;star=s}
    }
    return {region,star}
  }
}

type Ctx = CanvasRenderingContext2D
function glow(ctx:Ctx,x:number,y:number,r:number,color:string) {
  const g=ctx.createRadialGradient(x,y,0,x,y,r)
  g.addColorStop(0,color)
  g.addColorStop(1,color.slice(0,7)+'00')
  ctx.fillStyle=g
  ctx.fillRect(x-r,y-r,r*2,r*2)
}

// Reusable point sprites avoid rebuilding thousands of gradients on zoom.
function sprite(color:string) {
  const tile=document.createElement('canvas')
  tile.width=tile.height=48
  const ctx=tile.getContext('2d')!
  glow(ctx,24,24,24,color+'28')
  glow(ctx,24,24,11,color+'60')
  ctx.beginPath()
  ctx.arc(24,24,5,0,tau)
  ctx.fillStyle=color
  ctx.fill()
  ctx.fillStyle='#ffffffbb'
  ctx.fillRect(22,22,4,4)
  return tile
}

export function painter(canvas:HTMLCanvasElement) {
  const ctx=canvas.getContext('2d',{alpha:false})!
  const sprites=kinds.map(k=>sprite(k.color))
  const sky=document.createElement('canvas')
  let width=0,height=0
  function resize(w:number,h:number) {
    width=w; height=h
    const ratio=Math.min(window.devicePixelRatio||1,2,Math.sqrt(6500000/(w*h)))
    canvas.width=sky.width=Math.round(w*ratio)
    canvas.height=sky.height=Math.round(h*ratio)
    ctx.setTransform(ratio,0,0,ratio,0,0)
    const bg=sky.getContext('2d')!
    bg.scale(ratio,ratio)
    bg.fillStyle='#050913'
    bg.fillRect(0,0,w,h)
    glow(bg,w*.49,h*.52,w*.58,'#12346550')
    glow(bg,w*.18,h*.64,w*.35,'#083e472e')
    glow(bg,w*.88,h*.2,w*.3,'#54245921')
    const rng=randomSource(539)
    for(let i=0;i<Math.min(12000,w*h/240);i++){
      bg.globalAlpha=.1+.56*rng()
      const s=.4+Math.pow(rng(),4)*1.25
      bg.fillStyle=i%7?'#aecaf2':'#efd9ac'
      bg.fillRect(rng()*w,rng()*h,s,s)
    }
  }
  function paint(regions:Region[], zoom:number, selected?:Star,labels=true) {
    ctx.drawImage(sky,0,0,width,height)
    const magnification=Math.pow(zoom,.48)*(width<650 ? .72 : 1)
    for(const {x,y,radius,field,stars} of regions) {
      if(!stars.length||x+radius<0||x-radius>width||y+radius<0||y-radius>height)continue
      ctx.lineWidth=1
      ctx.strokeStyle='#81a7daba'
      ctx.setLineDash([4,4])
      ctx.beginPath()
      ctx.arc(x,y,radius,0,tau)
      ctx.stroke()
      ctx.setLineDash([])
      if(stars.length>100){
        const cluster=stars[0].cluster
        const grouped=stars.every(s=>s.cluster===cluster)
        const px=x+(grouped?cluster.x*radius:0),py=y+(grouped?cluster.y*radius:0)
        const size=grouped?cluster.radius*radius:radius
        const tint=kinds[stars[0].kind].color
        glow(ctx,px,py,size*.77,tint+'16')
        glow(ctx,px,py,size*.17,tint+'39')
      }
      ctx.globalAlpha=.87
      for(const star of stars){
        const px=x+star.x*radius, py=y+star.y*radius
        const r=star.size*magnification
        if(px<-20||py<-20||px>width+20||py>height+20)continue
        if(r<.97){
          ctx.fillStyle=kinds[star.kind].color
          ctx.fillRect(px-r*.8,py-r*.8,r*1.6,r*1.6)
        }else{
          ctx.drawImage(sprites[star.kind],px-r*4,py-r*4,r*8,r*8)
          if(star.size>2.28){
            ctx.fillStyle='#f5fbffae'
            ctx.fillRect(px-.4,py-r*2.6,.8,r*5.2)
            ctx.fillRect(px-r*2.6,py-.4,r*5.2,.8)
          }
        }
      }
      ctx.globalAlpha=1
      if(selected&&stars.includes(selected)){
        const s=selected
        ctx.beginPath()
        ctx.arc(x+s.x*radius,y+s.y*radius,Math.max(7,s.size*magnification+4),0,tau)
        ctx.strokeStyle='#fff'
        ctx.lineWidth=1.4
        ctx.stroke()
      }
      if(labels&&(radius>188||(radius>135&&regions.length===1))){
        ctx.font='500 12px "Segoe UI",sans-serif'
        ctx.textAlign='center'
        ctx.strokeStyle='#050913'
        ctx.lineWidth=4
        ctx.fillStyle='#e1efff'
        for(const c of field.clusters){
          if(!stars.some(s=>s.cluster===c))continue
          const u=x+c.x*radius, v=y+(c.y-c.radius*.68)*radius
          ctx.strokeText(c.topic,u,v)
          ctx.fillText(c.topic,u,v)
        }
      }
    }
  }
  return {resize,paint}
}
