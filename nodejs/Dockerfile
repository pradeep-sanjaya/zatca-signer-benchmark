# syntax=docker/dockerfile:1
# ---- deps: production node_modules only ----
FROM docker.io/library/node:24-alpine AS deps
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --no-audit --no-fund

# ---- runtime: Node 24 on Alpine (runs the TypeScript directly via type stripping) ----
FROM docker.io/library/node:24-alpine
WORKDIR /app
COPY --from=deps /app/node_modules node_modules
COPY package.json ./
COPY src src
USER node
# ZATCA_WORKERS: processes (node:cluster); set it to the container's CPU limit.
ENV NODE_ENV=production \
    PORT=8080 \
    ZATCA_WORKERS=2 \
    ZATCA_DEVICE_CERT_PATH=/keys/cert.pem \
    ZATCA_DEVICE_KEY_PATH=/keys/private-key.pem
EXPOSE 8080
ENTRYPOINT ["node", "src/server.ts"]
