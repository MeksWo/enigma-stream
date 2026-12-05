const { app, BrowserWindow, session, ipcMain, shell } = require('electron');
const path = require('path');
const fs = require('fs');

if (process.platform === 'win32') {
  app.setAppUserModelId('com.enigma.cinema');
}

// Keep Windows DirectComposition active (avoids Windows 11 Alt+Tab / Discord WGC ghost duplicate windows)
// while disabling ONLY DirectComposition hardware video overlays (MPO) so <video> never occludes DOM subtitles/HUD
app.commandLine.appendSwitch('disable_direct_composition_video_overlays', '1');
app.commandLine.appendSwitch('disable_direct_composition_sw_video_overlays', '1');
app.commandLine.appendSwitch('disable_direct_composition_letterbox_video_optimization', '1');
app.commandLine.appendSwitch('disable-features', 'BlockThirdPartyCookies,SameSiteByDefaultCookies,CookiesWithoutSameSiteMustBeSecure,OriginAgentCluster,DirectCompositionLetterboxVideoOptimization,DirectCompositionSoftwareOverlays,DirectCompositionUnlimitedOverlays');
app.commandLine.appendSwitch('enable-features', 'PlatformHEVCDecoderSupport');
app.commandLine.appendSwitch('disable-site-isolation-trials');
app.commandLine.appendSwitch('disable-background-timer-throttling');
app.commandLine.appendSwitch('disable-renderer-backgrounding');
app.commandLine.appendSwitch('allow-running-insecure-content');
app.commandLine.appendSwitch('ignore-certificate-errors');
// Bound Chromium HTTP & media caches so RAM/disk/pagefile cannot bloat over long sessions
app.commandLine.appendSwitch('disk-cache-size', '104857600');
app.commandLine.appendSwitch('media-cache-size', '67108864');

// Single-instance lock to prevent duplicate processes or port conflicts
let serverInstance = null;
const gotTheLock = app.requestSingleInstanceLock();
if (!gotTheLock) {
  app.quit();
  process.exit(0);
}
// Start local backend server only in the primary instance
serverInstance = require('./server');

let mainWindow;
let lastFsToggleAt = 0;

function toggleMainWindowFullScreen() {
  if (!mainWindow || mainWindow.isDestroyed()) return false;
  const now = Date.now();
  if (now - lastFsToggleAt < 250) return mainWindow.isFullScreen();
  lastFsToggleAt = now;
  const next = !mainWindow.isFullScreen();
  mainWindow.setFullScreen(next);
  return next;
}

// Precise ad, popunder, and tracker domains (matched by hostname to avoid blocking stream/subtitle URLs)
const BLOCKED_DOMAINS = [
  'propellerads.com',
  'popads.net',
  'popcash.net',
  'jackpotlink.com',
  'coinflip.com',
  'adsterra.com',
  'monetag.com',
  'exdynsrv.com',
  'highcpmrevenuenetwork.com',
  'alwingulla.com',
  'whomeeno.com',
  'doubleclick.net',
  'trafficjunky.net',
  'mobicow.com',
  'adnxs.com',
  'cpmstar.com',
  'vidoomy.com',
  'histats.com',
  'amung.us',
  'hilltopads.com',
  'adbuffs.com',
  'admaven.com',
  'clickadu.com',
  'adcash.com',
  'adkeeper.com'
];

