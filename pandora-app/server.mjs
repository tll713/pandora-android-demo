import http from 'node:http';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const root = fileURLToPath(new URL('.', import.meta.url));
const allowed = new Set(['index.html', 'favicon.svg', 'src/app.js', 'src/domain.js', 'src/date-picker.js', 'src/crm.js', 'src/style.css', 'src/mobile.css']);
const types = { '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.svg': 'image/svg+xml' };
const host = process.env.PANDORA_HOST || '127.0.0.1';
const port = Number(process.env.PANDORA_PORT ?? 5173);
const extraConnectOrigins = (process.env.PANDORA_API_ORIGIN || '')
  .split(',')
  .map(v => v.trim())
  .filter(v => /^https?:\/\/[a-zA-Z0-9.\-:\[\]]+$/.test(v));
const connectSrc = ["'self'", 'http://localhost:8080', 'http://127.0.0.1:8080', ...extraConnectOrigins].join(' ');
const server = http.createServer(async (req, res) => {
  try {
    if (!['GET', 'HEAD'].includes(req.method)) { res.writeHead(405); res.end(); return; }
    const pathname = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
    const file = pathname === '/' ? 'index.html' : pathname.slice(1);
    if (!allowed.has(file)) { res.writeHead(404); res.end('Not found'); return; }
    const body = await readFile(path.join(root, file));
    res.writeHead(200, {
      'Content-Type': types[path.extname(file)] || 'application/octet-stream',
      'Cache-Control': 'no-cache',
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'same-origin',
      'Content-Security-Policy': `default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src ${connectSrc}; object-src 'none'; base-uri 'self'; frame-ancestors 'none'`
    });
    res.end(req.method === 'HEAD' ? undefined : body);
  } catch { res.writeHead(400); res.end('Bad request'); }
});
server.listen(port, host, () => {
  const addr = server.address();
  const actualPort = typeof addr === 'object' && addr ? addr.port : port;
  const displayHost = host === '0.0.0.0' ? '127.0.0.1' : host;
  console.log(`Pandora is ready at http://${displayHost}:${actualPort}`);
});
