const fs = require('fs');
const path = require('path');

// WebXR requires a secure context, so local development serves over HTTPS.
// A per-developer certificate (scripts/generate-dev-cert.sh; *.pem is
// gitignored and never committed) is used when present; otherwise
// webpack-dev-server generates its own self-signed certificate. This file is
// also evaluated by production builds on CI, where devServer is unused.
const keyPath = path.join(__dirname, '../../../../localhost-key.pem');
const certPath = path.join(__dirname, '../../../../localhost-cert.pem');

config.devServer = {
    ...config.devServer,
    host: '0.0.0.0',
    port: 3000,
    allowedHosts: 'all',
    hot: true,
    liveReload: true,
};

config.devServer.server =
    fs.existsSync(keyPath) && fs.existsSync(certPath)
        ? {
              type: 'https',
              options: {
                  key: fs.readFileSync(keyPath),
                  cert: fs.readFileSync(certPath),
              },
          }
        : // No certificate on disk: webpack-dev-server creates and caches a
          // self-signed one itself, so the dev loop never needs a committed key.
          'https';
