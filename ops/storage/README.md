# RustFS migration and rollback

This runbook targets a single local Docker Compose host, the current `media` bucket,
and public URLs `http://localhost:9000/media/{userID}/{filename}`. It does not
automatically execute a cutover. Never mount MinIO data into RustFS, purge RabbitMQ,
or run `docker compose down -v`. Keep the original volume and image throughout acceptance.

## 1. Preflight and capture rollback information

Run from the repository root in PowerShell. Identify the original Compose project
and MinIO container with `docker compose ls` and `docker ps -a`. Set `$project` to
that project and `$minioContainer` to its actual MinIO container name.

```powershell
$project = 'manthaublog' # replace with the original project name
$minioContainer = 'manthaublog-minio-1' # replace with the actual name
docker inspect --format '{{.Image}}' $minioContainer
docker inspect --format '{{range .Mounts}}{{println .Name .Destination}}{{end}}' $minioContainer
docker image inspect rustfs/rustfs:1.0.4
```

If the RustFS image is absent, explicitly pull `docker pull rustfs/rustfs:1.0.4`.
If that fails, stop; do not substitute `latest`. Record the existing MinIO image
ID/digest, volume name, credentials, old media-service image ID and configuration.
Preserve a tag for the existing media-service image, for example
`docker image tag <existing-image-id> manthaublog-media-service:pre-rustfs`, before
building the new image. Do not print credentials into logs or commit them.

Copy `migration.env.example` to `ops/storage/migration.env` (ignored by Git). Fill
in source MinIO credentials, destination RustFS credentials, and legacy image/volume
values from the inspection above. Source and destination bucket must both be `media`.
Keep source at port 9000 and destination at 19000 for the migration phase.

Update root `.env.local` (see the notes in root `.env`), retaining all unrelated values:
set `RUSTFS_ACCESS_KEY`, `RUSTFS_SECRET_KEY`, `S3_BUCKET=media`, and temporary
`RUSTFS_API_PORT=19000`, `RUSTFS_CONSOLE_PORT=19001`. Set matching `S3_*` values
in `media-service/.env.local`, including the internal endpoint `http://rustfs:9000` and
`MEDIA_PUBLIC_BASE_URL=http://localhost:9000/media`. Do not change existing secrets
without recording the old values for rollback.

Check free space on Docker's actual storage disk (Docker Desktop uses a VM disk;
host free space alone is not sufficient). Use an authenticated S3 inventory or
MinIO console to sum source sizes; reserve at least that much plus filesystem and
metadata overhead. Back up MinIO according to your existing procedure before proceeding.
The tool refuses buckets with enabled/suspended versioning or enabled Object Lock;
those require a version-aware migration outside this runbook.

## 2. Prepare the destination without interrupting MinIO

```powershell
docker compose --env-file .env.local -p $project config --quiet
docker compose --env-file .env.local -p $project build media-service storage-init
docker compose --env-file .env.local -p $project up -d rustfs
docker compose --env-file .env.local -p $project run --rm storage-init
```

Do not run unqualified `up` yet. Existing MinIO stays on 9000/9001; RustFS is on
19000/19001 with its new volume. `storage-init` is idempotent and applies public-read
policy; it never grants anonymous bucket listing or mutation. The root credentials
are used for local bootstrap; the application itself never creates buckets/policies.

## 3. Freeze writers, copy, and verify

Stop uploads/deletes and all other S3 writers. Stop media-service, which also stops
its RabbitMQ consumer. Wait until the container is fully stopped before inventorying.
In-flight unacknowledged RabbitMQ messages are requeued; keep the queue intact.

```powershell
docker compose --env-file .env.local -p $project stop media-service
docker compose --env-file .env.local -p $project ps -a media-service
Push-Location media-service
go run ./cmd/storage-admin migrate --env-file ../ops/storage/migration.env
if ($LASTEXITCODE -ne 0) { throw 'Migration failed; keep writers stopped' }
go run ./cmd/storage-admin verify --env-file ../ops/storage/migration.env
if ($LASTEXITCODE -ne 0) { throw 'Verification failed; do not cut over' }
Pop-Location
```

Inherited environment variables take precedence over the explicit env file: unset
stale `S3_*` / `SOURCE_S3_*` values first. The CLI does not implicitly load `.env`.
Commands fail closed on unsupported bucket configuration or unexpected API errors.
Migration streams current objects, preserves serving metadata/tags, and can be rerun.
It skips existing objects only after SHA-256 and length match. Verification reads
every object on both servers and requires identical key sets, sizes and SHA-256;
it never trusts ETag. Differences or read errors return a nonzero exit code.
Extra destination keys are reported, never automatically removed. Investigate them
before retrying. Keep writers frozen through verification and cutover.

