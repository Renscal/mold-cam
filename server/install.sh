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
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
DOMAIN=mold.rscal.dev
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

echo "==> Installing into $ROOT"
FSTYPE="$(findmnt -n -o FSTYPE -T "$ROOT")"
MNT_OPTS="$(findmnt -n -o OPTIONS -T "$ROOT")"
case "$FSTYPE" in
  ext4|ext3|xfs|btrfs) ;;
  *) echo "Filesystem '$FSTYPE' can't hold the app. Use a drive formatted as ext4, xfs or btrfs."; exit 1 ;;
esac
case ",$MNT_OPTS," in
  *,noexec,*) echo "This drive is mounted noexec, so Node can't run from it. Remount it without noexec."; exit 1 ;;
esac
MOUNT_POINT="$(findmnt -n -o TARGET -T "$ROOT")"
# The 'mold' service user must be able to read this folder.
if ! runuser -u nobody -- test -r "$ROOT/src/server.js"; then
  echo "The 'mold' service user can't read $ROOT. Make the folder and its parents readable (chmod o+rx)."; exit 1
fi

echo "==> System packages (nginx and certbot live outside this folder)"
apt-get update -y
apt-get install -y ca-certificates curl openssl xz-utils nginx certbot

echo "==> Node.js (private copy in runtime/node)"
NODE_DIR="$ROOT/runtime/node"
mkdir -p "$ROOT/runtime" "$ROOT/data/pm2" "$ROOT/config" "$ROOT/bin"
if [ ! -x "$NODE_DIR/bin/node" ]; then
  tmp="$(mktemp -d "$ROOT/runtime/tmp.XXXXXX")"
  base="https://nodejs.org/dist/latest-v22.x"
  curl -fsSL -o "$tmp/SHASUMS256.txt" "$base/SHASUMS256.txt"
  file="$(awk '/linux-x64\.tar\.xz$/ {print $2; exit}' "$tmp/SHASUMS256.txt")"
  curl -fsSL -o "$tmp/$file" "$base/$file"
  (cd "$tmp" && grep " $file\$" SHASUMS256.txt | sha256sum -c -)
  rm -rf "$NODE_DIR" && mkdir -p "$NODE_DIR"
  tar -xJf "$tmp/$file" -C "$NODE_DIR" --strip-components=1
  rm -rf "$tmp"
fi
export PATH="$NODE_DIR/bin:$PATH"

echo "==> Dependencies"
(cd "$ROOT" && npm ci --omit=dev)

echo "==> Service user, password and token"
id mold >/dev/null 2>&1 || useradd --system --no-create-home --home-dir "$ROOT/data" --shell /usr/sbin/nologin mold
ENV_FILE="$ROOT/config/mold.env"
if [ ! -f "$ENV_FILE" ]; then
  read -rsp "Choose the site password (12+ characters): " PW; echo
  HASH="$(printf '%s' "$PW" | node "$ROOT/scripts/set-password.js")"
  unset PW
  DEVICE_TOKEN="$(openssl rand -hex 32)"
  umask 077
  cat > "$ENV_FILE" <<ENV
PORT=3000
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
  echo "Keeping existing $ENV_FILE"
fi

echo "==> pm2 wrapper"
cat > "$ROOT/bin/pm2" <<WRAP
#!/bin/sh
# pm2 for this install. Its state lives in $ROOT/data/pm2.
export MOLD_ROOT=$ROOT
export PM2_HOME=$ROOT/data/pm2
exec $ROOT/runtime/node/bin/node $ROOT/node_modules/pm2/bin/pm2 "\$@"
WRAP
chmod 755 "$ROOT/bin/pm2"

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
cp "$ROOT/deploy/nginx-mold.conf" "/etc/nginx/sites-available/$DOMAIN"
nginx -t && systemctl reload nginx

echo "==> Starting the app with pm2"
(cd "$ROOT" && "$ROOT/bin/pm2" startOrRestart ecosystem.config.js && "$ROOT/bin/pm2" save)

echo "==> Start at boot"
cat > /etc/systemd/system/mold.service <<UNIT
[Unit]
Description=mold relay (pm2, installed in $ROOT)
After=network-online.target
Wants=network-online.target
RequiresMountsFor=$ROOT

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$ROOT/bin/pm2 resurrect
ExecStop=$ROOT/bin/pm2 kill

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable mold.service

echo
echo "Done."
echo "  Check:     curl -s https://$DOMAIN/healthz"
echo "  Status:    $ROOT/bin/pm2 status"
echo "  Firewall:  open ports 80, 443 (and SSH) if a firewall is active"
if [ "$MOUNT_POINT" != "/" ]; then
  echo "  This folder is on $MOUNT_POINT, which must be connected for the relay to run."
fi
