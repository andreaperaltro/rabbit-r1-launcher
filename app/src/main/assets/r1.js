// r1.js: link between mini-apps and the R1 hardware.
// Include it in every mini-app with:
//   <script src="https://appassets.androidplatform.net/assets/r1.js"></script>
//
// Events:   r1.on('wheel',  e => e.dir)          // 'up' | 'down'
//           r1.on('button', e => e.type)         // 'down' | 'up' | 'press' | 'longpress' | 'cancel' (Camera: the press was the start of a double press)
//           r1.on('motion', e => e.kind, e.x...) // after r1.motion(true); kind 'accel' | 'gyro'
//           r1.on('back',   () => ...)           // back gesture on the home screen
// Actions:  r1.home(), r1.open(id), r1.vibrate(ms), r1.speak(text, 'it-IT'),
//           r1.motion(true|false), r1.apps(), r1.info()
// Camera/microphone: the standard navigator.mediaDevices.getUserMedia(...)
(function () {
  const N = window.R1Native;
  // On the R1: 1 CSS px = 1 screen pixel (480x640), so Figma values work 1:1.
  if (N) {
    let m = document.querySelector('meta[name=viewport]');
    if (!m) { m = document.createElement('meta'); m.name = 'viewport'; document.head.appendChild(m); }
    m.content = 'width=480, user-scalable=no';
  }
  const handlers = {};
  const saving = {}; let saveSeq = 0;
  const r1 = {
    native: !!N,
    on(type, fn) { (handlers[type] = handlers[type] || []).push(fn); return () => r1.off(type, fn); },
    off(type, fn) { handlers[type] = (handlers[type] || []).filter(f => f !== fn); },
    home() { N ? N.home() : (location.href = '/'); },
    open(id) { N && N.openApp(id); },
    // Gemini (free API tier): the key is kept encrypted by the launcher, never visible here
    geminiStatus() { return N ? JSON.parse(N.geminiStatus()) : { configured: false, model: '' }; },
    geminiSetup(key, model = '') { N && N.geminiSetup(String(key), String(model)); },
    geminiForget() { N && N.geminiForget(); },
    geminiAsk(body) {               // -> Promise<{ status, model, body }>
      return new Promise(res => {
        const id = (r1._gid = (r1._gid || 0) + 1);
        const f = e => { if (e.id === id) { r1.off('gemini', f); res(e); } };
        r1.on('gemini', f);
        N ? N.geminiAsk(id, JSON.stringify(body)) : res({ status: 0, body: '' });
      });
    },
    stopSpeaking() { N && N.stopSpeaking(); },
    // Position: GPS on only while the page is open (the launcher stops it on pause / page change).
    //   r1.locStart(); r1.on('location', l => l.lat, l.lon, l.acc, l.alt, l.speed, l.bearing, l.sats...)
    locStart() { N && N.locStart && N.locStart(); },
    locStop() { N && N.locStop && N.locStop(); },
    location() { return N && N.location ? JSON.parse(N.location()) : { allowed: false }; },
    locFix(maxAgeMin = 30) {        // one-shot, low power -> Promise<{lat, lon...} | null>
      return new Promise(res => {
        if (!N || !N.locFix) return res(null);
        const id = 'f' + (r1._fid = (r1._fid || 0) + 1);
        const f = e => { if (e.id === id) { r1.off('location-fix', f); res(e.lat != null ? e : null); } };
        r1.on('location-fix', f); N.locFix(id, maxAgeMin);
      });
    },
    geoPhotos() { return N && N.geoPhotos ? N.geoPhotos() : false; },
    setGeoPhotos(on) { N && N.setGeoPhotos && N.setGeoPhotos(!!on); },
    heading(on) { N && N.heading && N.heading(!!on); },      // then r1.on('heading', e => e.deg)
    headingInfo() { return N && N.headingInfo ? JSON.parse(N.headingInfo()) : { magnetometer: false }; },
    speaking() { return N ? N.speaking() : false; },
    openDev() { N && N.openDev(); },
    vibrate(ms = 30) { N && N.vibrate(ms); },
    speak(text, lang = 'it-IT') {
      if (N) N.speak(String(text), lang);
      else if (window.speechSynthesis) speechSynthesis.speak(Object.assign(new SpeechSynthesisUtterance(text), { lang }));
    },
    motion(on = true) { N && N.motion(!!on); },
    // Camera: r1.gestures(true), then r1.on('turn', e => e.deg) (0|90|180|270, clockwise) and r1.on('shake', ...)
    gestures(on = true) { N && N.gestures && N.gestures(!!on); },
    // Livella: r1.gravity(true), then r1.on('gravity', e => e.x, e.y, e.z): which way is up, in m/s²
    gravity(on = true) { N && N.gravity && N.gravity(!!on); },
    apps() { return N ? JSON.parse(N.listApps()) : []; },
    info() { return N ? JSON.parse(N.info()) : {}; },
    buttonServiceActive() { return N ? N.buttonServiceActive() : false; },
    openAccessibilitySettings() { N && N.openAccessibilitySettings(); },
    openSettings() { N && N.openSettings(); },
    // notifications of the other apps (Gmail, Claude, ChatGPT...)
    // r1.on('notification', n => ...)  n = { key, pkg, app, title, text, time }
    // r1.on('notification-removed', n => n.key)
    notifications() { return N ? JSON.parse(N.notifications()) : []; },
    notificationAccess() { return N ? N.notificationAccess() : false; },
    dismissNotification(key) { N && N.dismissNotification(key); },
    dismissAllNotifications() { N && N.dismissAllNotifications(); },
    // Gmail directly (IMAP + app password). r1.on('gmail-status', s => ...)
    // s = { configured, email, connected, lastCheck, error }
    gmailStatus() { return N ? JSON.parse(N.gmailStatus()) : { configured: false }; },
    gmailSetup(email, appPassword) { N && N.gmailSetup(email, appPassword); },
    gmailForget() { N && N.gmailForget(); },
    // readable app name when Android only gives the package
    appName(pkg, name) {
      const known = { 'com.openai.chatgpt': 'ChatGPT', 'com.anthropic.claude': 'Claude', 'com.google.android.gm': 'Gmail',
        'com.whatsapp': 'WhatsApp', 'org.telegram.messenger': 'Telegram' };
      return (!name || name === pkg) && known[pkg] ? known[pkg] : (name || pkg);
    },
    appColor(pkg, name) {
      if (N && N.appColor) return N.appColor(pkg || '', name || '');
      let h = 0; for (const c of (pkg || name || '')) h = (h * 31 + c.charCodeAt(0)) >>> 0;
      return `hsl(${h % 360} 70% 60%)`;
    },
    // photos: saved in the R1 gallery (Pictures/<folder>) and shown at /photos/<folder>/<name>
    savePhoto(folder, name, dataUrl, description) {
      return N ? N.savePhotoMeta(folder, name, dataUrl.split(',')[1], description || '') : '';
    },
    // same, but the page does not wait: resolves with the saved path ('' = failed)
    savePhotoAsync(folder, name, base64, description) {
      if (!N || !N.savePhotoAsync) return Promise.resolve(N ? N.savePhotoMeta(folder, name, base64, description || '') : '');
      return new Promise(res => { const id = 's' + (++saveSeq); saving[id] = res; N.savePhotoAsync(folder, name, base64, description || '', id); });
    },
    sharePhoto(folder, name) { N && N.sharePhoto(folder, name); },
    // Camera drawn by the launcher under the page (Settings → Camera → Motore). r1.on('cam', e => e.state: 'live' | 'error')
    camEngine() { return N && N.camEngine ? N.camEngine() : 'web'; },
    setCamEngine(v) { N && N.setCamEngine && N.setCamEngine(v); },
    camShader(fs) { N.camShader(fs); },
    camOpen(facing) { N.camOpen(facing); },
    camClose() { N.camClose(); },
    camHide() { N.camHide(); },
    camLook(values) { N.camLook(JSON.stringify(values)); },
    // a photo drawn and saved by the launcher: resolves with the saved path ('' = failed)
    camShoot(values, opts) {
      return new Promise(res => { const id = 's' + (++saveSeq); saving[id] = res; N.camShoot(JSON.stringify(values), JSON.stringify(opts), id); });
    },
    // Memoria
    freeSpace() { return N && N.freeSpace ? JSON.parse(N.freeSpace()) : null; },
    storageInfo() { return N && N.storageInfo ? JSON.parse(N.storageInfo()) : null; },
    clearCache() { return new Promise(res => { if (!N || !N.clearCache) return res({ freed: 0 }); const off = r1.on('storage', e => { off(); res(e); }); N.clearCache(); }); },
    oldPhotos(days) { return N && N.oldPhotos ? JSON.parse(N.oldPhotos(days)) : { count: 0, bytes: 0 }; },
    deleteOldPhotos(days) { return N && N.deleteOldPhotos ? JSON.parse(N.deleteOldPhotos(days)) : { count: 0, bytes: 0 }; },
    // Aggiorna via Wi-Fi (15 minutes, home network only)
    wifiUpdateStatus() { return N && N.wifiUpdateStatus ? JSON.parse(N.wifiUpdateStatus()) : null; },
    wifiUpdateSetHome() { return !!(N && N.wifiUpdateSetHome && N.wifiUpdateSetHome()); },
    wifiUpdateStart() { return N && N.wifiUpdateStart ? N.wifiUpdateStart() : 'non disponibile'; },
    wifiUpdateStop() { N && N.wifiUpdateStop && N.wifiUpdateStop(); },
    captureBack(on) { N && N.captureBack && N.captureBack(!!on); },
    holdPage(on) { N && N.holdPage && N.holdPage(!!on); },
    captureButton(on) { N && N.captureButton && N.captureButton(!!on); },
    shareTargets() { return N && N.shareTargets ? JSON.parse(N.shareTargets()) : []; },
    sharePhotoTo(folder, name, pkg, cls) { N && N.sharePhotoTo(folder, name, pkg, cls); },
    // Wi-Fi download page for other devices: { url, qr } or { error }
    startPhotoServer(folder) { return N ? JSON.parse(N.startPhotoServer(folder)) : { error: 'solo sull\'R1' }; },
    stopPhotoServer() { N && N.stopPhotoServer(); },
    photoServerState() { return N && N.photoServerState ? JSON.parse(N.photoServerState()) : { active: false }; },
    // { level: 0-100, charging: bool }
    battery() { return N ? JSON.parse(N.battery()) : { level: -1, charging: false }; },
    deletePhoto(folder, name) { return N ? N.deletePhoto(folder, name) : false; },
    photos(folder) { return N ? JSON.parse(N.listPhotos(folder)) : []; },
    openWifiSettings() { N && N.openWifiSettings(); },
    online() { return N ? N.online() : navigator.onLine; },
    // volume: stream 'music' (media) or 'notification' (notifications + ringtone) -> { level, max }
    volume(stream = 'music') { return N ? JSON.parse(N.volume(stream)) : { level: 7, max: 15 }; },
    setVolume(stream, level, beep = true) { return N ? JSON.parse(N.setVolume(stream, level | 0, !!beep)) : { level, max: 15 }; },
  };
  window.__r1emit = (type, detail) => {
    if (type === 'photo-saved') { const f = saving[detail.id]; delete saving[detail.id]; f && f(detail.path); }
    for (const fn of handlers[type] || []) { try { fn(detail); } catch (e) { console.error(e); } }
  };
  // In the Mac browser (dev mode) simulate the controls from the keyboard:
  // arrow up/down = wheel, space = button.
  if (!N) {
    addEventListener('keydown', e => {
      if (e.key === 'ArrowUp') __r1emit('wheel', { dir: 'up' });
      else if (e.key === 'ArrowDown') __r1emit('wheel', { dir: 'down' });
      else if (e.key === ' ' && !e.repeat) { __r1emit('button', { type: 'down' }); }
    });
    addEventListener('keyup', e => {
      if (e.key === ' ') { __r1emit('button', { type: 'up' }); __r1emit('button', { type: 'press' }); }
    });
  }
  window.r1 = r1;
})();

