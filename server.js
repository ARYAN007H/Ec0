// Zero-dependency Node.js preview server for the ec0 Interactive Showcase & 3-Way Comparison Landing Page.
// Serves /web/* (index.html, styles.css, app.js, core-logic.mjs) on port 3000, plus README.md and /docs/*.
const http = require("http");
const fs = require("fs");
const path = require("path");

const repoRoot = __dirname;
const webRoot = path.join(repoRoot, "web");
const docsRoot = path.join(repoRoot, "docs");
const port = Number(process.env.PORT_APP || 3000);

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".mjs": "text/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".md": "text/markdown; charset=utf-8",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".svg": "image/svg+xml",
  ".ico": "image/x-icon",
};

function serveFile(res, filePath) {
  fs.readFile(filePath, (err, data) => {
    if (err) {
      res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
      res.end("Not found");
      return;
    }
    const ext = path.extname(filePath).toLowerCase();
    res.writeHead(200, {
      "Content-Type": MIME[ext] || "application/octet-stream",
      "Cache-Control": "no-cache",
    });
    res.end(data);
  });
}

const server = http.createServer((req, res) => {
  let reqPath = "/";
  try {
    reqPath = decodeURIComponent((req.url || "/").split("?")[0]);
  } catch {
    res.writeHead(400, { "Content-Type": "text/plain; charset=utf-8" }).end("Bad request");
    return;
  }

  if (reqPath === "/health") {
    res.writeHead(200, { "Content-Type": "application/json; charset=utf-8" });
    res.end(JSON.stringify({ status: "ok", app: "ec0-showcase" }));
    return;
  }

  if (reqPath === "/" || reqPath === "/index.html") {
    serveFile(res, path.join(webRoot, "index.html"));
    return;
  }

  if (reqPath.startsWith("/web/")) {
    const candidate = path.normalize(path.join(webRoot, reqPath.slice("/web/".length)));
    if (!candidate.startsWith(webRoot)) {
      res.writeHead(403, { "Content-Type": "text/plain; charset=utf-8" }).end("Forbidden");
      return;
    }
    serveFile(res, candidate);
    return;
  }

  if (reqPath === "/README.md") {
    serveFile(res, path.join(repoRoot, "README.md"));
    return;
  }

  const stripped = reqPath.startsWith("/docs/") ? reqPath.slice("/docs".length) : reqPath;
  let docFile = path.normalize(path.join(docsRoot, stripped));
  if (!docFile.startsWith(docsRoot)) {
    res.writeHead(403, { "Content-Type": "text/plain; charset=utf-8" }).end("Forbidden");
    return;
  }
  if (!path.extname(docFile)) docFile += ".md";
  serveFile(res, docFile);
});

server.listen(port, "0.0.0.0", () => {
  console.log(`ec0 showcase & benchmark app listening on http://0.0.0.0:${port}`);
});
