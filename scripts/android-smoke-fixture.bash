#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 SecPal Contributors
# SPDX-License-Identifier: AGPL-3.0-or-later

set -euo pipefail
umask 077

state="${RUNNER_TEMP:?}/secpal-android-smoke-api"
api="smoke-api"
postgres=secpal-android-smoke-postgres
proxy=secpal-android-smoke-https
proxy_image=secpal-android-smoke-https:local
emulator_host=10.0.2.2
https_port=18443
api_port=38080
origin="https://$emulator_host:$https_port"
webview_origin=https://app.secpal.dev
res=android/app/src/debug/res
stage=fixture_arguments
trap 'printf "Android API fixture failed at %s\n" "$stage" >&2' ERR

mark() {
  stage="$1"
  printf '%s\n' "$stage" > "${SMOKE_STEP_FILE:?}"
}

start() {
  mark fixture_source
  [[ "${SECPAL_SMOKE_API_SHA:-}" =~ ^[0-9a-f]{40}$ ]]
  test "$(git -C "$api" rev-parse HEAD)" = "$SECPAL_SMOKE_API_SHA"
  test -z "$(git -C "$api" status --porcelain --untracked-files=all)"
  mkdir -m 700 "$state"
  date -u +%s > "$state/started"
  printf 'API SHA: %s\n' "$SECPAL_SMOKE_API_SHA"

  mark fixture_database
  export POSTGRES_DB=secpal_android_smoke POSTGRES_USER=secpal_smoke
  export POSTGRES_PASSWORD
  POSTGRES_PASSWORD="$(openssl rand -hex 32)"
  docker run --detach --rm --name "$postgres" -p 127.0.0.1::5432 \
    -e POSTGRES_DB -e POSTGRES_USER -e POSTGRES_PASSWORD \
    postgres:18-bookworm@sha256:1c59e2c3c818eaa0f0628f695b36e7c9e362d6b219b36a54a32df645cbd7e1af >/dev/null
  local endpoint
  endpoint="$(docker port "$postgres" 5432/tcp)"
  [[ "$endpoint" =~ ^127\.0\.0\.1:[0-9]+$ ]]
  local deadline=$((SECONDS + 60))
  until docker exec "$postgres" pg_isready -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" >/dev/null; do
    (( SECONDS < deadline ))
    sleep 1
  done
  docker exec "$postgres" postgres --version

  mark fixture_api_dependencies
  (cd "$api" && composer install --no-interaction --no-progress --prefer-dist --no-dev) > "$state/composer.log" 2>&1
  mark fixture_api_initialization
  export APP_ENV=local APP_URL="$origin" APP_DEBUG=false APP_NAME="SecPal Android smoke"
  export FRONTEND_URL="$webview_origin" CORS_ALLOWED_ORIGINS="$webview_origin"
  export BOOTSTRAP_PUBLIC_ENABLED=true BOOTSTRAP_MINIMUM_SUPPORTED_APP_VERSION=0.0.1 BOOTSTRAP_MINIMUM_SUPPORTED_APP_BUILD=1
  export BOOTSTRAP_ANDROID_PUSH_ENABLED=false BOOTSTRAP_WEB_PUSH_ENABLED=false
  export DB_CONNECTION=pgsql DB_HOST=127.0.0.1 DB_PORT="${endpoint##*:}"
  export DB_DATABASE="$POSTGRES_DB" DB_USERNAME="$POSTGRES_USER" DB_PASSWORD="$POSTGRES_PASSWORD"
  export CACHE_STORE=database QUEUE_CONNECTION=sync SESSION_DRIVER=database MAIL_MAILER=array GLOBAL_IDENTITY_MAILER=array
  export MERKLE_SCHEDULE_FREQUENCY=hour
  export GLOBAL_IDENTITY_ROOT_DIRECTORY="$state/global-roots" KEK_PATH="$state/tenant-kek"
  export TENANT_KEK_ID=94809506-5191-4ace-ac35-c38a96579271 TENANT_KEK_GENERATION=1
  export APP_KEY TENANT_KEK_FINGERPRINT
  APP_KEY="base64:$(openssl rand -base64 32)"
  mkdir -m 700 "$GLOBAL_IDENTITY_ROOT_DIRECTORY"
  openssl rand -out "$KEK_PATH" 32
  TENANT_KEK_FINGERPRINT="$(sha256sum "$KEK_PATH" | cut -d ' ' -f1)"
  openssl rand -hex 24 > "$state/account-password"

  mark fixture_api_schema
  run_api php artisan migrate --force --no-interaction
  mark fixture_identity_root
  run_api php -r 'require "vendor/autoload.php";
    (new App\Services\GlobalIdentity\FileGlobalIdentityRootProvider(getenv("GLOBAL_IDENTITY_ROOT_DIRECTORY")))
      ->provision(new App\Services\GlobalIdentity\GlobalIdentityKeyReference("synthetic-test", 1));'
  mark fixture_identity_registry
  run_api php artisan identity:bootstrap synthetic-test 1 --force
  mark fixture_account
  run_api php artisan identity:seed-preview < "$state/account-password"
  mark fixture_membership_authority
  (cd "$api" && php) > "$state/memberships.json" 2>> "$state/initialization.log" <<'PHP'
<?php
require 'vendor/autoload.php';
$app = require 'bootstrap/app.php';
$app->make(Illuminate\Contracts\Console\Kernel::class)->bootstrap();
$at = now()->toImmutable();
$assignments = $app->make(App\Repositories\AccessAssignmentRepository::class);
App\Models\AccessAssignment::all()->each(fn ($grant) => $assignments->revoke($grant, $at));
if (App\Models\AccessAssignment::whereNull('revoked_at')->exists()) {
    exit(1);
}
$account = $app->make(App\Services\GlobalIdentity\GlobalIdentityAccounts::class)->find('test@example.com');
$tenants = $app->make(App\Services\TenantProvisioner::class);
$memberships = $app->make(App\Services\TenantMembershipService::class);
$existing = App\Models\Tenant::query()->sole();
$second = $tenants->create('Android smoke second Tenant')->tenant_id;
$future = $tenants->create('Android smoke planned Tenant')->tenant_id;
$customer = static function (int $tenant, string $name): string {
    return App\Models\Customer::query()->create([
        'tenant_id' => $tenant,
        'name' => $name,
        'customer_number' => App\Models\Customer::generateCustomerNumber($tenant),
        'billing_address' => ['street' => 'Fixture Street 1', 'city' => 'Berlin', 'postal_code' => '10115', 'country' => 'DE'],
        'is_active' => true,
    ])->id;
};
$firstCustomer = $customer($existing->id, 'Android smoke first Customer');
$secondCustomer = $customer($second, 'Android smoke second Customer');
$restrictedCustomer = $customer($second, 'Android smoke inaccessible Customer');
$grant = static function (int $tenant, App\Services\Access\AccessScope $scope, $starts) use ($account, $memberships, $assignments): string {
    $member = $memberships->link($tenant, $account->id, null);
    return $memberships->change($tenant, $account->id, static function ($current) use ($assignments, $scope, $starts): void {
        $assignments->issue($current, null, App\Services\Access\AccessAssignmentInput::permission(
            'customers.read', [$scope], $starts, null
        ), []);
    })->id;
};
echo json_encode([
    'first' => [
        'membership' => $grant($existing->id, App\Services\Access\AccessScope::customer($firstCustomer), $at),
        'customer' => $firstCustomer,
        'deniedCustomers' => [$secondCustomer],
    ],
    'second' => [
        'membership' => $grant($second, App\Services\Access\AccessScope::customer($secondCustomer), $at),
        'customer' => $secondCustomer,
        'deniedCustomers' => [$firstCustomer, $restrictedCustomer],
    ],
    'planned' => $grant($future, App\Services\Access\AccessScope::tenant(), $at->addDay()),
], JSON_THROW_ON_ERROR);
PHP
  jq -e '(.first.membership != .second.membership) and (.planned | type == "string")' "$state/memberships.json" >/dev/null
  mark fixture_scheduler
  run_api php artisan schedule:run --no-interaction --whisper
  launch_api scheduler schedule:work --no-interaction --whisper
  mark fixture_api_http
  launch_api api serve --host 127.0.0.1 --port "$api_port" --no-reload

  prepare_tls_identity

  mark fixture_tls_proxy_packages
  docker build --tag "$proxy_image" - > "$state/proxy-build.log" 2>&1 <<'DOCKERFILE'
FROM docker.io/library/nginx:1.30.8-alpine3.24-slim@sha256:e9eaa7298465eab06d618c51556fdcf3fb5061f9ff40bd28ee898fbd7ee7f900
RUN apk add --no-cache --upgrade 'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0'
DOCKERFILE
  touch "$state/proxy-image-owned"
  mark fixture_tls_proxy
  mkdir -m 755 "$state/faults"
  cat > "$state/nginx.conf" <<NGINX
pid /tmp/nginx.pid;
error_log stderr crit;
events {}
http {
    log_format confirmation_status '\$status';
    access_log off;
    server {
        listen 127.0.0.1:$https_port ssl;
        server_name $emulator_host;
        ssl_certificate /fixture/https.pem;
        ssl_certificate_key /fixture/https.key;
        ssl_protocols TLSv1.2 TLSv1.3;
        proxy_set_header Host \$http_host;
        proxy_set_header X-Forwarded-Proto https;
        location / {
            proxy_pass http://127.0.0.1:$api_port;
        }
        location = /v1/auth/token/membership-context {
            if (-f /fixture/faults/prepare) { set \$limit_rate 1; }
            proxy_pass http://127.0.0.1:$api_port;
        }
        location ~ ^/v1/auth/token/membership-context/adoptions/[0-9a-f-]+/confirm\$ {
            access_log /dev/stdout confirmation_status;
            if (-f /fixture/faults/before-confirm) { return 503; }
            if (-f /fixture/faults/confirm) { set \$limit_rate 1; }
            proxy_pass http://127.0.0.1:$api_port;
        }
    }
}
NGINX
  docker run --detach --rm --name "$proxy" --network host --entrypoint nginx \
    -v "$state/nginx.conf:/fixture/nginx.conf:ro" -v "$state/https.pem:/fixture/https.pem:ro" \
    -v "$state/https.key:/fixture/https.key:ro" \
    -v "$state/faults:/fixture/faults:ro" \
    "$proxy_image" \
    -c /fixture/nginx.conf -g 'daemon off;' >/dev/null

  verify_fixture_api

  mark fixture_apk_trust
  test ! -e "$res/xml/network_security_config.xml"
  test ! -e "$res/raw/secpal_smoke_ca.pem"
  touch "$state/apk-trust-owned"
  install -d "$res/xml" "$res/raw"
  install -m 644 "$state/ca.pem" "$res/raw/secpal_smoke_ca.pem"
  cat > "$res/xml/network_security_config.xml" <<XML
<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <base-config cleartextTrafficPermitted="false">
        <trust-anchors><certificates src="system" /></trust-anchors>
    </base-config>
    <domain-config cleartextTrafficPermitted="false">
        <domain includeSubdomains="false">$emulator_host</domain>
        <trust-anchors><certificates src="@raw/secpal_smoke_ca" overridePins="false" /></trust-anchors>
    </domain-config>
</network-security-config>
XML
  printf 'origin=%s\n' "$origin" >> "${GITHUB_OUTPUT:?}"
}

