// notify: a tiny SMS service for the Kubernetes labs. No dependencies: Node's own http module.
// Endpoints: GET / · GET /health · GET /ready · POST /send · GET /config · POST /admin/{break,fix,unready,ready}
const http = require('http');
const fs = require('fs');
const os = require('os');

const PORT = Number(process.env.PORT || 8080);
const VERSION = process.env.APP_VERSION || 'dev';
const STARTUP_DELAY = Number(process.env.STARTUP_DELAY_SECONDS || 0);
const LOG_LEVEL = process.env.LOG_LEVEL || 'info';
const CONFIG_FILE = process.env.CONFIG_FILE || '/etc/notify/config.yaml';

let started = false;      // becomes true after STARTUP_DELAY_SECONDS
let broken = false;       // POST /admin/break makes /health fail (simulates a stuck process)
let unready = false;      // POST /admin/unready makes /ready fail (simulates a busy or warming instance)
let sent = 0;
let shuttingDown = false;

const log = (level, msg) => {
  if (level === 'debug' && LOG_LEVEL !== 'debug') return;
  console.log(`${new Date().toISOString()} ${level.toUpperCase()} notify ${VERSION} ${msg}`);
};
const json = (res, code, body) => { res.writeHead(code, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(body) + '\n'); };
const who = () => ({ service: 'notify', version: VERSION, pod: os.hostname() });

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  log('debug', `${req.method} ${url.pathname}`);
  if (req.method === 'GET' && url.pathname === '/') return json(res, 200, { ...who(), sent });
  if (url.pathname === '/health') {
    if (broken) return json(res, 500, { status: 'DOWN' });
    if (!started) return json(res, 503, { status: 'STARTING' });   // what a startup probe waits for
    return json(res, 200, { status: 'UP' });
  }
  if (url.pathname === '/ready') {
    if (!started || unready || shuttingDown) return json(res, 503, { ready: false, started, unready, shuttingDown });
    return json(res, 200, { ready: true });
  }
  if (req.method === 'GET' && url.pathname === '/config') {
    let file = null;
    try { file = fs.readFileSync(CONFIG_FILE, 'utf8'); } catch (e) { /* no file mounted */ }
    return json(res, 200, {
      LOG_LEVEL, SMS_GATEWAY_URL: process.env.SMS_GATEWAY_URL || null,
      SMS_API_KEY: process.env.SMS_API_KEY ? '***set***' : null, configFile: CONFIG_FILE, configFileContent: file,
    });
  }
  if (req.method === 'POST' && url.pathname === '/send') {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      let msg = {};
      try { msg = JSON.parse(body || '{}'); } catch (e) { return json(res, 400, { error: 'invalid JSON' }); }
      sent += 1;
      log('info', `SMS to ${msg.to || 'unknown'}: ${msg.text || ''} (gateway ${process.env.SMS_GATEWAY_URL || 'none'})`);
      json(res, 200, { ...who(), sent: true, count: sent });
    });
    return;
  }
  if (req.method === 'POST' && url.pathname.startsWith('/admin/')) {
    const op = url.pathname.slice(7);
    if (op === 'break') broken = true; else if (op === 'fix') broken = false;
    else if (op === 'unready') unready = true; else if (op === 'ready') unready = false;
    else return json(res, 404, { error: 'unknown admin action' });
    log('info', `admin: ${op}`);
    return json(res, 200, { ...who(), broken, unready });
  }
  json(res, 404, { error: 'not found' });
});

server.listen(PORT, () => {
  log('info', `listening on ${PORT}, ready in ${STARTUP_DELAY}s`);
  setTimeout(() => { started = true; log('info', 'started: ready for traffic'); }, STARTUP_DELAY * 1000);
});

// Graceful shutdown: on SIGTERM stop accepting connections, finish in-flight requests, then exit.
process.on('SIGTERM', () => {
  shuttingDown = true;
  log('info', 'SIGTERM received: finishing in-flight requests');
  server.close(() => { log('info', 'bye'); process.exit(0); });
  setTimeout(() => process.exit(0), 10000).unref();
});
