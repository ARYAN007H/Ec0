// Preview server for Node-based sandboxes (AI Studio).
// Serves a minimal monochrome studio workspace overview on `/` (HTTP 200)
// and serves `README.md` and `docs/` statically.
// The real ec0 build/test pipeline is Gradle (:core, :ui, :desktop, :android-app).
const http = require("http");
const fs = require("fs");
const path = require("path");

const repoRoot = __dirname;
const docsRoot = path.join(repoRoot, "docs");
const port = 3000;

const types = {
  ".md": "text/markdown; charset=utf-8",
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".svg": "image/svg+xml",
  ".pem": "text/plain; charset=utf-8",
  ".proto": "text/plain; charset=utf-8",
  ".yaml": "text/yaml; charset=utf-8",
  ".yml": "text/yaml; charset=utf-8",
};

const indexHtml = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>ec0 — Android ↔ Linux Continuity Suite</title>
  <style>
    :root {
      --bg: #0b0c0e;
      --surface: #14171b;
      --border: #23272e;
      --text: #f3f4f6;
      --muted: #8e95a2;
      --accent: #5be095;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      background: var(--bg);
      color: var(--text);
      font-family: -apple-system, BlinkMacSystemFont, "Inter", "Segoe UI", Roboto, sans-serif;
      display: flex;
      justify-content: center;
      padding: 40px 20px;
    }
    main {
      width: 100%;
      max-width: 780px;
      display: flex;
      flex-direction: column;
      gap: 20px;
    }
    .header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 16px;
      padding-bottom: 16px;
      border-bottom: 1px solid var(--border);
    }
    .brand {
      display: flex;
      align-items: center;
      gap: 12px;
    }
    .logo {
      padding: 6px 12px;
      border-radius: 10px;
      background: #1b1f25;
      border: 1px solid var(--border);
      font-weight: 700;
      font-size: 16px;
      letter-spacing: -0.02em;
    }
    .status {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      font-size: 13px;
      color: var(--muted);
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    }
    .dot {
      width: 8px;
      height: 8px;
      border-radius: 999px;
      background: var(--accent);
    }
    h1 {
      margin: 0;
      font-size: 22px;
      font-weight: 600;
      letter-spacing: -0.02em;
    }
    p {
      margin: 6px 0 0;
      color: var(--muted);
      font-size: 14px;
      line-height: 1.55;
    }
    .grid {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
      gap: 12px;
    }
    .card {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 12px;
      padding: 16px;
    }
    .card h2 {
      margin: 0 0 6px;
      font-size: 14px;
      font-weight: 600;
    }
    .card p {
      font-size: 13px;
      margin: 0;
    }
    pre {
      margin: 10px 0 0;
      padding: 12px 14px;
      background: #08090b;
      border: 1px solid var(--border);
      border-radius: 8px;
      color: #d1d5db;
      font-size: 12.5px;
      overflow-x: auto;
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    }
    a {
      color: var(--text);
      text-decoration: none;
      border-bottom: 1px solid var(--border);
    }
    a:hover {
      border-bottom-color: var(--text);
    }
    .links {
      display: flex;
      flex-wrap: wrap;
      gap: 16px;
      font-size: 13px;
      color: var(--muted);
    }
  </style>
</head>
<body>
  <main>
    <div class="header">
      <div class="brand">
        <div class="logo">ec0</div>
        <div>
          <h1>Android ↔ Linux Continuity Suite</h1>
          <p>Kotlin &amp; Compose Multiplatform workspace</p>
        </div>
      </div>
      <div class="status"><span class="dot"></span>Gradle verified</div>
    </div>

    <div class="grid">
      <div class="card">
        <h2>Encrypted Bulk Data Plane</h2>
        <p>Dedicated AEAD-encrypted binary TCP bulk plane + disk-backed VFS streaming with SHA-256 verification.</p>
      </div>
      <div class="card">
        <h2>Hybrid Screen Mirroring</h2>
        <p>Zero-ADB Android MediaProjection baseline with automatic Wireless/USB ADB upgrade &amp; in-app pairing.</p>
      </div>
      <div class="card">
        <h2>Linux System Integration</h2>
        <p>Direct /dev/uinput with 1-click pkexec setup, fixed MPRIS2 media bridge, PipeWire webcam &amp; WebDAV mount.</p>
      </div>
      <div class="card">
        <h2>Minimal Monochrome Studio</h2>
        <p>Obsidian dark &amp; crisp white Compose UI across desktop and Android with verified core pillars only.</p>
      </div>
    </div>

    <div class="card">
      <h2>Build &amp; Run Locally (Gradle)</h2>
      <pre>./gradlew :desktop:run
./gradlew :desktop:packageReleaseDistributionForCurrentOS
./gradlew :android-app:assembleRelease
./gradlew :core:jvmTest :desktop:jvmTest :android-app:testDebugUnitTest</pre>
    </div>

    <div class="links">
      <a href="/README.md">README.md</a>
      <a href="/docs/engine/design.md">Engine Design</a>
      <a href="/docs/security-audit.md">Security Audit</a>
    </div>
  </main>
</body>
</html>`;

http
  .createServer((req, res) => {
    let rel = "/";
    try {
      rel = decodeURIComponent((req.url || "/").split("?")[0]);
    } catch {
      res.writeHead(400, { "Content-Type": "text/plain; charset=utf-8" }).end("bad request");
      return;
    }

    if (rel === "/" || rel === "/index.html") {
      res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
      res.end(indexHtml);
      return;
    }

    if (rel === "/README.md") {
      fs.readFile(path.join(repoRoot, "README.md"), (err, data) => {
        if (err) {
          res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" }).end("not found");
          return;
        }
        res.writeHead(200, { "Content-Type": "text/markdown; charset=utf-8" });
        res.end(data);
      });
      return;
    }

    const stripped = rel.startsWith("/docs/") ? rel.slice("/docs".length) : rel;
    let file = path.normalize(path.join(docsRoot, stripped));
    if (!file.startsWith(docsRoot)) {
      res.writeHead(403, { "Content-Type": "text/plain; charset=utf-8" }).end("forbidden");
      return;
    }
    if (!path.extname(file)) file += ".md";

    fs.readFile(file, (err, data) => {
      if (err) {
        res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
        res.end("not found: " + rel);
        return;
      }
      res.writeHead(200, {
        "Content-Type": types[path.extname(file)] || "application/octet-stream",
      });
      res.end(data);
    });
  })
  .listen(port, "0.0.0.0", () => {
    console.log(`ec0 workspace preview listening on http://0.0.0.0:${port}`);
  });
