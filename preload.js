// ENIGMA Desktop IPC Bridge
(function() {
  try {
    const { contextBridge, ipcRenderer } = require('electron');
    if (ipcRenderer) {
      const api = {
        openPatcher: () => {
          try { ipcRenderer.send('enigma-open-patcher'); } catch {}
        },
        clearCache: () => {
          try { return ipcRenderer.invoke('enigma-clear-cache'); } catch { return Promise.resolve(false); }
        },
        isFullScreen: () => {
          try { return ipcRenderer.invoke('enigma-get-fullscreen'); } catch { return Promise.resolve(false); }
        },
        setFullScreen: (flag) => {
          try { return ipcRenderer.invoke('enigma-set-fullscreen', Boolean(flag)); } catch { return Promise.resolve(false); }
        },
        toggleFullScreen: () => {
          try { return ipcRenderer.invoke('enigma-toggle-fullscreen'); } catch { return Promise.resolve(false); }
        },
        onFullScreenChange: (cb) => {
          if (typeof cb !== 'function') return () => {};
          const handler = (_evt, isFs) => cb(Boolean(isFs));
          try {
            ipcRenderer.on('enigma-fullscreen-changed', handler);
            return () => {
              try { ipcRenderer.removeListener('enigma-fullscreen-changed', handler); } catch {}
            };
          } catch {
            return () => {};
          }
        }
      };
      if (process.contextIsolated && contextBridge) {
        contextBridge.exposeInMainWorld('electronAPI', api);
      } else if (typeof window !== 'undefined') {
        window.electronAPI = api;
      }
    }
  } catch {}
})();