prepare_tls_identity() {
  mark fixture_tls_ca
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -noenc \
    -subj '/CN=SecPal isolated Android smoke CA' -days 1 \
    -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' \
    -addext 'keyUsage=critical,keyCertSign,cRLSign' \
    -addext 'subjectKeyIdentifier=hash' \
    -keyout "$state/ca.key" -out "$state/ca.pem" > "$state/tls.log" 2>&1
  mark fixture_tls_leaf
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -noenc \
    -subj "/CN=$emulator_host" -keyout "$state/https.key" -out "$state/https.csr" >> "$state/tls.log" 2>&1
  printf '%s\n' "subjectAltName=IP:$emulator_host" 'extendedKeyUsage=serverAuth' \
    'basicConstraints=critical,CA:FALSE' 'keyUsage=critical,digitalSignature' \
    'subjectKeyIdentifier=hash' 'authorityKeyIdentifier=keyid,issuer' > "$state/https-extensions"
  openssl x509 -req -in "$state/https.csr" -CA "$state/ca.pem" -CAkey "$state/ca.key" \
    -days 1 -extfile "$state/https-extensions" -out "$state/https.pem" >> "$state/tls.log" 2>&1
  mark fixture_tls_certificate_admission
  openssl verify -x509_strict -verify_ip "$emulator_host" -CAfile "$state/ca.pem" "$state/https.pem" >> "$state/tls.log" 2>&1
  unlink "$state/ca.key"
}

