# mold-cam

Timelapse camera app for Android, plus the password-protected web relay that serves it at
`mold.rscal.dev`.

- [`android/`](android): the app. It records timelapses, serves a local web page, and connects
  to the relay. Build with `./gradlew :app:assembleDebug`.
- [`server/`](server): the relay (Node.js, pm2, nginx, Let's Encrypt). See [`server/README.md`](server/README.md).

## Install the server

On a Debian or Ubuntu machine, as your normal user:

```sh
sh bootstrap.sh                                      # add --email you@example.com only if certbot has no account yet
```

That downloads this repository into the current folder and runs `server/install.sh`. The app runs from
`server/`, and the secrets, Node and pm2 state go to `/var/lib/mold`. To put it on an external drive, run the same command from a folder on that drive.
The installer asks for the site password and prints the phone token.

Recordings and the live camera stay on the phone. The server keeps only the login page and its secrets.