function handleExternalPopup(url) {
  try {
    const parsed = new URL(String(url || ''));
    if (parsed.protocol === 'https:' && /(?:^|\.)imdb\.com$/i.test(parsed.hostname)) {
      shell.openExternal(parsed.href).catch(() => {});
    }
  } catch {}
  return { action: 'deny' };
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1366,
    height: 850,
    minWidth: 1024,
    minHeight: 700,
    fullscreen: false,
    fullscreenable: true,
    show: false,
    backgroundColor: '#141414',
    title: 'ENIGMA',
    icon: path.join(__dirname, 'public', 'icon.png'),
    autoHideMenuBar: true,
    webPreferences: {
      nodeIntegration: false,
      contextIsolation: true,
      webSecurity: false, // Disables CORS/ancestor restrictions on streams
      allowRunningInsecureContent: true,
      backgroundThrottling: false,
      preload: path.join(__dirname, 'preload.js')
    }
  });

  mainWindow.once('ready-to-show', () => {
    if (!mainWindow || mainWindow.isDestroyed()) return;
    mainWindow.maximize();
    mainWindow.show();
  });

  const emitFullScreenState = () => {
    if (!mainWindow || mainWindow.isDestroyed()) return;
    try {
      mainWindow.webContents.send('enigma-fullscreen-changed', mainWindow.isFullScreen());
    } catch {}
  };
  mainWindow.on('enter-full-screen', emitFullScreenState);
  mainWindow.on('leave-full-screen', emitFullScreenState);

  mainWindow.webContents.on('before-input-event', (event, input) => {
    if (input.type === 'keyDown' && input.key === 'F11' && !input.control && !input.alt && !input.meta) {
      event.preventDefault();
      toggleMainWindowFullScreen();
    }
  });

  // 1. AIRTIGHT POPUP DESTROYER: Blocks any window.open or target="_blank" attempt (except IMDb info links)
  mainWindow.webContents.setWindowOpenHandler(({ url }) => handleExternalPopup(url));

  // 2. PREVENT TOP-LEVEL REDIRECT: Once loaded, the main window can NEVER be navigated away or reloaded by an embed frame
  let isAppLoaded = false;
  mainWindow.webContents.on('did-finish-load', () => {
    isAppLoaded = true;
  });

  mainWindow.webContents.on('will-navigate', (event, url) => {
    if (isAppLoaded) {
      event.preventDefault();
      console.log('[ENIGMA Native Shield] Blocked top-level navigation to:', url);
    }
  });

  // 3. NETWORK FILTER: Blocks third-party popup/ad tracker hosts without touching local API or legit CDNs
  session.defaultSession.webRequest.onBeforeRequest({ urls: ['*://*/*'] }, (details, callback) => {
    let host = '';
    try { host = new URL(details.url).hostname.toLowerCase(); } catch {}
    if (!host || host === '127.0.0.1' || host === 'localhost') {
      return callback({ cancel: false });
    }
    const url = details.url.toLowerCase();
    const isAd = BLOCKED_DOMAINS.some(d => host === d || host.endsWith('.' + d)) ||
                 url.includes('disable-devtool') ||
                 url.includes('smartcpm') ||
                 url.includes('popads_cpo') ||
                 url.includes('utm_source=propeller') ||
                 url.includes('utm_source=popads');

    if (isAd) {
      return callback({ cancel: true });
    }
    callback({ cancel: false });
  });

  // 4. SMART REFERER & ORIGIN SPOOFING: Ensures embed players (like VixSrc) validate successfully
  session.defaultSession.webRequest.onBeforeSendHeaders((details, callback) => {
    const requestHeaders = { ...details.requestHeaders };

    try {
      const parsedUrl = new URL(details.url);
      if (parsedUrl.protocol.startsWith('http')) {
        const originDomain = `${parsedUrl.protocol}//${parsedUrl.host}`;
        const ref = requestHeaders['Referer'] || requestHeaders['referer'] || '';

        // If referer is missing or leaks local Electron host (127.0.0.1 or localhost),
        // provide the provider's own origin domain so embed players (like VixSrc, VidLink) validate successfully
        if (!ref || ref.includes('127.0.0.1') || ref.includes('localhost')) {
          requestHeaders['Referer'] = `${originDomain}/`;
          requestHeaders['Origin'] = originDomain;
        }
      }
    } catch (e) {}

    requestHeaders['User-Agent'] = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36';
    callback({ requestHeaders });
  });

  // 5. STRIP X-FRAME-OPTIONS & CSP SO EMBED PLAYERS RENDER FLAWLESSLY
  session.defaultSession.webRequest.onHeadersReceived((details, callback) => {
    const responseHeaders = { ...details.responseHeaders };
    delete responseHeaders['x-frame-options'];
    delete responseHeaders['X-Frame-Options'];
    delete responseHeaders['content-security-policy'];
    delete responseHeaders['Content-Security-Policy'];
    delete responseHeaders['frame-options'];
    delete responseHeaders['Frame-Options'];
    callback({ responseHeaders });
  });

  // 6. RENDERER CRASH RESILIENCE
  mainWindow.webContents.on('render-process-gone', (event, details) => {
    console.error('[ENIGMA] Renderer process gone:', details.reason);
    if (details.reason !== 'clean-exit' && mainWindow && !mainWindow.isDestroyed()) {
      setTimeout(() => {
        if (mainWindow && !mainWindow.isDestroyed()) {
          mainWindow.loadURL('http://127.0.0.1:4444');
        }
      }, 500);
    }
  });

  // Native HTML5 <video> + HLS.js architecture handles playback cleanly without embed iframe injection.

  // Load the cinema frontend
  mainWindow.loadURL('http://127.0.0.1:4444');

  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

