// pm2 definition for the app. Started by deploy/install.sh.
// The install folder (may be on an external drive). Set by deploy/install.sh via MOLD_ROOT.
const ROOT = process.env.MOLD_ROOT || '/opt/mold';

module.exports = {
  apps: [
    {
      name: 'mold',
      script: `${ROOT}/app/src/server.js`,
      cwd: `${ROOT}/app`,
      interpreter: `${ROOT}/runtime/node/bin/node`,
      uid: 'mold', // the server runs unprivileged
      gid: 'mold',
      exec_mode: 'fork',
      instances: 1,
      autorestart: true,
      max_memory_restart: '300M',
      time: true,
      env: {
        NODE_ENV: 'production',
        MOLD_ROOT: ROOT,
        MOLD_ENV_FILE: `${ROOT}/config/mold.env`,
      },
    },
  ],
};
