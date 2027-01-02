# Build from the repository root: docker build -f web/Dockerfile -t atlas/console .
# Node as NODE_VERSION in versions.env.
FROM node:26.15.1-alpine@sha256:5f34ae846dc28d3666d2929d94301a3cf79ca946c36f467525ee869dfb171e33 AS build
WORKDIR /src/web
# The package files first, so that a change to the code does not download the packages again.
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY contracts/openapi/ /src/contracts/openapi/
COPY web/ ./
# The account the page shows. Empty: the bank safeguarding account.
ARG VITE_ATLAS_ACCOUNT_ID
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.30.6-alpine-slim@sha256:5d8bb9437d74a600ec5dbf90c035451c724dc33eac8d3a71078f6f8612c345f6
COPY web/nginx.conf /etc/nginx/nginx.conf
COPY --from=build /src/web/dist /usr/share/nginx/html
USER 101:101
EXPOSE 8080
# Without the image's start scripts, which try to change the configuration.
ENTRYPOINT ["nginx", "-g", "daemon off;"]
CMD []
