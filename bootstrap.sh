#!/bin/sh
# Downloads mold-cam into the current folder, then installs the server.
# Usage (run as your normal user, not root):  sh bootstrap.sh you@example.com [install folder]
set -eu
[ "$(id -u)" -ne 0 ] || { echo "Run this as your normal user; it asks for sudo when needed."; exit 1; }
[ "$#" -ge 1 ] || { echo "Usage: sh bootstrap.sh <email for certificate notices> [install folder]"; exit 1; }
command -v git >/dev/null 2>&1 || { echo "git is needed first: sudo apt-get install -y git"; exit 1; }
[ ! -e mold-cam ] || { echo "mold-cam already exists here. Update it with: git -C mold-cam pull"; exit 1; }
git clone --depth 1 https://github.com/Renscal/mold-cam.git mold-cam
sudo sh mold-cam/server/deploy/install.sh "$@"
