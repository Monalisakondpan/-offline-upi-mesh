# CI/CD

`.github/workflows/ci.yml` runs on every push and pull request (free and unlimited on
public repositories).

```
push / PR
   │
   ▼
 test ─────────────────────┬──────────────────────────────┐
 mvnw verify:              │                              │
  • 65 tests               ▼                              ▼
  • real PG/Redis/Rabbit   image                          smoke
    (Testcontainers)       • multi-stage Docker build     • docker compose up (app, pg, redis, rabbitmq)
  • JaCoCo ≥ 70% lines     • push to ghcr.io (main only)  • health, login, 401 without token
  • reports uploaded       • Trivy CVE scan → Security    • k6: 20 encrypted payments/s for 30 s,
                                                            fails on any error, slow p95, or a payment
                                                            not settled once the queue drains
```

| Stage | What it proves |
|---|---|
| **test** | The code is correct: unit tests, integration tests on the real database engines, and the coverage gate. |
| **image** | It packages: the same `Dockerfile` that runs locally. On `main` the image is published as `ghcr.io/<owner>/offline-upi-mesh:latest` and `:<git-sha>`. |
| **smoke** | The *assembled system* works: containers start healthy, auth works, and payments settle under load. |

Docker layer caching (`type=gha`) and the Maven cache keep repeat runs fast.
`concurrency` cancels an older run when you push again to the same branch.

## Container image

- **Two stages**: Maven + JDK (859 MB) compiles; only a **JRE on Alpine** plus the app ships (440 MB as Docker Desktop reports it).
- **Layered jar**: dependencies, Spring Boot loader and app classes are separate
  Docker layers. A code change re-ships only the small app layer.
- Runs as a **non-root** user; `-XX:MaxRAMPercentage=75` sizes the heap from the
  container's memory limit; `ExitOnOutOfMemoryError` lets Docker restart it cleanly.
- `HEALTHCHECK` on `/actuator/health/liveness`.

## Supply chain

- **Dependabot** (`.github/dependabot.yml`) opens weekly PRs for Maven, Docker
  base images and GitHub Actions; each PR runs the whole pipeline.
- **Trivy** scans the image for known CVEs (HIGH/CRITICAL, fixable) and uploads the
  results to the repository's Security tab. It reports but does not block, because
  base-image CVEs often have no fix yet.
- No secrets in the repo: `JWT_SECRET` comes from the environment; the RSA key
  lives in a Docker volume (`keys/` and `.env` are git-ignored).

## Deploy (CD)

The pipeline delivers a tested, scanned image to a registry. Phase 4 deploys
it to Kubernetes (Docker Desktop's built-in cluster) with manifests in this repo.
