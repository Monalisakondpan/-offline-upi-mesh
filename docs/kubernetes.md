# Kubernetes

The same images that Docker Compose runs, deployed to Kubernetes with health
probes, rolling updates, disruption budgets and CPU autoscaling. It works on
Docker Desktop's built-in cluster, and CI deploys it to a throwaway
[kind](https://kind.sigs.k8s.io) cluster on every push.

## Run it

1. Docker Desktop → **Settings → Kubernetes → Enable Kubernetes** → *Apply & restart*. The first start downloads ~1 GB.
2. From the repo root (Git Bash on Windows):
   ```bash
   kubectl config use-context docker-desktop
   ./k8s/deploy.sh
   ```
   This builds the three images, installs **metrics-server** (the autoscaler needs it), creates the secrets once (a random JWT key and passwords, plus the bank's RSA keypair), applies `k8s/` and waits until every pod is ready.
3. Open **http://localhost:8090**. It's the same dashboard as the Compose stack on :8088. Both stacks can run at once, but they use separate databases.

To remove everything: `kubectl delete namespace upimesh`. The secrets and volumes are deleted too.

## What is deployed

```
namespace upimesh
├── gateway               Deployment ×2   Service type LoadBalancer :8090   PDB
├── payment-service       Deployment ×2   Service   HPA 2→4 (70 % CPU)      PDB
├── settlement-worker     Deployment ×1             HPA 1→4 (60 % CPU)      PDB
├── mesh-simulator        Deployment ×1   Service
├── notification-service  Deployment ×2   Service                           PDB
├── postgres              StatefulSet ×1  headless Service   2 Gi volume
├── rabbitmq              StatefulSet ×1  Service            1 Gi volume
├── redis                 Deployment ×1   Service            (no volume: rebuildable)
├── app-config            ConfigMap   (hosts, ports, rate limits, JVM flags)
├── gateway-nginx         ConfigMap   (generated from gateway/nginx.conf.template)
├── upimesh-secrets       Secret      (JWT_SECRET, DB_PASSWORD, RABBITMQ_PASSWORD), made by deploy.sh
└── bank-keys             Secret      (RSA keypair, mounted read-only at /app/keys), made by deploy.sh
```

`kubectl apply -k k8s` renders it with **kustomize**, which is built into kubectl. CI checks every object against the official Kubernetes schemas with **kubeconform** before deploying.

## The Kubernetes features, and why each is there

| Feature | Where | Why |
|---|---|---|
| **startupProbe** | Java services | The JVM needs 20–60 s to start on a small CPU limit. Liveness checks only begin after the startup probe passes, so a slow start is never killed. |
| **readinessProbe** → `/actuator/health/readiness` | Java services | It includes the database, Redis and RabbitMQ. A pod that can't reach them gets no traffic until it can. |
| **livenessProbe** → `/actuator/health/liveness` | Java services | A stuck JVM is restarted. |
| **RollingUpdate** `maxUnavailable: 0` | all Deployments | Deploys never drop below the current replica count. |
| **preStop sleep 5 s** + graceful shutdown | Java services | The Service and gateway stop sending traffic before Spring stops accepting it, so a deploy loses no requests. |
| **PodDisruptionBudget** `minAvailable: 1` | gateway, API, worker, notifications | A node drain or cluster upgrade can never remove the last replica. |
| **HorizontalPodAutoscaler** | API, worker | Adds replicas when CPU is high. Scale-down waits 2 minutes so it doesn't flap after a burst. |
| **requests / limits** | everything | Requests tell the scheduler what a pod needs; they are also what the HPA measures against. Memory limits stop one leak from starving the node. |
| **StatefulSet + volumeClaimTemplates** | postgres, rabbitmq | Stable identity and the same disk after a restart. |
| **Secrets** | JWT key, passwords, RSA keys | Kept out of the images and the git repo; created once by `deploy.sh` and never overwritten. |
| **securityContext** | Java services, gateway | Non-root (uid 10001), no privilege escalation, all Linux capabilities dropped, default seccomp. `fsGroup` lets the app read the mounted key Secret. |
| **topologySpreadConstraints** | Java services | On a multi-node cluster, replicas land on different nodes. Docker Desktop has one node, so it has no effect there. |

### Why the bank's RSA key is a Secret

Every replica of payment-service and settlement-worker must hold the **same**
private key. Otherwise a packet encrypted for "the bank" could reach a worker
that can't decrypt it. In Compose the replicas share a volume and a file lock
makes sure only one of them generates the key. In Kubernetes the key is made
once by `deploy.sh` and mounted read-only into every pod.

## Watch autoscaling happen

```bash
# terminal 1: watch the autoscaler and the pods
kubectl -n upimesh get hpa,pods -w

# terminal 2: 100 encrypted payments per second for 3 minutes, inside the cluster
kubectl -n upimesh create configmap k6-script --from-file=loadtest/payments.js
kubectl -n upimesh run k6 --rm -i --restart=Never --image=grafana/k6:1.4.2 \
  --overrides='{"spec":{"containers":[{"name":"k6","image":"grafana/k6:1.4.2",
    "args":["run","-e","BASE_URL=http://gateway:8090","-e","RATE=100","-e","DURATION=3m","/s/payments.js"],
    "volumeMounts":[{"name":"s","mountPath":"/s"}]}],
    "volumes":[{"name":"s","configMap":{"name":"k6-script"}}]}}'
```

The rate limits in `k8s/config.yaml` (60 uploads/min per user) will reject
most of that load, which is correct behaviour but not a scaling test. To test
scaling, raise them first:
`kubectl -n upimesh set env deploy/payment-service deploy/settlement-worker UPI_RATELIMIT_INGESTPERMINUTE=100000 UPI_RATELIMIT_APIPERMINUTE=100000 UPI_RATELIMIT_LOGINPERMINUTE=100`
and `kubectl -n upimesh set env deploy/gateway GATEWAY_RPS=2000`.
Afterwards, restore the real limits with `kubectl apply -k k8s`. Don't remove
the variables with `set env NAME-`: the gateway needs `GATEWAY_RPS` and
won't start without it.

What to expect: settlement-worker CPU rises past 60 % of its request, and the HPA
adds workers (up to 4). When the load stops, they are removed one by one after
the 2-minute stabilisation window.

### Measured result (Docker Desktop kubeadm, 16 GB laptop, 2026-12-16)

100 payments/s offered for 3 minutes, from a k6 pod inside the cluster:

| Time | payment-service (API) | settlement-worker |
|---|---|---|
| Before | 2 pods, CPU 4 % | 1 pod, idle |
| +45 s | 2 pods, **CPU 397 %** of request | 1 pod, **CPU 200 %** |
| +1m50s | **scaled to 4** | **scaled to 3** |
| +2m50s | 4 | **scaled to 4** (max) |
| Load stops | CPU drops to 5 % | still busy draining the queue |
| +3m50s after the load | **back to 2** | back to 1 once idle |

- 18,444 payments offered; **17,621 accepted** (the rest were k6's own
  duplicate-upload checks, and 379 iterations it could not start in time on
  a laptop CPU).
- **0 HTTP errors** out of 21,204 requests. Upload p95 was 960 ms while
  pods were being added, with a median of 31 ms.
- The API answers `ACCEPTED` straight away. The workers were behind by about
  5,400 payments at the end and cleared that backlog in 1 min 50 s
  (~50 settlements/s with 4 workers).
- Final ledger: **17,622 SETTLED, 0 FAILED, 0 REJECTED**, nothing stuck,
  dead-letter queue empty. Reconciliation found **0 mismatches**, and the
  total money in the system was still ₹9,000.

The queue is what makes this safe. While the workers were scaling, payments
waited in RabbitMQ instead of failing, and the phone had its receipt already.


## Useful commands

```bash
kubectl -n upimesh get pods -o wide              # what runs where
kubectl -n upimesh top pods                      # CPU / memory (metrics-server)
kubectl -n upimesh logs -l app=payment-service --tail 20 -f
kubectl -n upimesh rollout restart deploy/payment-service   # zero-downtime restart
kubectl -n upimesh scale deploy/notification-service --replicas 3
kubectl -n upimesh port-forward svc/rabbitmq 15674:15672    # RabbitMQ UI on :15674
```