verify_fixture_api() {
  mark fixture_readiness
  local deadline=$((SECONDS + 60))
  until request --fail -H "Origin: $webview_origin" /health/ready 2>/dev/null; do
    (( SECONDS < deadline ))
    sleep 1
  done
  jq -e '.status == "ready"' "$state/body" >/dev/null
  require_browser_origin "$webview_origin"
  mark fixture_tls_rejection
  local rejection=0
  request --cacert /etc/ssl/certs/ca-certificates.crt /health/ready 2>/dev/null || rejection=$?
  test "$rejection" = 60
  rejection=0
  curl --noproxy '*' --proto '=https' --max-time 5 --silent --cacert "$state/ca.pem" \
    "https://127.0.0.1:$https_port/health/ready" >/dev/null || rejection=$?
  test "$rejection" = 60
  mark fixture_cors_preflight
  request --fail -X OPTIONS -H "Origin: $webview_origin" -H 'Access-Control-Request-Method: POST' \
    -H 'Access-Control-Request-Headers: authorization,content-type' /v1/auth/token
  require_browser_origin "$webview_origin"
  mark fixture_cors_foreign_origin
  request -H 'Origin: https://app.secpal.dev.invalid' /health/ready
  require_browser_origin ""
  mark fixture_android_bootstrap
  request --fail -H "Origin: $webview_origin" -H 'Accept: application/json' \
    '/v1/bootstrap?client_platform=android&app_version=0.1.0&app_build=1'
  require_browser_origin "$webview_origin"
  require_android_bootstrap
}

