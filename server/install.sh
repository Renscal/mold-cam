#!/usr/bin/env bash
# Installs the mold relay into the folder this script is in (server/).
#
#   sudo ./install.sh                     # asks for the site password once
#   sudo ./install.sh --email you@example.com   # only if certbot has no account yet
#
# Inside this folder (created here, ignored by git):
#   runtime/    private copy of Node.js 22
#   config/     mold.env: site password hash and phone token (mode 640)
#   data/pm2/   pm2 state and logs
#   bin/pm2     pm2 wrapper
#
# Outside it, where nginx and certbot expect them:
#   /etc/nginx/sites-available/mold.rscal.dev   web server site (TLS, proxy to the app)
#   /etc/letsencrypt/                            certificate and renewal (certbot)
#   /var/www/html/.well-known/                   certificate challenge files
#   /etc/systemd/system/mold.service             starts the app at boot
#
# Safe to re-run to update. It keeps the existing password, token and certificate.
# Needs bash (not sh/dash). Re-run under bash if started with sh.
[ -n "${BASH_VERSION:-}" ] || exec bash "$0" "$@"
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"   # the app: this folder (may be on an external drive)
STATE="${MOLD_STATE:-/var/lib/mold}"    # secrets, Node and pm2 state: always on the system disk
DOMAIN=mold.rscal.dev
HTTPS_PORT="${MOLD_HTTPS_PORT:-443}"   # other sites on this server can share 443 (nginx picks by name)
EMAIL=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --email) EMAIL="${2:?--email needs an address}"; shift 2 ;;
    *) echo "Unknown option: $1"; echo "Usage: sudo $0 [--email ADDRESS]"; exit 1 ;;
  esac
done
[ "$(id -u)" -eq 0 ] || { echo "Run as root: sudo $0 [--email ADDRESS]"; exit 1; }
. /etc/os-release
case "$ID" in debian|ubuntu) ;; *) echo "Debian or Ubuntu only (found: $ID)"; exit 1 ;; esac

echo "==> Checking locations"
install -d -m 755 "$STATE"   # the mold user must be able to pass through it
STATE_FS="$(findmnt -n -o FSTYPE -T "$STATE")"
case "$STATE_FS" in
  ext4|ext3|xfs|btrfs) ;;
  *) echo "$STATE is on '$STATE_FS'. Put it on ext4, xfs or btrfs (the system disk is usually fine)."; exit 1 ;;
esac
case ",$(findmnt -n -o OPTIONS -T "$STATE")," in
  *,noexec,*) echo "$STATE is mounted noexec, so Node can't run. Remount it without noexec."; exit 1 ;;
esac
APP_FS="$(findmnt -n -o FSTYPE -T "$ROOT")"
APP_MOUNT="$(findmnt -n -o TARGET -T "$ROOT")"
echo "    app:   $ROOT ($APP_FS)"
echo "    state: $STATE ($STATE_FS)"
# The 'mold' service user must be able to read the app.
if ! runuser -u nobody -- test -r "$ROOT/src/server.js"; then
  echo "The 'mold' service user can't read $ROOT. Make the folder and its parents readable (chmod o+rx)."; exit 1
fi

echo "==> System packages (nginx and certbot live outside both folders)"
apt-get update -y
apt-get install -y ca-certificates curl openssl xz-utils nginx certbot

echo "==> Node.js (in $STATE/runtime/node)"
NODE_DIR="$STATE/runtime/node"
mkdir -p "$STATE/runtime" "$STATE/data/pm2" "$STATE/config" "$STATE/bin"
case "$(uname -m)" in
  x86_64)          NODE_ARCH=linux-x64 ;;
  aarch64|arm64)   NODE_ARCH=linux-arm64 ;;
  armv7l)          NODE_ARCH=linux-armv7l ;;
  *) echo "No Node.js build for $(uname -m)"; exit 1 ;;
esac
if ! "$NODE_DIR/bin/node" -v >/dev/null 2>&1; then
  tmp="$(mktemp -d "$STATE/runtime/tmp.XXXXXX")"
  base="https://nodejs.org/dist/latest-v22.x"
  curl -fsSL -o "$tmp/SHASUMS256.txt" "$base/SHASUMS256.txt"
  file="$(awk -v a="$NODE_ARCH" '$2 ~ ("^node-v[0-9.]+-" a "[.]tar[.]xz$") {print $2; exit}' "$tmp/SHASUMS256.txt")"
  [ -n "$file" ] || { echo "No Node.js $NODE_ARCH download found"; exit 1; }
  curl -fsSL -o "$tmp/$file" "$base/$file"
  (cd "$tmp" && grep " $file\$" SHASUMS256.txt | sha256sum -c -)
  rm -rf "$NODE_DIR" && mkdir -p "$NODE_DIR"
  tar -xJf "$tmp/$file" -C "$NODE_DIR" --strip-components=1
  rm -rf "$tmp"