// Launch ENIGMA standalone patcher executable (stored in project installers/ folder)
ipcMain.on('enigma-open-patcher', () => {
  const patcherPaths = [
    path.join(__dirname, 'installers', 'ENIGMA-Patcher.exe'),
    path.join(__dirname, 'dist', 'ENIGMA-Patcher.exe'),
    path.join(process.cwd(), 'installers', 'ENIGMA-Patcher.exe'),
    path.join(process.cwd(), 'dist', 'ENIGMA-Patcher.exe'),
    path.join(path.dirname(process.execPath), 'installers', 'ENIGMA-Patcher.exe'),
    path.join(path.dirname(process.execPath), 'ENIGMA-Patcher.exe')
  ];
  for (const p of patcherPaths) {
    if (fs.existsSync(p)) {
      try {
        require('child_process').spawn(p, [], { detached: true, stdio: 'ignore' }).unref();
        break;
      } catch(e) {}
    }
  }
});

// Window fullscreen controls for ENIGMA Desktop UI
ipcMain.handle('enigma-get-fullscreen', () => {
  return Boolean(mainWindow && !mainWindow.isDestroyed() && mainWindow.isFullScreen());
});

ipcMain.handle('enigma-set-fullscreen', (_, flag) => {
  if (!mainWindow || mainWindow.isDestroyed()) return false;
  const next = Boolean(flag);
  mainWindow.setFullScreen(next);
  return mainWindow.isFullScreen();
});

ipcMain.handle('enigma-toggle-fullscreen', () => {
  return toggleMainWindowFullScreen();
});

// Clear Electron HTTP/shader/service caches + P2P temp files while preserving localStorage prefs & favorites
ipcMain.handle('enigma-clear-cache', async () => {
  try { await require('./lib/torrent').stopAllTorrents(); } catch {}
  try {
    if (session.defaultSession) {
      await session.defaultSession.clearCache();
      await session.defaultSession.clearStorageData({
        storages: ['cachestorage', 'shadercache', 'serviceworkers']
      });
    }
  } catch(e) {}
  return true;
});

// Block popups globally for all subframes (allow IMDb external open)
app.on('web-contents-created', (event, contents) => {
  contents.setWindowOpenHandler(({ url }) => handleExternalPopup(url));
});

app.userAgentFallback = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36';

app.on('second-instance', () => {
  if (mainWindow) {
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.focus();
  }
});

app.whenReady().then(() => {
  try { require('./lib/torrent').purgeTorrentTempDir(); } catch {}
  createWindow();

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

let isQuittingClean = false;
app.on('before-quit', async (e) => {
  if (isQuittingClean) return;
  e.preventDefault();
  isQuittingClean = true;
  try {
    if (mainWindow && !mainWindow.isDestroyed()) mainWindow.hide();
  } catch {}
  const fallback = setTimeout(() => app.exit(0), 1500);
  try { await require('./lib/torrent').stopAllTorrents(); } catch {}
  try {
    if (serverInstance && typeof serverInstance.close === 'function') {
      if (typeof serverInstance.closeAllConnections === 'function') serverInstance.closeAllConnections();
      serverInstance.close();
    }
  } catch {}
  clearTimeout(fallback);
  app.quit();
});

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') {
    app.quit();
  }
});
