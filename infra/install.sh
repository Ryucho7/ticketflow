#!/bin/bash
# 첫 부팅은 격리된 DB와 Redis만 준비한다. 보안 그룹에는 Lambda의 앱 포트만 연다.
set -euo pipefail
umask 077
mkdir -p /opt/ticket
cd /opt/ticket
dnf install -y docker openssl
systemctl enable --now docker amazon-ssm-agent
for n in $(seq 1 180); do
    aws s3 cp "s3://${Bundle}/runtime.tar" runtime.tar --region ap-southeast-2 --only-show-errors && break
    sleep 10
done
echo '${RuntimeHash}  runtime.tar' | sha256sum -c -
docker load -i runtime.tar
docker network create --internal ticket-db
# 127.0.0.1 이외의 관리 엔드포인트는 Spring 필터로도 거른다.
secret=$(openssl rand -hex 32)
printf 'POSTGRES_USER=ticket\nPOSTGRES_DB=ticket\nPOSTGRES_PASSWORD=%s\n' "$secret" > db.env
printf 'TICKET_PASSWORD=%s\nTICKET_DB=jdbc:postgresql://db:5432/ticket\nTICKET_REDIS=redis://cache:6379\nBIND=0.0.0.0\nWEB_ORIGIN=https://ryucho7.github.io\n' "$secret" > app.env
docker run -d --restart unless-stopped --network ticket-db --name db --env-file db.env -v tf-data:/var/lib/postgresql/data postgres:17-alpine
docker run -d --restart unless-stopped --network ticket-db --name cache redis:7-alpine redis-server --maxmemory 80mb --maxmemory-policy noeviction
cat > deploy <<'DEPLOY'
#!/bin/bash
# 고정된 JAR만 설치한다. 실행 순서와 해시를 검사하고 준비에 실패하면 이전 앱을 기동한다.
set -euo pipefail
cd /opt/ticket
exec 9>deploy.lock
flock -w 120 9
[[ "$1" =~ ^[a-f0-9]{64}$ && "$2" =~ ^[0-9]{1,12}$ ]]
if [[ -f sequence ]] && (( $2 <= $(cat sequence) )); then exit 4; fi
aws s3 cp "s3://${Bundle}/jars/$1.jar" candidate.jar --region ap-southeast-2 --only-show-errors
echo "$1  candidate.jar" | sha256sum -c -
chmod 644 candidate.jar
launch() {
    docker create --name ticket --restart unless-stopped --memory 850m --cpus 1.6 --user 10001:10001 \
      --env-file app.env --cap-drop ALL --security-opt no-new-privileges --read-only --tmpfs /tmp:size=64m \
      -p 18280:18280 -v "/opt/ticket/$1:/app.jar:ro" eclipse-temurin:21-jre-alpine \
      java -Xmx400m -XX:ActiveProcessorCount=2 -jar /app.jar >/dev/null
    docker network connect ticket-db ticket
    docker start ticket >/dev/null
}
docker rm -f ticket >/dev/null 2>&1 || true
if [[ -f running.jar ]]; then cp running.jar previous.jar; fi
mv candidate.jar running.jar
launch running.jar
for n in $(seq 1 60); do
    if curl -fsS -H "X-Visit: $(openssl rand -hex 32)" 'http://127.0.0.1:18280/api/seats?show=dawn' 2>/dev/null | grep -q 'A1'; then
        echo "$2" > sequence
        echo VERIFIED
        exit 0
    fi
    sleep 3
done
docker rm -f ticket >/dev/null
if [[ -f previous.jar ]]; then mv previous.jar running.jar; launch running.jar; fi
exit 3
DEPLOY
chmod 700 deploy
touch ready
