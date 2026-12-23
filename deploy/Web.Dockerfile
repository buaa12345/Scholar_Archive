ARG APP_SOURCE=build
FROM node:24-alpine AS build
WORKDIR /work/web
COPY web/package.json web/package-lock.json ./
RUN npm ci --replace-registry-host=always --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM scratch AS packaged
COPY site/ /work/web/dist/

FROM ${APP_SOURCE} AS selected
FROM nginxinc/nginx-unprivileged:1.28-alpine
COPY deploy/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=selected /work/web/dist/ /usr/share/nginx/html/
EXPOSE 8080