// pixel icon element: r1icon('cog', 62) -> <i class="px"> (needs ui.css)
window.r1icon = function (name, size) {
  const i = document.createElement('i');
  i.className = 'px';
  i.style.setProperty('--px', `url(https://appassets.androidplatform.net/assets/ui/icons/${name}.svg)`);
  if (size) i.style.setProperty('--px-size', size + 'px');
  return i;
};

// iPhone-style swipe left on a card: a short swipe shows a red X, a long one deletes.
// const w = r1swipe(card, () => remove()); list.appendChild(w)   (needs ui.css)
window.r1swipe = function (card, onDelete) {
  const wrap = document.createElement('div'); wrap.className = 'r1-sw';
  const del = document.createElement('button'); del.className = 'r1-sw-del'; del.setAttribute('aria-label', 'cancella');
  del.innerHTML = '<i class="px" style="--px:url(https://appassets.androidplatform.net/assets/ui/icons/times.svg);--px-size:36px"></i>';
  wrap.append(del, card);
  const OPEN = 96;
  let x0 = 0, y0 = 0, dx = 0, base = 0, axis = null, id = null, moved = false;
  const set = (x, anim) => {
    card.style.transition = anim ? 'transform .22s ease-out' : 'none';
    card.style.transform = x ? `translateX(${x}px)` : '';
    del.style.opacity = Math.min(1, -x / OPEN);
    wrap.classList.toggle('swiping', x < 0);
  };
  const close = () => { base = 0; set(0, true); };
  const remove = () => {
    wrap.classList.add('swiping');
    card.style.transition = 'transform .2s ease-in'; card.style.transform = `translateX(${-wrap.offsetWidth - 20}px)`;
    del.style.transition = 'opacity .2s'; del.style.opacity = 0;
    setTimeout(() => {
      wrap.style.overflow = 'hidden'; card.style.visibility = 'hidden'; wrap.style.transition = 'height .18s ease, margin .18s ease'; wrap.style.height = wrap.offsetHeight + 'px';
      requestAnimationFrame(() => { wrap.style.height = '0px'; wrap.style.marginBottom = '-10px'; });
      setTimeout(() => onDelete(), 200);
    }, 200);
    window.r1 && r1.vibrate(20);
  };
  card.addEventListener('pointerdown', e => {
    if (e.clientX > innerWidth - 16) return;               // leave the screen edge to the system
    id = e.pointerId; x0 = e.clientX; y0 = e.clientY; dx = 0; axis = null; moved = false;
  });
  card.addEventListener('pointermove', e => {
    if (e.pointerId !== id) return;
    const mx = e.clientX - x0, my = e.clientY - y0;
    if (!axis && Math.hypot(mx, my) > 10) {
      axis = Math.abs(mx) > Math.abs(my) ? 'x' : 'y';
      if (axis === 'x') card.setPointerCapture(id);
    }
    if (axis !== 'x') return;
    moved = true; e.preventDefault();
    dx = Math.min(0, base + mx);
    set(dx > 0 ? 0 : dx, false);
  });
  const up = e => {
    if (e.pointerId !== id) return; id = null;
    if (axis !== 'x') return;
    const w = wrap.offsetWidth;
    if (dx < -w * 0.55) remove();
    else if (dx < -OPEN / 2) { base = -OPEN; set(-OPEN, true); r1sw.open(close); }
    else close();
  };
  card.addEventListener('pointerup', up); card.addEventListener('pointercancel', up);
  // after a swipe, or while the X is showing, a tap only closes it
  wrap.addEventListener('click', e => {
    if (e.target.closest('.r1-sw-del')) return;
    if (moved || base) { e.stopImmediatePropagation(); e.preventDefault(); moved = false; if (base) close(); }
  }, true);
  del.onclick = e => { e.stopPropagation(); remove(); };
  return wrap;
};
// only one card open at a time
window.r1sw = { cur: null, open(fn) { if (this.cur && this.cur !== fn) this.cur(); this.cur = fn; } };
