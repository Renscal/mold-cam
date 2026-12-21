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

Run the installer from this folder. It installs the server into this same folder:

```sh
sudo ./install.sh                                  # asks for the site password once
sudo ./install.sh --email you@example.com          # only if certbot has no account yet
```

Point the DNS record for `mold.rscal.dev` at the server and open ports 80 and 443 first.

The site uses port 443 by default. nginx picks the site by name, so other sites on the same server can share it.
To use another port, set `MOLD_HTTPS_PORT`: `sudo MOLD_HTTPS_PORT=9443 ./install.sh`. Port 80 is still
used for the certificate challenge and the redirect, so it must reach this server.

The app runs from the folder the installer is in. That can be an external drive formatted as any
filesystem, including exFAT or NTFS. Everything that needs real Unix permissions or symlinks stays on the
system disk, in `/var/lib/mold` (ext4, xfs or btrfs):

```
/var/lib/mold/runtime/   private Node.js 22
/var/lib/mold/config/    mold.env: site password hash and phone token (mode 640)
/var/lib/mold/data/pm2/  pm2 state and logs
/var/lib/mold/bin/pm2    pm2 wrapper
```

Dependencies are installed with `--no-bin-links`, so no symlinks are needed on the app folder.

Outside it, where nginx and certbot expect them:

- `/etc/nginx/sites-available/mold.rscal.dev`: the web server site
- `/etc/letsencrypt/`: the certificate and its renewal (certbot's timer, with a hook that reloads nginx)
- `/var/www/html/.well-known/`: challenge files for issuing the certificate
- `/etc/systemd/system/mold.service`: starts the app at boot

The app folder must be readable by the `mold` user. The service waits for that drive at boot.

Check it:

```sh
curl -s https://mold.rscal.dev/healthz   # ok
/var/lib/mold/bin/pm2 status                  # mold: online
sudo certbot renew --dry-run                  # certificate renewal test
```

Re-running the installer updates the app and keeps the password, token, and certificate.

## Files

| Path | Purpose |
| --- | --- |
| `src/server.js` | HTTP routes, login sessions, phone WebSocket, request relay |
| `src/config.js` | loads `config/mold.env` |
| `src/password.js` | scrypt password hashing |
| `public/login.html` | password page (the only page the server itself serves) |
| `public/offline.html` | shown when the phone isn't connected |
| `ecosystem.config.js` | pm2 definition for the app (runs as the `mold` user) |
| `install.sh` | installer |
| `deploy/nginx-*.conf` | nginx site templates (HTTP for the challenge, then HTTPS) |
| `scripts/set-password.js` | makes a password hash |

## Security notes

- Site access needs the password. Sessions are HttpOnly, Secure, SameSite=Strict cookies that
  last 7 days. Login is limited to 8 failed tries per IP per 15 minutes.
- The phone authenticates with `DEVICE_TOKEN` (`Authorization: Bearer`). Use a different
  token from the site password.
- Node listens only on 127.0.0.1. Only nginx is public.
- To change the password: `printf '%s' 'NEW PASSWORD' | /var/lib/mold/runtime/node/bin/node scripts/set-password.js`,
  copy the output into `SITE_PASSWORD_HASH` in `/var/lib/mold/config/mold.env`, then `/var/lib/mold/bin/pm2 restart mold`.
  Restarting also logs out all sessions.

## Local testing

```sh
npm install
mkdir -p config
printf 'PORT=3000\nDEVICE_TOKEN=dev\nSITE_PASSWORD_HASH=%s\n' "$(printf '%s' test-password-123456 | node scripts/set-password.js)" > config/mold.env
MOLD_ENV_FILE=config/mold.env npm start
```
