const { app, BrowserWindow, ipcMain, session } = require('electron');
const path = require('path');
const fs = require('fs');
const { execFile } = require('child_process');

const PORT = 8765;           // must match LinkServer.port in the phone app
let win = null;
let state = { state: 'starting' };
let forwarded = null;        // serial we already ran "adb forward" for

function adbPath() {
  const p = app.isPackaged
    ? path.join(process.resourcesPath, 'adb', 'adb.exe')
    : path.join(__dirname, 'adb', 'adb.exe');
  return fs.existsSync(p) ? p : 'adb';      // fall back to adb from PATH
}

function adb(args) {
  return new Promise((resolve) => {
    execFile(adbPath(), args, { windowsHide: true, timeout: 20000 }, (err, out, errOut) =>
      resolve({ err, out: String(out || ''), errOut: String(errOut || '') }));
  });
}

function publish(s) {
  state = s;
  if (win && !win.isDestroyed()) win.webContents.send('usb', state);
}

async function poll() {
  const r = await adb(['devices']);
  if (r.err && r.err.code === 'ENOENT') { forwarded = null; return publish({ state: 'noadb' }); }
  const rows = r.out.split(/\r?\n/).slice(1).map((l) => l.trim().split(/\s+/)).filter((p) => p.length >= 2);
  const ready = rows.find((p) => p[1] === 'device');
  if (ready) {
    const serial = ready[0];
    if (forwarded !== serial) {
      const f = await adb(['-s', serial, 'forward', 'tcp:' + PORT, 'tcp:' + PORT]);
      if (f.err) { forwarded = null; return publish({ state: 'error', msg: (f.errOut || String(f.err)).trim() }); }
      forwarded = serial;
    }
    return publish({ state: 'ready', serial });
  }
  forwarded = null;
  if (rows.find((p) => p[1] === 'unauthorized')) return publish({ state: 'unauthorized' });
  publish({ state: 'none' });
}

function loop() {
  poll().catch((e) => publish({ state: 'error', msg: String(e) })).finally(() => setTimeout(loop, 2000));
}

app.whenReady().then(() => {
  // the page is local; allow the File System Access API (folder picker / writing files) without extra prompts
  session.defaultSession.setPermissionRequestHandler((wc, perm, cb) => cb(true));
  session.defaultSession.setPermissionCheckHandler(() => true);

  win = new BrowserWindow({
    width: 1200, height: 900, backgroundColor: '#0b0d12', title: 'AstroCam PC Link', autoHideMenuBar: true,
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false }
  });
  win.loadFile(path.join(__dirname, 'src', 'index.html'));
  ipcMain.handle('usb:get', () => state);
  loop();
});

app.on('window-all-closed', async () => {
  try { await adb(['forward', '--remove', 'tcp:' + PORT]); } catch (e) { /* ignore */ }
  app.quit();
});
