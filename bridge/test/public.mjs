// Runs the simulated iPhone test through the public Funnel address: node public.mjs <host> <public ip>
import dns from 'node:dns'; const [,, host, ip] = process.argv; const orig = dns.lookup;
dns.lookup = (h, o, cb) => { if (typeof o === 'function') { cb = o; o = {}; } if (h !== host) return orig(h, o, cb); return o.all ? cb(null, [{ address: ip, family: 4 }]) : cb(null, ip, 4); };
process.argv[2] = `https://${host}`; await import('./fake-iphone.mjs');
