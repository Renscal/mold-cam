// pm2 definition for the app. Started by install.sh.
// The install folder is the folder this file is in.
const ROOT = __dirname;

module.exports = {
  apps: [
    {
      name: 'mold',
      script: `${ROOT}/src/server.js`,
      cwd: ROOT,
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
