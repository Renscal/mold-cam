# mold relay

Password-protected website for the Timelapse Cam phone, served at https://mold.rscal.dev.

The server stores no recordings and no web page. The page, recordings, and live view all come from the phone. The server keeps only the login page and its secrets.

The phone keeps its camera, encoder and recordings. It opens an outbound secure WebSocket
to this server, so it works from any network with no port forwarding. Browsers talk to this
server; the server passes each request down to the phone and returns the phone's response.

```
browser --https--> nginx (TLS) --> node (pm2, 127.0.0.1:3000) <==wss== phone
```

## Deploy (Debian/Ubuntu server)

Point the DNS record for `mold.rscal.dev` at the server, open ports 80 and 443, then:

```sh
sudo ./deploy/install.sh you@example.com
```

Two places hold the install:

```
<install folder>/          the app only (default /opt/mold; may be an external drive)
  app/      server code, node_modules, pm2 config
  runtime/  private copy of Node.js 22
  config/   mold.env: site password hash and phone token (mode 640)
  data/     pm2 state and logs
  bin/      pm2 wrapper

/etc/nginx/sites-available/mold.rscal.dev   web server site (TLS, proxy to the app)
/etc/letsencrypt/                            certificate and renewal (certbot)
/var/www/html/.well-known/                   certificate challenge files
/etc/systemd/system/mold.service             starts the app at boot
```

The web server, certificate, and domain setup are standard system components and stay outside the install folder.

To install on an external drive, format it as ext4, xfs or btrfs and mount it without `noexec`, then pass its path:

```sh
sudo ./deploy/install.sh you@example.com /mnt/usb/mold
```

The service waits for that drive at boot (`RequiresMountsFor`). If the drive is unplugged, the relay stops until it's back. Nothing is lost, because recordings live on the phone.
Certbot's own timer renews the certificate and a hook reloads nginx.

The script asks for the site password once and prints the phone token. Re-running it updates
the app and keeps the password and token.

Check it:

```sh
curl -s https://mold.rscal.dev/healthz        # ok
<install folder>/bin/pm2 status                      # mold: online
sudo certbot renew --dry-run                  # certificate renewal test
```


## Local testing

```sh
npm install
PW=test-password-123456
HASH=$(printf '%s' "$PW" | node scripts/set-password.js)
MOLD_ENV_FILE=/nonexistent PORT=3000 DEVICE_TOKEN=dev SITE_PASSWORD_HASH="$HASH" npm start
```
