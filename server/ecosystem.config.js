// pm2 definition for the app. Started by install.sh.
// The app runs from the folder this file is in. Secrets, Node and pm2 state live in STATE.
const ROOT = __dirname;
const STATE = process.env.MOLD_STATE || '/var/lib/mold';

module.exports = {
  apps: [
    {
      name: 'mold',
      script: `${ROOT}/src/server.js`,
      cwd: ROOT,
      interpreter: `${STATE}/runtime/node/bin/node`,
      uid: 'mold', // the server runs unprivileged
      gid: 'mold',
      exec_mode: 'fork',
      instances: 1,
      autorestart: true,
      max_memory_restart: '300M',
      time: true,
      env: {
        NODE_ENV: 'production',
        MOLD_STATE: STATE,
        MOLD_ENV_FILE: `${STATE}/config/mold.env`,
      },
    },
  ],
};
