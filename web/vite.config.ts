import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const online={target:'http://127.0.0.1:4331',changeOrigin:false}
const search={target:'http://127.0.0.1:4332',changeOrigin:false}
const crawl={target:'http://127.0.0.1:4333',changeOrigin:false}
const proxy={
  '^/api/v1/(search/|achievements/)':search,
  '^/api/v1/(tasks/|admin/(crawl-tasks|data-sources|import-materials|governance-records))':crawl,
  '/api':online,
  '/demo':online,
  '/openapi.json':online,
}
export default defineConfig({
  plugins:[vue(),{name:'scholar-reference-callback',configureServer(server){
    server.middlewares.use((req,_res,next)=>{
      if(req.url?.startsWith('/auth/orcid/callback'))req.url=req.url.replace('/auth/orcid/callback','/reference/index.html')
      next()
    })
  }}],
  server:{host:'127.0.0.1',port:4320,strictPort:true,proxy},
  preview:{host:'127.0.0.1',port:4320,strictPort:true,proxy},
})