require_android_bootstrap() {
  jq -e --arg api "$origin/v1" '.data | .client_platform == "android" and .api_base_url == $api and
    .compatibility.schema_version == 4 and .features.password_login == true' "$state/body" >/dev/null
}

run_api() {
  (cd "$api" && "$@") >> "$state/initialization.log" 2>&1
}

launch_api() {
  local process="$1"
  shift
  (cd "$api" && exec setsid php artisan "$@") > "$state/$process.log" 2>&1 < /dev/null &
  printf '%s\n' "$!" > "$state/$process-pid"
}

request() {
  local path="${*: -1}"
  curl --noproxy '*' --proto '=https' --connect-timeout 2 --max-time 5 \
    --connect-to "$emulator_host:$https_port:127.0.0.1:$https_port" --cacert "$state/ca.pem" \
    --silent --show-error --dump-header "$state/headers" --output "$state/body" \
    "${@:1:$#-1}" "$origin$path"
}

require_browser_origin() {
  local admission
  admission="$(awk 'tolower($0) ~ /^access-control-allow-origin:/ {
    sub(/^[^:]*:[[:blank:]]*/, ""); sub(/[[:space:]]*$/, ""); print
  }' "$state/headers")"
  test "$admission" = "$1"
}

assert_tokens() {
  mark fixture_token_count
  [[ "$1" == 0 || "$1" == 1 ]]
  local count
  count="$(docker exec "$postgres" psql -X -At -v ON_ERROR_STOP=1 -U secpal_smoke -d secpal_android_smoke \
    -c 'SELECT count(*) FROM personal_access_tokens')"
  test "$count" = "$1"
  printf 'Synthetic API access tokens: %s\n' "$count"
}

assert_credential() {
  mark "fixture_credential_$1"
  local current previous
  current="$(docker exec "$postgres" psql -X -At -v ON_ERROR_STOP=1 -U secpal_smoke -d secpal_android_smoke \
    -c 'SELECT id FROM personal_access_tokens')"
  [[ "$current" =~ ^[1-9][0-9]*$ ]]
  case "$1" in
    initial) ;;
    replaced)
      previous="$(<"$state/credential-id")"
      [[ "$current" != "$previous" ]]
      ;;
    unchanged) [[ "$current" == "$(<"$state/credential-id")" ]] ;;
    *) return 2 ;;
  esac
  printf '%s\n' "$current" > "$state/credential-id"
}

