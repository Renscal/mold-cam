'use strict';
const fs = require('fs');

/** Loads KEY=VALUE lines from an env file into process.env (existing variables win). */
function loadEnvFile(file) {
  if (!fs.existsSync(file)) return;
  for (const raw of fs.readFileSync(file, 'utf8').split('\n')) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    const eq = line.indexOf('=');
    if (eq < 1) continue;
    const key = line.slice(0, eq).trim();
    if (process.env[key] === undefined) process.env[key] = line.slice(eq + 1).trim();
  }
}

const path = require('path');
const STATE = process.env.MOLD_STATE || '/var/lib/mold';
loadEnvFile(process.env.MOLD_ENV_FILE || path.join(STATE, 'config', 'mold.env'));

module.exports = {
  port: parseInt(process.env.PORT || '3000', 10),
  host: process.env.HOST || '127.0.0.1',
  deviceToken: process.env.DEVICE_TOKEN || '',
  passwordHash: process.env.SITE_PASSWORD_HASH || '',
  sessionDays: 7,
};
