#!/usr/bin/env bash
# Installs the mold relay.
#
# Inside the install folder (default /opt/mold; can be an external drive, see below):
#   app/        server code, node_modules, pm2 config
#   runtime/    private copy of Node.js 22
#   config/     mold.env: site password hash and phone token
#   data/pm2/   pm2 state and logs
#   bin/        pm2 wrapper
#
# Outside it, where nginx and certbot expect them:
#   /etc/nginx/sites-available/mold.rscal.dev   the web server site (TLS, proxy to the app)
#   /etc/letsencrypt/                            the certificate and its renewal (certbot)
#   /var/www/html/.well-known/                   challenge files for certificate issuing
#   /etc/systemd/system/mold.service             starts the app at boot
#
#   sudo ./deploy/install.sh                                # installs to /opt/mold
#   sudo ./deploy/install.sh --folder /mnt/usb/mold         # installs to an external drive
#   sudo ./deploy/install.sh --email you@example.com        # only needed if certbot has no account yet
#
# The install folder must be on a Linux filesystem (ext4, xfs or btrfs) mounted without
# noexec. FAT, exFAT and NTFS can't hold the symlinks and permissions Node needs.
# The service waits for that folder's drive at boot (RequiresMountsFor), so the
# drive must be connected when the server starts.
#
# Safe to re-run to update the app. It keeps the existing password and token.
set -euo pipefail

DOMAIN=mold.rscal.dev
EMAIL=""
ROOT="${MOLD_ROOT:-/opt/mold}"
SRC="$(cd "$(dirname "$0")/.." && pwd)"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --folder) ROOT="${2:?--folder needs a path}"; shift 2 ;;
    --email)  EMAIL="${2:?--email needs an address}"; shift 2 ;;
    *) echo "Unknown option: $1"; echo "Usage: sudo $0 [--folder DIR] [--email ADDRESS]"; exit 1 ;;
  esac
done
[ "$(id -u)" -eq 0 ] || { echo "Run as root: sudo $0 [--folder DIR] [--email ADDRESS]"; exit 1; }
case "$ROOT" in /*) ;; *) echo "The install folder must be an absolute path"; exit 1 ;; esac
. /etc/os-release
case "$ID" in debian|ubuntu) ;; *) echo "Debian or Ubuntu only (found: $ID)"; exit 1 ;; esac

echo "==> Checking the install folder: $ROOT"
install -d -m 755 "$ROOT"
FSTYPE="$(findmnt -n -o FSTYPE -T "$ROOT")"
MNT_OPTS="$(findmnt -n -o OPTIONS -T "$ROOT")"
case "$FSTYPE" in
  ext4|ext3|xfs|btrfs) ;;
  *) echo "Filesystem '$FSTYPE' can't hold the app. Format the drive as ext4, xfs or btrfs."; exit 1 ;;
esac
case ",$MNT_OPTS," in
  *,noexec,*) echo "The drive is mounted noexec, so Node can't run from it. Remount it without noexec."; exit 1 ;;
esac
MOUNT_POINT="$(findmnt -n -o TARGET -T "$ROOT")"
if [ "$MOUNT_POINT" != "/" ]; then
  echo "    drive mounted at $MOUNT_POINT ($FSTYPE)"
fi

echo "==> System packages (nginx and certbot live outside $ROOT)"
apt-get update -y
apt-get install -y ca-certificates curl openssl xz-utils rsync nginx certbot

echo "==> Folders in $ROOT"
install -d -m 755 "$ROOT" "$ROOT/app" "$ROOT/runtime" "$ROOT/bin" "$ROOT/data/pm2"
install -d -m 750 -o root -g root "$ROOT/config"

echo "==> Node.js (private copy in $ROOT/runtime/node)"
NODE_DIR="$ROOT/runtime/node"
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

echo "==> App files"
rsync -a --delete --exclude node_modules --exclude scratch --exclude .git "$SRC/" "$ROOT/app/"
(cd "$ROOT/app" && npm ci --omit=dev)
chown -R root:root "$ROOT/app"

echo "==> Service user and password/token"
id mold >/dev/null 2>&1 || useradd --system --no-create-home --home-dir "$ROOT/data" --shell /usr/sbin/nologin mold
ENV_FILE="$ROOT/config/mold.env"
if [ ! -f "$ENV_FILE" ]; then
  read -rsp "Choose the site password (12+ characters): " PW; echo
  HASH="$(printf '%s' "$PW" | node "$ROOT/app/scripts/set-password.js")"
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
exec $ROOT/runtime/node/bin/node $ROOT/app/node_modules/pm2/bin/pm2 "\$@"
WRAP
chmod 755 "$ROOT/bin/pm2"

echo "==> nginx (HTTP first, for the certificate challenge)"
install -d -m 755 /var/www/html/.well-known/acme-challenge
cp "$SRC/deploy/nginx-bootstrap.conf" "/etc/nginx/sites-available/$DOMAIN"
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
cp "$SRC/deploy/nginx-mold.conf" "/etc/nginx/sites-available/$DOMAIN"
nginx -t && systemctl reload nginx

echo "==> Starting the app with pm2"
(cd "$ROOT/app" && "$ROOT/bin/pm2" startOrRestart ecosystem.config.js && "$ROOT/bin/pm2" save)

echo "==> Start at boot"
cat > /etc/systemd/system/mold.service <<UNIT
[Unit]
Description=mold relay (pm2, installed in $ROOT)
After=network-online.target
Wants=network-online.target
# Wait for the install folder's drive; fail clearly if it isn't connected.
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
  echo "  External drive: $MOUNT_POINT must be connected for the relay to run."
  echo "  For a drive that's always present, add it to /etc/fstab with 'nofail' so a missing drive doesn't block boot."
fi
