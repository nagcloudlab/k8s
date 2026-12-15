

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
