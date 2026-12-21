---
paths:
  - "k8s/**"
---

# Kubernetes

`k8s/deployment.yml` contains three resources applied with `kubectl apply -f k8s/deployment.yml`.
The Deployment also loads the Secret `event-manager-secrets` with `envFrom`. That Secret is
deliberately **not** in the manifest: it's created outside git, and `k8s/secrets.example.yml`
documents its keys and how to create it.

| Resource | Name | Notes |
|---|---|---|
| `Secret` (not in the manifest) | `event-manager-secrets` | `DB_PASSWORD`, `REDIS_PASSWORD`, `JWT_SECRET`, `PAYMENT_SERVICE_API_KEY`, and later `PAYMENT_SERVICE_WEBHOOK_SECRET`. Pods fail with `CreateContainerConfigError` until it exists |
| `ConfigMap` | `event-manager-config` | Non-sensitive config; host names are in-cluster service names |
| `Deployment` | `event-manager` | 3 replicas; rolling update with `maxUnavailable: 0`; container exposes both `http` (8080) and `grpc` (9091) ports |
| `Service` | `event-manager-service` | `LoadBalancer` with two named ports: `http` (80 → pod 8080, REST API + web UI) and `grpc` (9091 → pod 9091, this app's own gRPC API server — see grpc-api-server.md). Named ports are required once a `Service` exposes more than one. |

**Secrets.** Real values never go in git; a Kubernetes Secret is only base64-encoded. Until 2026-12-20
the manifest held the Secret with `JWT_SECRET` set to `application.yml`'s public dev default, so
any cluster deployed from it signed tokens with a known key. Re-applying the manifest would also
have overwritten real values with placeholders. Now:
- **Create it outside git.** Use `kubectl create secret generic ... --dry-run=client -o yaml |
  kubectl apply -f -` (dev or CI); the **External Secrets Operator** syncing from AWS Secrets
  Manager, GCP Secret Manager, Azure Key Vault or Vault (recommended for real clusters); or Sealed
  Secrets/SOPS. `k8s/secrets.example.yml` has the commands and an `ExternalSecret` example.
- **`JWT_SECRET`** is a new random value per environment (`openssl rand -hex 32`).
- **Restrict and encrypt.** Limit `get` on Secrets with RBAC, and turn on encryption at rest for
  etcd.
- **Restart after a change.** Environment variables are read at startup, so run `kubectl rollout
  restart deployment/event-manager`.

Resource sizing: 250m CPU / 512Mi memory requests; 1 CPU / 1Gi limits. Rolling update strategy keeps all 3 replicas live during a deploy (`maxUnavailable: 0`, `maxSurge: 1`).

Probes use the dedicated Spring Boot Kubernetes endpoints, both over HTTP on port 8080 (there is no
separate gRPC health check — a pod failing its HTTP readiness probe is removed from load balancing
for both the `http` and `grpc` Service ports together, since both come from the same container):
- **Readiness**: `/actuator/health/readiness` — checks datastores; pod removed from load balancing if unhealthy
- **Liveness**: `/actuator/health/liveness` — checks JVM only; does not restart pods on DB outage

The gRPC server binds `grpc-api.port` (default `9091`, see grpc-api-server.md); it is not
independently configured here — the `ConfigMap`/`Secret` only override the datastore/JWT settings
that differ per environment, and `grpc-api.enabled`/`grpc-api.port` are left at their
`application.yml` defaults. Set `GRPC_API_ENABLED`/`GRPC_API_PORT` in the `ConfigMap` if either
needs to be overridden per environment.

Update the `image:` field to your registry path before applying.
