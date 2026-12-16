FROM node:22-alpine
ARG APP_VERSION=1.0
ENV APP_VERSION=$APP_VERSION NODE_ENV=production
WORKDIR /app
COPY server.js .
USER node
EXPOSE 8080
CMD ["node", "server.js"]
