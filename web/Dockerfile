FROM node:22-bookworm-slim AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
RUN npm run build && npm prune --omit=dev

FROM node:22-bookworm-slim
WORKDIR /app
ENV HOST=0.0.0.0 CORE_API_URL=http://core:9000 ADB_SERVER_SOCKET=tcp:core:5037
COPY --from=build /app/node_modules ./node_modules
COPY --from=build /app/dist ./dist
COPY *.mjs ./
COPY --from=build /app/scrcpy-server ./
USER node
EXPOSE 8080
CMD ["node", "server.mjs"]