## 4. Cut over and accept

```powershell
docker stop $minioContainer
docker compose --env-file .env.local -p $project stop rustfs
```

Change root `.env.local` ports to `9000` and `9001`; leave the RustFS volume unchanged.

```powershell
docker compose --env-file .env.local -p $project up -d rustfs
docker compose --env-file .env.local -p $project run --rm storage-init
```

Before reopening writes, GET several known old URLs at localhost:9000, compare
bytes, check image Content-Type, and verify that anonymous list/PUT/DELETE fail.
Old objects retain their original Content-Type, including any legacy
`application/octet-stream`; new uploads use image MIME. Check originals and variants.
If any check fails, roll back while writers are still frozen.

```powershell
docker compose --env-file .env.local -p $project up -d --no-deps media-service
docker compose -p $project logs --tail 100 rustfs media-service
```

Check upload response fields, original URL, generation of thumbnail/medium/large,
deletion, and draining of retained RabbitMQ messages. Restart RustFS and confirm
the same objects remain readable. Monitor storage errors and worker requeue loops.
Do not delete the old MinIO container/volume/image during acceptance.

## 5. Rollback

**Before reopening writes:** stop media-service and RustFS, restore the recorded
old media-service env/configuration and image tag, then start the existing MinIO
container with `docker start $minioContainer`. Start the old media-service image
with the provided override on the original Compose network:

```powershell
docker compose -p $project --env-file .env.local --env-file ops/storage/migration.env -f docker-compose.yml -f ops/storage/compose.rollback.yml up -d --no-deps --no-build --pull never media-service
```

The override removes the new init dependency and build instruction. Keep root
RustFS settings available for base-file interpolation; do not rebuild from new
source during rollback. `LEGACY_MEDIA_IMAGE` must reference the preserved old image.

If the MinIO container was removed, recreate only MinIO using its recorded image
and existing external volume:

```powershell
docker compose -p $project --env-file ops/storage/migration.env -f ops/storage/compose.legacy.yml up -d
```

This file uses `pull_policy: never`; it must not download a replacement image.

**After reopening writes:** freeze writers again. Inventory both stores and
reconcile new/changed objects AND deletions made on RustFS before restoring MinIO.
The migration tool never deletes objects and is not an automatic reverse-sync
solution. Merely switching endpoints can lose new uploads or resurrect deleted
images. Require operator sign-off on reconciliation before rollback.

## Validation

```powershell
Push-Location media-service
go test ./...
go build ./...
# Explicit opt-in; use a disposable RustFS deployment, never production credentials.
$env:RUSTFS_TEST_ENDPOINT = 'http://localhost:19000'
$env:RUSTFS_TEST_ACCESS_KEY = '<disposable-admin-key>'
$env:RUSTFS_TEST_SECRET_KEY = '<disposable-admin-secret>'
go test ./integration -v -count=1
Pop-Location
```

The integration suite creates unique test buckets and cleans up only those buckets.
It checks initialization, public policy, SDK operations and a synthetic migration.
Real-data acceptance still requires the maintenance-window steps above, restart
checks and RabbitMQ recovery. Single-node/single-drive is not fault tolerant;
moving to multi-drive later requires a new deployment and another S3 migration.

## Moving RustFS data to another disk

RustFS keeps objects in the Docker volume `rustfs_data` unless `RUSTFS_DATA_DIR`
is set in root `.env.local`. Media URLs do not contain the storage path, so posts
and the database need no change. Uploads and images are unavailable from step 2
until step 5.

1. Mount the new disk permanently (`/etc/fstab`) and create a dedicated, empty
   folder, for example `sudo mkdir -p /mnt/media/rustfs`. Do not point it at a
   shared folder: the mount uses `:Z`, which relabels it for SELinux.
2. Stop writers: `docker compose --env-file .env.local stop media-service rustfs`.
3. Copy the data, keeping ownership (RustFS runs as `10001`). Find the volume
   name with `docker volume ls`; it is prefixed by the Compose project:

   ```bash
   docker run --rm -v manthaublog_rustfs_data:/from -v /mnt/media/rustfs:/to:Z \
     alpine:3.21 cp -a /from/. /to/
   ```

4. Add `RUSTFS_DATA_DIR=/mnt/media/rustfs` to root `.env.local`.
5. `docker compose --env-file .env.local up -d`, then open a few existing images
   and upload a new one.
6. Keep the old volume until you are sure, then `docker volume rm manthaublog_rustfs_data`.

Rollback: remove `RUSTFS_DATA_DIR` and start again; the old volume is untouched.
Podman works the same way (`podman compose`, `podman volume ls`).
