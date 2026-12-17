# The receiver's runtime image. The receiver host builds it from the app package,
# offline, on the package manifest's digest-pinned base: the same base the
# package's build stage used. See src/tailnet/README.md, "Receiver image".
ARG BASE_IMAGE

FROM ${BASE_IMAGE}
WORKDIR /app
COPY receiver.mjs provision.mjs ./
COPY web ./web
# The configuration's databaseFile must be under /data and webDirectory /app/web.
# Inside the container the receiver binds all interfaces; publish only to host
# loopback (127.0.0.1:3000:3000).
ENV NODE_ENV=production \
    MIRROR_CONFIG=/config/config.json \
    MIRROR_BIND_HOST=0.0.0.0
# Shown in the dashboard's settings.
ARG COMMIT
ARG BUILT_AT
ENV MIRROR_COMMIT=${COMMIT} \
    MIRROR_BUILT_AT=${BUILT_AT}
USER node
EXPOSE 3000
ENTRYPOINT ["node", "/app/receiver.mjs"]
