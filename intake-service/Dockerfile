# intake-service (SPEC 6.8). Node runs the TypeScript directly, so there's no build step.
FROM node:24-slim AS deps
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev
# The embedding model goes into the image, so the service never downloads it at runtime.
COPY src ./src
RUN node src/download-model.ts

FROM node:24-slim
WORKDIR /app
ENV NODE_ENV=production
COPY --from=deps /app/node_modules ./node_modules
COPY package.json ./
COPY src ./src
COPY migrations ./migrations
COPY seed ./seed
# The prompts and output schemas, shared with intake-kotlin (SPEC 6.9).
COPY prompts ./prompts
# Answers for INTAKE_LLM=fake, which the drills use (SPEC 6.8).
COPY fixtures ./fixtures
USER node
EXPOSE 3000 3001
HEALTHCHECK --interval=5s --retries=30 CMD ["node", "-e", "fetch('http://127.0.0.1:3000/health').then(r => process.exit(r.ok ? 0 : 1), () => process.exit(1))"]
CMD ["node", "src/main.ts"]
