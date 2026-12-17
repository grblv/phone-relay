# Builds the receiver's app package: receiver.mjs, provision.mjs and the
# dashboard's web/. src/tailnet/deploy/package.sh exports it with the base image
# from src/tailnet/deploy/base-image; the receiver host builds the runtime image
# from src/tailnet/deploy/runtime.Containerfile on the same base. See
# src/tailnet/README.md, "Receiver image". The base must stay on Node >=24.12.
ARG BASE_IMAGE

FROM ${BASE_IMAGE} AS build
WORKDIR /src
COPY package.json package-lock.json tsconfig.json ./
COPY src/web/package.json src/web/
COPY src/tailnet/package.json src/tailnet/
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY src/web src/web
COPY src/tailnet src/tailnet
RUN npm run build --workspace @phone-relay/web
RUN npm run bundle --workspace @phone-relay/tailnet

FROM scratch AS package
COPY --from=build /src/src/tailnet/dist/receiver.mjs /src/src/tailnet/dist/provision.mjs /
COPY --from=build /src/src/web/dist /web
