# major version of the repo-root .nvmrc
# pinned by digest for reproducible builds; Dependabot (docker) proposes updates
FROM node:26-alpine3.24@sha256:6bd9ab43c0ec0190ca7b2d193906cb8b7edf6e7f4afa43ddeccd6452710bffb5 AS build
WORKDIR /app

# manifests first: the npm ci layer is reused until a dependency changes, not on every source edit
COPY package.json package-lock.json ./
COPY module/web/package.json module/web/package.json
COPY module/lib/uliss-design-system/package.json module/lib/uliss-design-system/package.json
RUN npm ci

COPY module/web module/web
COPY module/lib/uliss-design-system module/lib/uliss-design-system
RUN npm run build -w @uliss/web

FROM nginx:1.31.10-alpine@sha256:7fc0fb4af7bf006aeb31aea88069976060f8f0a0a86b667126742cc17f4e31ae
# Alpine fixes land before a new nginx image; the layer refreshes when this file or the digest changes
RUN apk upgrade --no-cache
# the image entrypoint renders /etc/nginx/templates/*.template into /etc/nginx/conf.d/
ENV WEB_CANONICAL_HOST=uliss.home
ENV WEB_AUTH_HOST=auth.uliss.home
ENV NGINX_ENVSUBST_FILTER=^WEB_
COPY module/web/nginx/http/default.conf.template /etc/nginx/templates/default.conf.template
# compose selects these with NGINX_ENVSUBST_TEMPLATE_DIR=/etc/nginx/templates-tls
COPY module/web/nginx/tls/default.conf.template /etc/nginx/templates-tls/default.conf.template
COPY module/web/nginx/uliss-app.conf /etc/nginx/snippets/uliss-app.conf
COPY --from=build /app/module/web/dist /usr/share/nginx/html