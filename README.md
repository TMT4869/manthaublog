# manthaublog

A microservices-based blog platform where invited authors write posts, editors review and publish them, and readers keep a private library.

## Features

- OAuth2 login (Google, GitHub) and JWT-based session management
- Four roles: reader, author, editor, administrator; administrators appoint authors and editors
- Blog post authoring with review/approval workflow
- Private bookmarks and reading history, shared by all devices of a reader
- Full-text search with autocomplete suggestions
- Real-time in-app notifications of review decisions via WebSocket
- Media uploads with automatic image resizing (thumbnail / medium / large)
- Post view tracking and reading time analytics

## Tech Stack

| Layer | Technology |
|---|---|
| API Gateway | Go + Gin |
| Auth, User, Post, Search | Java 25 / Spring Boot 4 |
| Notification, Analytics, Media | Go + Gin |
| Message broker | RabbitMQ |
| Cache & Pub/Sub | Redis |
| Databases | PostgreSQL, MongoDB |
| Search | Elasticsearch |
| Object storage | RustFS 1.0.4 (S3-compatible, AWS SDK for Go v2) |
| Real-time | WebSocket + Redis Pub/Sub |
| Containerization | Docker + Docker Compose |

## Prerequisites

- Docker & Docker Compose
- Git

## Getting Started

### 1. Clone the repository

```bash
git clone <repo-url>
cd manthaublog
```

### 2. Configure environment variables

Each folder has a committed `.env` that only lists, as comments, the variables to set.
Real values go in `.env.local` next to it (ignored by Git). Create the root one and one per service:

```bash
for d in . api-gateway auth-service user-service post-service search-service \
         notification-service analytics-service media-service; do
  grep -E '^#   [A-Z_]+=' "$d/.env" | sed 's/^#   //; s/   <- .*//' > "$d/.env.local"
done
```

The lines marked `<- required` are secrets and come out empty: fill them in.

Set `INTERNAL_API_TOKEN` to a long random value in the root `.env.local` on any server: services then require it on calls between each other (blank leaves the internal API open).

At minimum, set these values in the root `.env.local`:

```env
POSTGRES_PASSWORD=your_postgres_password
RABBITMQ_DEFAULT_PASS=your_rabbitmq_password
RUSTFS_ACCESS_KEY=rustfsadmin
RUSTFS_SECRET_KEY=your_rustfs_secret
```

Then set service-specific secrets (OAuth2 client credentials, SMTP credentials, etc.) in each service's `.env.local` file. JWT verification uses the auth service JWKS endpoint; only `auth-service` needs a private signing key if you do not want an ephemeral development key.

Set `S3_ACCESS_KEY` and `S3_SECRET_KEY` in `media-service/.env.local` to the same
credentials as RustFS. Keep `S3_BUCKET` consistent in both env files. The internal
endpoint is `http://rustfs:9000`; `MEDIA_PUBLIC_BASE_URL=http://localhost:9000/media`
includes the bucket and is the browser-facing URL. Uploaded media live in the `rustfs_data` volume; to keep them on another disk, set `RUSTFS_DATA_DIR` (see the [runbook](ops/storage/README.md#moving-rustfs-data-to-another-disk)). Runtime credentials are explicit;
there is no fallback to a local AWS profile. Local Compose uses the same credentials
for bootstrap and runtime; separate least-privilege credentials are needed before
exposing this setup beyond a local machine.

**Existing MinIO installations:** do not run the new stack over the old deployment
until following the [storage migration runbook](ops/storage/README.md). The migration
is manual, preserves the old volume, and requires a media maintenance window.

### 3. Start all services

```bash
docker compose --env-file .env.local up --build
```

Docker Compose handles startup order automatically. Once all containers are healthy, the API Gateway is available at `http://localhost:8080`.

## Service Ports

| Service | Port |
|---|---|
| API Gateway | 8080 |
| Auth Service | 8081 |
| User Service | 8082 |
| Post Service | 8083 |
| Search Service | 8085 |
| Notification Service | 8086 |
| Analytics Service | 8087 |
| Media Service | 8088 |
| RabbitMQ Management UI | 15672 |
| RustFS S3 API (localhost only) | 9000 |
| RustFS Console (localhost only) | 9001 |

Compose waits for RustFS health and a successful `storage-init` before starting
media-service. Bootstrap creates the bucket and grants anonymous `GetObject` only;
listing, writing and deleting remain authenticated. Single-node/single-drive is
not HA and cannot be expanded in place into a multi-drive pool.

## Storage Validation

From `media-service`, run `go test ./...` and `go build ./...`. The RustFS
integration suite is opt-in and creates/deletes only uniquely named test buckets;
see the [runbook](ops/storage/README.md#validation). No test migrates the real media bucket.
