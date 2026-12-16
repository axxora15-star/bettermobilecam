const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('astroUSB', {
  port: 8765,
  get: () => ipcRenderer.invoke('usb:get'),
  onChange: (cb) => ipcRenderer.on('usb', (_e, s) => cb(s))
});
