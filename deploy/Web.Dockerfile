FROM node:24-alpine AS build
WORKDIR /work/web
COPY web/package.json ./
RUN npm install --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.28-alpine
COPY deploy/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /work/web/dist/ /usr/share/nginx/html/
EXPOSE 8080