adoption_fault() {
  local operation="$1" phase="$2"
  case "$phase" in prepare|before-confirm|confirm) ;; *) return 2 ;; esac
  mark "fixture_adoption_${phase}_${operation}"
  local marker="$state/faults/$phase"
  case "$operation" in
    arm)
      test ! -e "$marker"
      touch "$marker"
      ;;
    clear)
      rm -- "$marker"
      ;;
    await)
      local previous
      previous="$(<"$state/credential-id")"
      [[ "$previous" =~ ^[1-9][0-9]*$ ]]
      local query
      case "$phase" in
        prepare|before-confirm)
          query="SELECT count(*) FROM native_credential_adoptions WHERE credential_id = $previous AND candidate_id IS NOT NULL"
          ;;
        confirm)
          query="SELECT count(*) FROM native_credential_adoptions WHERE credential_id <> $previous AND confirmed_revision IS NOT NULL"
          ;;
      esac
      local deadline=$((SECONDS + 30))
      until [[ "$(docker exec "$postgres" psql -X -At -v ON_ERROR_STOP=1 \
        -U secpal_smoke -d secpal_android_smoke -c "$query")" == 1 ]]; do
        (( SECONDS < deadline ))
        sleep 0.2
      done
      if [[ "$phase" == before-confirm ]]; then
        local status_log
        until status_log="$(docker logs "$proxy" 2>/dev/null)" && grep -Fxq 503 <<< "$status_log"; do
          (( SECONDS < deadline ))
          sleep 0.2
        done
      fi
      ;;
    *) return 2 ;;
  esac
}

assert_adoptions_settled() {
  mark fixture_adoption_settled
  local count
  count="$(docker exec "$postgres" psql -X -At -v ON_ERROR_STOP=1 -U secpal_smoke -d secpal_android_smoke \
    -c 'SELECT count(*) FROM native_credential_adoptions WHERE candidate_id IS NOT NULL')"
  test "$count" = 0
}


cleanup() {
  stage=fixture_cleanup
  if [[ ! -d "$state" ]]; then return; fi
  local process pid container failed=0
  for process in api scheduler; do
    if [[ -f "$state/$process-pid" ]]; then
      pid="$(<"$state/$process-pid")"
      if [[ "$pid" =~ ^[1-9][0-9]+$ ]]; then
        kill -- "-$pid" 2>/dev/null || true
      else
        failed=1
      fi
    fi
  done
  for container in "$proxy" "$postgres"; do
    if docker inspect "$container" >/dev/null 2>&1; then
      docker rm -f "$container" >/dev/null || failed=1
    fi
  done
  if [[ -f "$state/apk-trust-owned" ]]; then
    rm -f -- "$res/xml/network_security_config.xml" "$res/raw/secpal_smoke_ca.pem" \
      android/app/build/outputs/apk/debug/app-debug.apk || failed=1
  fi
  if [[ -f "$state/proxy-image-owned" ]]; then
    docker image rm "$proxy_image" >/dev/null || failed=1
  fi
  local started elapsed=unknown
  if [[ -f "$state/started" ]]; then
    started="$(<"$state/started")"
    if [[ "$started" =~ ^[0-9]{10}$ ]]; then
      elapsed="$(( $(date -u +%s) - started )) seconds"
    fi
  fi
  rm -r -- "$state" || failed=1
  if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    printf '\n### Isolated Android API fixture\n\n- API commit %s\n- Synthetic account %s\n- Fixture lifetime %s\n' \
      "$SECPAL_SMOKE_API_SHA" test@example.com "$elapsed" >> "$GITHUB_STEP_SUMMARY"
  fi
  return "$failed"
}

if [[ "${BASH_SOURCE[0]:-}" == "$0" ]]; then
  case "${1:-}" in
    start) start ;;
    assert-tokens) assert_tokens "${2:?}" ;;
    assert-credential) assert_credential "${2:?}" ;;
    adoption-fault) adoption_fault "${2:?}" "${3:?}" ;;
    assert-adoptions-settled) assert_adoptions_settled ;;
    cleanup) cleanup ;;
    *) exit 2 ;;
  esac
fi
