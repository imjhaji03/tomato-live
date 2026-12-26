# Single-host deployment

The [production Compose file](compose.production.yaml) runs nginx, the Spring Boot application and PostgreSQL/PostGIS. Only nginx publishes a port. The defaults bind to loopback. These are operator instructions for a future authorized deployment.

## Local HTTPS rehearsal

1. Prepare an isolated, mode-600 environment file using [.env.example](.env.example) and the [local credential instructions](README.md#local-start). Use fresh, distinct DB passwords, a 64-hex-digit JWT key and a development payment secret for ordinary local runs. For the organizer acceptance check, use the organizer-provided value in the ignored environment file. Set `EVALUATION_MODE=true` only in the dedicated evaluation environment. Check shell overrides before starting. Docker administrators can inspect container environments.
2. Set `TLS_DIR` to a directory containing `fullchain.pem` and `privkey.pem`. Keep keys outside source control. For a temporary local certificate, run the following from the project root in a POSIX shell.

```sh
umask 077
mkdir -p target/tls
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost \
  -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' \
  -keyout target/tls/privkey.pem -out target/tls/fullchain.pem
export TLS_DIR=./target/tls
export HTTPS_BIND=127.0.0.1 HTTPS_PORT=8443
export ENV_FILE=.env
dc() { docker compose -p tomato-https --env-file "$ENV_FILE" -f compose.production.yaml "$@"; }
dc config -q && dc up -d --build --wait --wait-timeout 150
dc ps
curl --cacert target/tls/fullchain.pem https://127.0.0.1:8443/actuator/health
```

Use a locally trusted certificate for the browser and the loopback payment helper (`-Https -Port 8443`). Check `/docs` and `/v3/api-docs`. Use the [API examples](README.md#evaluation-and-test-login) to run the order lifecycle. Check an authenticated tracking stream for immediate snapshots and heartbeats. Run `dc down` to stop while retaining the database. Keep the project name and credentials stable for subsequent starts.

## AWS Lightsail and Cloudflare

1. On an authorized Linux instance with Docker Engine and Compose, allow space for image builds, the database and backups. Attach a [Lightsail static IPv4 address](https://docs.aws.amazon.com/lightsail/latest/userguide/understanding-static-ip-addresses-in-amazon-lightsail.html). Restrict SSH to administrator addresses. Allow origin HTTPS on TCP 443 only from the intended proxy networks. Keep 8080 and 5432 closed and check IPv6 separately.
2. Copy only the reviewed deliverables. Create a fresh restricted environment file outside the checkout. Set `ENV_FILE` to its absolute path. Use the same Compose function with a stable production project name in a fresh shell. Set `HTTPS_BIND=0.0.0.0`, `HTTPS_PORT=443` and an absolute `TLS_DIR` in that file. Install a valid certificate for the public hostname and its key. Configure a proxied Cloudflare DNS record and [Full (strict) TLS](https://developers.cloudflare.com/ssl/origin-configuration/ssl-modes/full-strict/). Bypass edge caching and transformations for API and tracking traffic. The [nginx proxy](docker/nginx.conf) disables [response buffering](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_buffering). Verify streaming through the edge.
3. Set the exact organizer `PAYMENT_WEBHOOK_SECRET` externally, preserving literal bytes. Set `CLOUDFLARE_ACCOUNT_ID` and a scoped `CLOUDFLARE_API_TOKEN` using [Workers AI REST setup](https://developers.cloudflare.com/workers-ai/get-started/rest-api/). Verify both support questions return `AI_TOOL_CALLS` and the expected tool names. Keep system time synchronized. The evaluation switch allows anonymous actor issuance. Enable it for evaluation only. Dispatch, batching, surge and rate limits are enabled with 30-second offers and a 60-second offline threshold.

   For the dedicated evaluation environment, set the following values. The production Compose file pins the dispatch, bonus and timeout settings. The environment controls actor issuance.

   ```dotenv
   EVALUATION_MODE=true
   DISPATCH_ENABLED=true
   BATCHING_ENABLED=true
   SURGE_ENABLED=true
   RATE_LIMIT_ENABLED=true
   OFFER_TIMEOUT_SECONDS=30
   RIDER_OFFLINE_TIMEOUT_SECONDS=60
   ```

4. Run the validation and startup commands above. From a private browser session verify the hostname, certificate, docs, actor generation, payment rejection and replay, dispatch, tracking and delivery. Check recovery after a restart. Never forward the signing secret or administrative credentials to clients.
5. Monitor external health, disk, certificate expiry and service health. Enable Docker on boot. Services restart unless stopped. Restrict Docker access and keep encrypted off-host PostgreSQL backups. Test restores separately before upgrades. Back up before Flyway migrations. Preserve the named volume and never use `down -v`. Database passwords require explicit database rotation on an initialized volume. Recreate affected services after secret changes and reload nginx after certificate renewal. This single host has no automatic failover.
