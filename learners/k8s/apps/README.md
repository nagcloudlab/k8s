# Lab apps

Two small services made for teaching. Each one shows exactly the behaviour a lab needs, and no more.

## notify (Node 22, no dependencies)

```bash
docker build -t notify:1.0 --build-arg APP_VERSION=1.0 notify
docker build -t notify:1.1 --build-arg APP_VERSION=1.1 notify
```

| Endpoint | What it does |
|---|---|
| `GET /` | service, version and Pod name: shows which Pod answered |
| `GET /health` | liveness: 503 while starting (`STARTUP_DELAY_SECONDS`), 200 once started, 500 after `POST /admin/break` |
| `GET /ready` | readiness: 503 until `STARTUP_DELAY_SECONDS` have passed, after `POST /admin/unready`, or while shutting down |
| `POST /send` | "sends" an SMS (`{"to":"…","text":"…"}`) and logs it |
| `GET /config` | shows `LOG_LEVEL`, `SMS_GATEWAY_URL`, whether `SMS_API_KEY` is set, and the file at `CONFIG_FILE` |
| `POST /admin/break`, `/admin/fix`, `/admin/unready`, `/admin/ready` | switches for the probe labs |

It handles SIGTERM gracefully: it stops taking connections, finishes, and exits.

## payments (Spring Boot 3, Java 21)

```bash
docker build -t payments:2.4 --build-arg APP_VERSION=2.4 payments
docker build -t payments:2.5 --build-arg APP_VERSION=2.5 payments
```

| Endpoint | What it does |
|---|---|
| `GET /` | version, Pod name, store mode (`memory` or `postgres`), notify URL |
| `POST /payments` | saves `{"to":"…","amount":…}`, then calls notify `POST /send`; the reply says which notify Pod answered |
| `GET /payments` | the last 20 payments |
| `GET /health` | liveness: never checks dependencies |
| `GET /ready` | readiness: checks the database connection when one is configured |
| `GET /actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus` | Spring Boot actuator, for probes and monitoring |
| `POST /admin/leak?mb=50` | holds more memory each call, for OOMKilled demos |
| `POST /admin/cpu?seconds=30` | burns a CPU core, for throttling and autoscaling demos |
| `POST /admin/unready`, `/admin/ready` | readiness switch |

| Setting | Default | Meaning |
|---|---|---|
| `NOTIFY_URL` | `http://notify:8080` | where notify is |
| `DB_URL` | not set (in memory) | e.g. `jdbc:postgresql://payments-db-0.payments-db:5432/payments` |
| `DB_USER`, `DB_PASSWORD` | `payments`, empty | database login |
| `STARTUP_DELAY_SECONDS` | `0` | an extra slow start, for startup-probe demos |
| `APP_VERSION` | set at build | shown in every reply |

The image sizes the JVM heap to the container limit (`-XX:MaxRAMPercentage=75`). It also caches DNS for only 5 s, so it finds a restarted database Pod quickly.
