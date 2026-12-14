const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const express = require('express');

const app = express();

//Serve static files from the webpack output and resources
app.use(express.static('composeApp/build/processedResources/js/main'));
app.use(express.static('composeApp/build/kotlin-webpack/js/developmentExecutable'));

// For root route, serve the index.html
app.get('/', (req, res) => {
    res.sendFile(path.join(__dirname, 'composeApp/build/processedResources/js/main/index.html'));
});

// HTTPS with a per-developer self-signed certificate. The certificate is
// never committed (*.pem is gitignored): it is generated on first run with
// scripts/generate-dev-cert.sh. Without openssl the server still starts, over
// plain HTTP — fine on localhost (already a secure context), but WebXR from a
// phone on the LAN needs HTTPS.
const keyPath = path.join(__dirname, 'localhost-key.pem');
const certPath = path.join(__dirname, 'localhost-cert.pem');

function ensureDevCertificate() {
    if (fs.existsSync(keyPath) && fs.existsSync(certPath)) return true;
    try {
        require('child_process').execFileSync(
            path.join(__dirname, 'scripts', 'generate-dev-cert.sh'),
            { stdio: 'inherit' },
        );
    } catch (e) {
        console.warn(`⚠️  Could not generate a dev certificate (${e.message}).`);
    }
    return fs.existsSync(keyPath) && fs.existsSync(certPath);
}

const useHttps = ensureDevCertificate();
const server = useHttps
    ? https.createServer({ key: fs.readFileSync(keyPath), cert: fs.readFileSync(certPath) }, app)
    : http.createServer(app);
const scheme = useHttps ? 'https' : 'http';

const PORT = 3000;
server.listen(PORT, '0.0.0.0', () => {
    console.log(`🚀 ${scheme.toUpperCase()} Server running at:`);
    console.log(`   ${scheme}://localhost:${PORT}`);
    console.log(`   ${scheme}://0.0.0.0:${PORT} (accessible from network)`);
    if (!useHttps) {
        console.log('   (HTTP only: WebXR from another device needs HTTPS — install openssl and restart)');
    }
    console.log('');
    console.log('📱 To test on Android:');
    console.log('   1. Find your local IP: ifconfig | grep "inet "');
    console.log(`   2. Open ${scheme}://YOUR_IP:3000 on your Android device`);
    console.log('   3. Accept the self-signed certificate warning');
});