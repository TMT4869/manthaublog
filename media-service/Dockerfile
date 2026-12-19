# syntax=docker/dockerfile:1.7
# Production image: static binary on distroless (no shell), non-root.
# Local/e2e builds use Dockerfile.dev.
ARG GO_IMAGE=golang:1.27.5-alpine3.25
ARG RUNTIME_IMAGE=gcr.io/distroless/static-debian13:nonroot

FROM ${GO_IMAGE} AS build
WORKDIR /src
ENV CGO_ENABLED=0 GOOS=linux
COPY go.mod go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY . .
RUN --mount=type=cache,target=/go/pkg/mod \
    --mount=type=cache,target=/root/.cache/go-build \
    go build -mod=readonly -trimpath -ldflags="-s -w" -o /out/media-service . \
 && go build -mod=readonly -trimpath -ldflags="-s -w" -o /out/storage-admin ./cmd/storage-admin

FROM ${RUNTIME_IMAGE}
WORKDIR /app
COPY --from=build /out/ /app/
USER nonroot:nonroot
EXPOSE 8088
ENTRYPOINT ["/app/media-service"]
