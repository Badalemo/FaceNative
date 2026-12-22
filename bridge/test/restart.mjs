// Saves or reuses a simulated iPhone registration in a separate process from the restart.
import fs from 'node:fs';
const [,, mode, file] = process.argv; const o = 'http://127.0.0.1:8000';
const state = mode === 'reuse' ? JSON.parse(fs.readFileSync(file)) : {};
const ws = new WebSocket(o.replace('http','ws') + '/api/v1/provider');
ws.onerror = e => { console.log('FAIL websocket', e.message ?? ''); process.exit(1); };
ws.onopen = () => ws.send(JSON.stringify({ command:'register', id:null, data:state }));
ws.onmessage = e => { const d = JSON.parse(e.data).data; if (!d.code) { console.log('FAIL', d); process.exit(1); }
  if (mode === 'save') fs.writeFileSync(file, JSON.stringify({ code:d.code, secret:d.secret })); else if (d.code !== state.code) { console.log('FAIL code changed'); process.exit(1); }
  console.log('PASS', mode); ws.close(); };
