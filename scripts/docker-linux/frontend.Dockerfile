FROM node:20-alpine
WORKDIR /app
ENV NODE_ENV=production
ENV PORT=6001
ENV HOSTNAME=0.0.0.0
COPY . ./
EXPOSE 6001
CMD ["node", "server.js"]
