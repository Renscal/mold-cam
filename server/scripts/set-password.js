'use strict';
// Usage: node scripts/set-password.js   (reads the password from stdin, prints the hash)
const { hashPassword } = require('../src/password');
let input = '';
process.stdin.setEncoding('utf8');
process.stdin.on('data', (d) => (input += d));
process.stdin.on('end', () => {
  const pw = input.replace(/\r?\n$/, '');
  if (pw.length < 5) {
    console.error('Use a password of at least 5 characters.');
    process.exit(1);
  }
  console.log(hashPassword(pw));
});