fi
export PATH="$NODE_DIR/bin:$PATH"

echo "==> Dependencies (no bin symlinks, so they work on drives without symlink support)"
(cd "$ROOT" && npm ci --omit=dev --no-bin-links)

echo "==> Service user, password and token"
id mold >/dev/null 2>&1 || useradd --system --no-create-home --home-dir "$STATE" --shell /usr/sbin/nologin mold
ENV_FILE="$STATE/config/mold.env"
# the mold user runs Node from runtime/ and reads config/ (secrets stay unreadable to others)
chmod 755 "$STATE/runtime" 2>/dev/null || true
chown root:mold "$STATE/config" && chmod 750 "$STATE/config"
if [ ! -f "$ENV_FILE" ]; then
  read -rsp "Choose the site password (5+ characters): " PW; echo
  HASH="$(printf '%s' "$PW" | node "$ROOT/scripts/set-password.js")"
  unset PW
  DEVICE_TOKEN="$(openssl rand -hex 32)"
  umask 077
  cat > "$ENV_FILE" <<ENV
PORT=3100
HOST=127.0.0.1
SITE_PASSWORD_HASH=$HASH
DEVICE_TOKEN=$DEVICE_TOKEN
ENV
  chown root:mold "$ENV_FILE"
  chmod 640 "$ENV_FILE"
  echo
  echo "Phone token (enter it in the app as 'Server device token'):"
  echo "  $DEVICE_TOKEN"
  echo "It is stored in $ENV_FILE."
  echo
else
  sed -i "s/^PORT=.*/PORT=3100/" "$ENV_FILE"   # the app moved off 3000 (Wiki.js uses it)
  echo "Keeping existing $ENV_FILE"
fi

echo "==> pm2 wrapper"
cat > "$STATE/bin/pm2" <<WRAP
#!/bin/sh
# pm2 for this install. Its state lives in $STATE/data/pm2.
export MOLD_STATE=$STATE
export PM2_HOME=$STATE/data/pm2
exec $NODE_DIR/bin/node $ROOT/node_modules/pm2/bin/pm2 "\$@"
WRAP
chmod 755 "$STATE/bin/pm2"

echo "==> nginx (HTTP first, for the certificate challenge)"
install -d -m 755 /var/www/html/.well-known/acme-challenge
cp "$ROOT/deploy/nginx-bootstrap.conf" "/etc/nginx/sites-available/$DOMAIN"
ln -sf "/etc/nginx/sites-available/$DOMAIN" "/etc/nginx/sites-enabled/$DOMAIN"
nginx -t && systemctl reload nginx

echo "==> Let's Encrypt certificate (certbot's standard location, /etc/letsencrypt)"
if [ -d "/etc/letsencrypt/live/$DOMAIN" ]; then
  echo "    certificate for $DOMAIN already exists, keeping it"
else
  if [ -n "$EMAIL" ]; then
    MAIL_ARG="-m $EMAIL"
  elif ls /etc/letsencrypt/accounts/*/*/regr.json >/dev/null 2>&1; then
    MAIL_ARG=""   # certbot already has an account; it uses that
  else
    echo "certbot has no account yet. Run again with --email you@example.com"; exit 1
  fi
  certbot certonly --webroot -w /var/www/html -d "$DOMAIN" \
    $MAIL_ARG --agree-tos --no-eff-email --non-interactive
fi
# certbot renews on its own timer; reload nginx afterwards so it picks up the new certificate.
install -d /etc/letsencrypt/renewal-hooks/deploy
printf '#!/bin/sh\nsystemctl reload nginx\n' > /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh
chmod 755 /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh

echo "==> nginx (HTTPS)"
sed "s/@HTTPS_PORT@/$HTTPS_PORT/g" "$ROOT/deploy/nginx-mold.conf" > "/etc/nginx/sites-available/$DOMAIN"
nginx -t && systemctl reload nginx

echo "==> Starting the app with pm2"
(cd "$ROOT" && "$STATE/bin/pm2" startOrRestart ecosystem.config.js && "$STATE/bin/pm2" save)

echo "==> Start at boot"
cat > /etc/systemd/system/mold.service <<UNIT
[Unit]
Description=mold relay (app in $ROOT, state in $STATE)
After=network-online.target
Wants=network-online.target
RequiresMountsFor=$ROOT $STATE

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$STATE/bin/pm2 resurrect
ExecStop=$STATE/bin/pm2 kill

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable mold.service

echo
echo "Done."
echo "  Check:     curl -s https://$DOMAIN/healthz"
echo "  Phone URL: wss://$DOMAIN/ws/phone"
echo "  Status:    $STATE/bin/pm2 status"
echo "  Firewall:  open ports 80, $HTTPS_PORT (and SSH) if a firewall is active"
if [ "$APP_MOUNT" != "/" ]; then
  echo "  The app is on $APP_MOUNT, which must be connected for the relay to run."
fi
