// Sends the same messages as OpenBubbles relayserver 0.0.2, with made-up device data.
// Usage: node fake-iphone.mjs [https bridge origin]
import assert from 'node:assert';
import { execFileSync } from 'node:child_process';
const origin = process.argv[2] ?? 'http://127.0.0.1:8000';
const ps = f => execFileSync('powershell', ['-NoProfile','-ExecutionPolicy','Bypass','-File', new URL('../'+f, import.meta.url).pathname.slice(1)], {stdio:'ignore'});
const versions = { hardware_version:'iPhone7,2', software_name:'iPhone OS', software_version:'12.5.8', software_build_id:'TEST', unique_device_id:'TEST', serial_number:'TEST' };
const connect = state => new Promise((ok, bad) => {
  const ws = new WebSocket(origin.replace(/^http/, 'ws') + '/api/v1/provider'); let first = true; ws.pongs = 0;
  ws.onerror = () => bad(new Error('websocket failed'));
  ws.onopen = () => ws.send(JSON.stringify({ command:'register', id:null, data: state ?? {} }));
  ws.onmessage = e => { const m = JSON.parse(e.data);
    if (first) { first = false; return ok({ ws, data: m.data }); }
    if (m.command === 'pong') ws.pongs++;
    if (m.command === 'get-version-info') ws.send(JSON.stringify({ command:'response', id:m.id, data:{ versions } }));
    if (m.command === 'get-validation-data') ws.send(JSON.stringify({ command:'response', id:m.id, data:{ data:'VEVTVA==' } })); };
});
const call = (cmd, code) => fetch(`${origin}/api/v1/bridge/${cmd}`, { method:'POST', headers: code ? { authorization:`Bearer ${code}` } : {} });
const wait = ms => new Promise(r => setTimeout(r, ms));
const pass = t => console.log('PASS', t);

assert.equal((await call('get-version-info')).status, 400); pass('missing code gives 400, no token needed');
assert.equal((await call('get-version-info', 'AAAA-AAAA-AAAA-AAAA')).status, 404); pass('unknown code gives 404');
let { ws, data } = await connect(); assert.match(data.code, /^([2-9A-HJ-NP-Z]{4}-){3}[2-9A-HJ-NP-Z]{4}$/); assert.ok(data.secret); pass('iPhone registers and gets a code');
const state = { code: data.code, secret: data.secret };
let r = await call('get-version-info', state.code); assert.equal(r.status, 200); assert.deepEqual((await r.json()).versions, versions); pass('version request reaches the iPhone');
r = await call('get-validation-data', state.code); assert.equal(r.status, 200); assert.equal((await r.json()).data, 'VEVTVA=='); pass('validation request reaches the iPhone');
ws.send(JSON.stringify({ command:'ping', id:null, data:null })); await wait(1000); assert.equal(ws.pongs, 1); pass('keepalive');
ws.close(); await wait(1000);
assert.equal((await call('get-version-info', state.code)).status, 404); pass('offline iPhone gives 404');
if (!process.argv[2]) { ps('stop-bridge.ps1'); ps('start-bridge.ps1'); await wait(1000); }
({ ws, data } = await connect(state)); assert.equal(data.code, state.code);
assert.equal((await call('get-version-info', state.code)).status, 200); pass('same code works after reconnect' + (process.argv[2] ? '' : ' and bridge restart'));
const bad = await connect({ code: state.code, secret: 'AAAA' }); assert.equal(bad.data.error, 'invalid token');
assert.equal((await call('get-version-info', state.code)).status, 200); pass('wrong secret cannot take over a code');
ws.close(); bad.ws.close();
