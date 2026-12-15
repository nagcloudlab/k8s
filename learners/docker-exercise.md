

https://nagcloudlab.notion.site/Exercise-1995bab9bf87800abf69e9b83680afd8?source=copy_link


e.g Docker Voting App



```bash

docker volume create pg_data

docker volume inspect pg_data

docker network create --driver bridge voting_bridge_nw

docker network inspect voting_bridge_nw

docker run -d --name redis --network voting_bridge_nw redis:alpine

docker container ls

docker container inspect redis

docker run -d --name db --network voting_bridge_nw \
-v pg_data:/var/lib/postgresql/data \
-e POSTGRES_PASSWORD=postgres \
-e POSTGRES_HOST_AUTH_METHOD=trust \
postgres:15

docker container ls

docker run -d --name worker --network voting_bridge_nw \
docker/example-voting-app-worker

docker run -d --name vote --network voting_bridge_nw \
-p 5000:80 \
docker/example-voting-app-vote

docker run -d --name result --network voting_bridge_nw \
-p 5001:80 \
docker/example-voting-app-result

```

### Architecture: Version 1 (published ports)

![Version 1: vote and result published with -p 5000/5001](images/voting-app-v1-published-ports.svg)

---

## Version 2: nginx reverse proxy on the host network (no `-p` on the app containers)

Goal: expose the app on **one port (80)** with path-based routing:

- `http://<VM_PUBLIC_IP>/vote/` goes to the **vote** container
- `http://<VM_PUBLIC_IP>/result/` goes to the **result** container

![Version 2: nginx on host network routing by path to static container IPs](images/voting-app-v2-nginx-host-network.svg)

**Key ideas**

- `--network host` puts nginx directly on the VM's network stack, so it listens on the VM's port 80.
- The host network has **no Docker DNS**. nginx can't resolve `vote` or `result` by name.
- From the host, containers can be reached by their **bridge IP** (172.30.0.x), so `-p` isn't needed.
- Container IPs can change on restart, so we create the network with a `--subnet` and pin **static IPs** with `--ip`.
- Both apps expect to be served at `/`, so nginx rewrites their links with `sub_filter`.

```bash

# 1. Clean up Version 1. The pg_data volume is kept, so votes survive.
docker rm -f vote result worker db redis
docker network rm voting_bridge_nw

# 2. Recreate the network with a fixed subnet (required for --ip)
docker network create --driver bridge \
  --subnet 172.30.0.0/24 voting_bridge_nw

docker network inspect voting_bridge_nw

# 3. Run the app. No -p anywhere.
docker run -d --name redis --network voting_bridge_nw redis:alpine

docker run -d --name db --network voting_bridge_nw \
-v pg_data:/var/lib/postgresql/data \
-e POSTGRES_PASSWORD=postgres \
-e POSTGRES_HOST_AUTH_METHOD=trust \
postgres:15

docker run -d --name worker --network voting_bridge_nw \
docker/example-voting-app-worker

docker run -d --name vote --network voting_bridge_nw \
--ip 172.30.0.10 \
docker/example-voting-app-vote

docker run -d --name result --network voting_bridge_nw \
--ip 172.30.0.11 \
docker/example-voting-app-result

docker container ls

# 4. nginx config
mkdir -p ~/nginx && cat > ~/nginx/voting.conf <<'CONF'
server {
    listen 80;

    location = / { return 302 /vote/; }

    # ---- vote app (Flask) ----
    location /vote/ {
        proxy_pass http://172.30.0.10:80/;
        proxy_set_header Host $host;
        proxy_set_header Accept-Encoding "";      # needed so sub_filter can see the HTML
        sub_filter_once off;
        sub_filter '<base href="/index.html">' '<base href="/vote/">';
        sub_filter 'href="/static/'            'href="/vote/static/';
        sub_filter 'action="/"'                'action="/vote/"';
    }

    # ---- result app (Node) ----
    location /result/ {
        proxy_pass http://172.30.0.11:80/;
        proxy_set_header Host $host;
        proxy_set_header Accept-Encoding "";
        sub_filter_once off;
        sub_filter '<base href="/index.html">' '<base href="/result/">';
        sub_filter "href='/stylesheets/"       "href='/result/stylesheets/";
    }

    # result page's socket.io client always calls /socket.io/ at the root
    location /socket.io/ {
        proxy_pass http://172.30.0.11:80;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
    }
}
CONF

# 5. Run nginx on the host network
docker run -d --name proxy --network host \
-v ~/nginx/voting.conf:/etc/nginx/conf.d/default.conf:ro \
nginx:alpine

# 6. Verify (on the VM)
docker container ls --format '{{.Names}}\t{{.Ports}}'   # no 0.0.0.0:5000/5001 any more
curl -sI 172.30.0.10 | head -1                            # host can reach the container IP
curl -sI localhost/vote/ | head -1
curl -sI localhost/result/ | head -1

```

Firewall: allow **TCP 80** inbound on the VM. The old 5000/5001 rule can be removed.

Open in the browser:

- `http://<VM_PUBLIC_IP>/vote/`
- `http://<VM_PUBLIC_IP>/result/`

### Cleanup

```bash
docker rm -f proxy vote result worker db redis
docker network rm voting_bridge_nw
docker volume rm pg_data      # deletes all votes
```
