/* ============================================================
   Nava — Professional Podcast Player
   Data: iTunes / Apple Podcasts API (proxied by server.js)
   ============================================================ */
(function () {
  'use strict';

  /* ------------------------------ i18n ------------------------------ */
  const I18N = window.NAVA_I18N;
  const GENRES = window.NAVA_GENRES;
  const t = (lang, key) => key.split('.').reduce((o, k) => (o && o[k] !== undefined ? o[k] : undefined), I18N[lang]) ?? key;
  let lang = localStorage.getItem('nava:lang') || 'fa';
  if (!I18N[lang]) lang = 'fa';

  const locale = () => (lang === 'fa' ? 'fa-IR' : 'en-US');
  const fmtNum = (n) => new Intl.NumberFormat(locale()).format(n || 0);
  const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

  function fmtDate(iso) {
    if (!iso) return '';
    const d = new Date(iso);
    if (isNaN(d)) return '';
    try { return new Intl.DateTimeFormat(locale(), { day: 'numeric', month: 'short', year: 'numeric' }).format(d); } catch (e) { return ''; }
  }
  function fmtDurShort(ms) {
    if (!ms) return '—';
    const s = Math.round(ms / 1000), h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60);
    const u = t(lang, 'units');
    if (h > 0) return lang === 'fa' ? `${fmtNum(h)} ${u.hour} و ${fmtNum(m)} ${u.minute}` : `${h}${u.hour} ${m}${u.minute}`;
    if (m > 0) return lang === 'fa' ? `${fmtNum(m)} ${u.minute}` : `${m}${u.minute}`;
    return lang === 'fa' ? `${fmtNum(s)} ${u.second}` : `${s}${u.second}`;
  }
  function fmtClock(sec) {
    if (!isFinite(sec) || sec < 0) sec = 0;
    sec = Math.floor(sec);
    const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
    const mm = String(m).padStart(2, '0'), ss = String(s).padStart(2, '0');
    let out = h > 0 ? `${h}:${mm}:${ss}` : `${m}:${ss}`;
    if (lang === 'fa') out = out.replace(/[0-9]/g, (d) => '۰۱۲۳۴۵۶۷۸۹'[+d]);
    return out;
  }

  const histDurMs = (h) => { const d = h && h.duration ? Number(h.duration) : 0; return d > 10000 ? d : d * 1000; };
  const histPosMs = (h) => (h && h.position ? Number(h.position) * 1000 : 0);

  /* ----------------------------- State ------------------------------ */
  const loadJSON = (k, d) => { try { const v = JSON.parse(localStorage.getItem(k)); return v === null || v === undefined ? d : v; } catch (e) { return d; } };
  const saveJSON = (k, v) => { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) {} };

  const state = {
    view: { name: 'home', param: null },
    genre: 'all',
    top: { results: [], loading: false, error: false },
    searchTerm: '',
    searchResults: [],
    searchLoading: false,
    searchError: false,
    searchSource: 'itunes', // 'itunes' | 'fa' | 'shenoto'
    shenotoKind: 'channel', // 'channel' | 'episode' | 'book'
    archiveKind: 'podcast', // 'podcast' | 'book' (LibriVox)
    podcast: null, // {meta, episodes, loading, error, visible, descExpanded, epQuery, epSort}
    follows: loadJSON('nava:follows', []),
    favs: loadJSON('nava:favs', []),
    history: loadJSON('nava:history', []),
    queue: loadJSON('nava:queue', []),
    downloads: loadJSON('nava:downloads', []), // offline episode metadata (blobs live in IndexedDB)
    downloading: {}, // episodeId -> pct (0-100) or null when size unknown
    downloadControllers: {}, // episodeId -> AbortController
    currentObjectUrl: null,
    _playToken: 0,
    recents: loadJSON('nava:recents', []),
    settings: Object.assign({ speed: 1, volume: 1, muted: false }, loadJSON('nava:settings', {})),
    current: loadJSON('nava:current', null), // {id,podcastId,podcastName,title,url,artwork,duration}
    currentPos: 0,
    isPlaying: false,
    sleep: { type: 'off', timerId: null, tickId: null, endsAt: 0 },
    menuOpen: null, // 'speed' | 'sleep' | null
    queueOpen: false,
    vocab: loadJSON('nava:vocab', []),
    learnStats: loadJSON('nava:learnstats', { listenSec: 0, reviews: 0, days: {} }),
    langpair: loadJSON('nava:langpair', null),
    learnLevel: 'all',
    learnLang: 'all',
  };

  const isFav = (id) => state.favs.some((e) => e.id === id);
  const histEntry = (id) => state.history.find((e) => e.id === id);
  const isFollowing = (id) => state.follows.some((p) => p.id === id);
  const isDownloaded = (id) => state.downloads.some((e) => e.id === id);

  function fmtBytes(bytes) {
    if (!bytes || bytes < 0) return '—';
    if (bytes < 1024) return `${fmtNum(bytes)} B`;
    if (bytes < 1024 * 1024) return `${fmtNum(Math.round(bytes / 1024))} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${fmtNum(Math.round(bytes / (1024 * 1024)))} MB`;
    return `${fmtNum((bytes / (1024 * 1024 * 1024)).toFixed(1))} GB`;
  }

  /* ------------------------------ DOM ------------------------------- */
  const view = document.getElementById('view');
  const playerEl = document.getElementById('player');
  const audio = document.getElementById('videoEl'); // <video> element doubles as media player (audio files play fine)
  audio.preload = 'auto';

  const $ = (sel, root) => (root || document).querySelector(sel);
  const $$ = (sel, root) => Array.from((root || document).querySelectorAll(sel));

  function toast(msg) {
    const box = document.getElementById('toasts');
    box.innerHTML = ''; // single-snackbar policy: never stack toasts
    const el = document.createElement('div');
    el.className = 'toast';
    el.textContent = msg;
    box.appendChild(el);
    setTimeout(() => { el.style.opacity = '0'; el.style.transition = 'opacity .3s'; }, 2400);
    setTimeout(() => el.remove(), 2800);
  }

  /* ------------------------------ API ------------------------------- */
  async function api(path) {
    const res = await fetch(path, { headers: { Accept: 'application/json' } });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    return res.json();
  }

  function podcastEndpoint(id) {
    const s = String(id);
    if (s.startsWith('fa:')) return '/api/fa-podcast/' + encodeURIComponent(s.slice(3));
    if (s.startsWith('sh:')) return '/api/shenoto/feed?slug=' + encodeURIComponent(s.slice(3));
    if (s.startsWith('gp:')) return '/api/gpodder/podcast/' + encodeURIComponent(s);
    if (s.startsWith('lv:')) return '/api/librivox/book/' + encodeURIComponent(s.slice(3));
    if (s.startsWith('wc:')) return '/api/commons/file/' + encodeURIComponent(s.slice(3));
    if (s.startsWith('ia:')) return '/api/archive/item/' + encodeURIComponent(s.slice(3));
    if (s.startsWith('feed:')) return '/api/feedpodcast/' + encodeURIComponent(s);
    return '/api/podcast/' + encodeURIComponent(s);
  }

  /* --------------------- Offline downloads (IndexedDB) --------------------- */
  let audioDbPromise = null;
  function openAudioDB() {
    if (!audioDbPromise) {
      audioDbPromise = new Promise((resolve, reject) => {
        if (!('indexedDB' in window)) return reject(new Error('IndexedDB unavailable'));
        const req = indexedDB.open('nava-audio-db', 1);
        req.onupgradeneeded = () => { req.result.createObjectStore('episodes', { keyPath: 'id' }); };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(req.error);
      });
    }
    return audioDbPromise;
  }
  function idbPut(record) {
    return openAudioDB().then((db) => new Promise((resolve, reject) => {
      const tx = db.transaction('episodes', 'readwrite');
      tx.objectStore('episodes').put(record);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    }));
  }
  function idbGet(id) {
    return openAudioDB().then((db) => new Promise((resolve, reject) => {
      const tx = db.transaction('episodes', 'readonly');
      const rq = tx.objectStore('episodes').get(id);
      rq.onsuccess = () => resolve(rq.result || null);
      rq.onerror = () => reject(rq.error);
    }));
  }
  function idbDelete(id) {
    return openAudioDB().then((db) => new Promise((resolve, reject) => {
      const tx = db.transaction('episodes', 'readwrite');
      tx.objectStore('episodes').delete(id);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    }));
  }

  const DL_ICON = '<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#download"/></svg>';
  const DL_CHECK = '<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#downloaded"/></svg>';
  const TRASH_ICON = '<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#trash"/></svg>';
  const DL_RING_C = 56.55; // circumference of r=9 circle

  function downloadBtnInner(epId) {
    const pct = state.downloading[epId];
    if (pct !== undefined) {
      if (pct === null) {
        return '<svg class="dl-spin" viewBox="0 0 24 24" width="20" height="20"><circle cx="12" cy="12" r="9" fill="none" stroke="currentColor" stroke-width="2.5" stroke-dasharray="42 15" stroke-linecap="round"/></svg>';
      }
      const off = (DL_RING_C * (1 - pct / 100)).toFixed(2);
      return `<svg viewBox="0 0 24 24" width="22" height="22"><circle cx="12" cy="12" r="9" fill="none" stroke="var(--line)" stroke-width="2.5"/><circle cx="12" cy="12" r="9" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-dasharray="${DL_RING_C}" stroke-dashoffset="${off}" transform="rotate(-90 12 12)"/><text x="12" y="14.5" text-anchor="middle" font-size="7" font-weight="800" fill="currentColor">${fmtNum(pct)}</text></svg>`;
    }
    return isDownloaded(epId) ? DL_CHECK : DL_ICON;
  }
  function downloadBtnTitle(epId) {
    const pct = state.downloading[epId];
    if (pct !== undefined) return `${t(lang, 'ep.downloading')}${pct !== null ? ' ' + fmtNum(pct) + '%' : ''} — ${t(lang, 'ep.cancelDownload')}`;
    return isDownloaded(epId) ? t(lang, 'ep.downloaded') : t(lang, 'ep.download');
  }
  function updateDownloadButtons(epId) {
    $$(`[data-download-id="${epId}"]`).forEach((btn) => {
      btn.classList.toggle('downloaded', isDownloaded(epId));
      btn.classList.toggle('downloading', state.downloading[epId] !== undefined);
      btn.innerHTML = downloadBtnInner(epId);
      btn.title = downloadBtnTitle(epId);
      btn.setAttribute('aria-label', downloadBtnTitle(epId));
    });
    $$(`.ep-row[data-ep-id="${epId}"] .offline-badge`).forEach((b) => b.classList.toggle('hidden', !isDownloaded(epId)));
  }
  function saveDownloads() { saveJSON('nava:downloads', state.downloads); }

  function cancelDownload(id) {
    const ctrl = state.downloadControllers && state.downloadControllers[id];
    if (ctrl) { try { ctrl.abort(); } catch (e) {} }
  }

  async function toggleDownload(ep) {
    if (!ep || !ep.id) return;
    if (state.downloading[ep.id] !== undefined) return cancelDownload(ep.id);
    if (isDownloaded(ep.id)) { toast(t(lang, 'ep.alreadyDownloaded')); return; }
    if (!ep.url) { toast(t(lang, 'toast.downloadError')); return; }
    state.downloading[ep.id] = null;
    updateDownloadButtons(ep.id);
    try {
      if (navigator.storage && navigator.storage.persist) navigator.storage.persist().catch(() => {});
      const ctrl = new AbortController();
      state.downloadControllers[ep.id] = ctrl;
      const downloadOnce = async () => {
        const res = await fetch(`/api/audio?url=${encodeURIComponent(ep.url)}`, { signal: ctrl.signal });
        if (!res.ok) throw new Error('HTTP ' + res.status);
        const ctype = res.headers.get('content-type') || 'audio/mpeg';
        // Older Safari has no fetch streaming reader — fall back to blob().
        if (!res.body || !res.body.getReader) return res.blob();
        const total = Number(res.headers.get('content-length')) || 0;
        const reader = res.body.getReader();
        const parts = [];
        let received = 0;
        for (;;) {
          const step = await reader.read();
          if (step.done) break;
          parts.push(step.value);
          received += step.value.length;
          if (total) {
            const pct = Math.min(100, Math.round((received / total) * 100));
            if (pct !== state.downloading[ep.id]) { state.downloading[ep.id] = pct; updateDownloadButtons(ep.id); }
          }
        }
        // A stream can end early without throwing (dropped connection):
        // treat a short read as a failure so the retry below can recover.
        if (total > 0 && received < total) throw new Error('Truncated download ' + received + '/' + total);
        return new Blob(parts, { type: ctype });
      };
      let blob = null; let lastErr = null;
      for (let attempt = 0; attempt < 2 && !blob; attempt++) {
        try { blob = await downloadOnce(); }
        catch (e) {
          if (e && e.name === 'AbortError') throw e; // user cancelled — no retry
          lastErr = e;
          if (attempt === 0) await new Promise((r) => setTimeout(r, 800));
        }
      }
      if (!blob) throw lastErr || new Error('Download failed');
      await idbPut({ id: ep.id, blob });
      delete state.downloading[ep.id];
      delete state.downloadControllers[ep.id];
      state.downloads.unshift({
        id: ep.id, podcastId: ep.podcastId, podcastName: ep.podcastName || '',
        title: ep.title, url: ep.url, artwork: ep.artwork || '',
        duration: ep.duration || 0, date: ep.date || '', size: blob.size,
        downloadedAt: new Date().toISOString(),
      });
      saveDownloads();
      updateDownloadButtons(ep.id);
      toast(t(lang, 'toast.downloadDone'));
    } catch (err) {
      delete state.downloading[ep.id];
      delete state.downloadControllers[ep.id];
      updateDownloadButtons(ep.id);
      toast(t(lang, err && err.name === 'AbortError' ? 'toast.downloadCancelled' : 'toast.downloadError'));
    }
    if (state.view.name === 'downloads') renderDownloads();
  }

  async function removeDownload(id) {
    try { await idbDelete(id); } catch (e) {}
    state.downloads = state.downloads.filter((e) => e.id !== id);
    saveDownloads();
    updateDownloadButtons(id);
    toast(t(lang, 'toast.downloadRemoved'));
    if (state.view.name === 'downloads') renderDownloads();
  }

  /* ------------------------------ Theme ------------------------------ */
  function getTheme() {
    try { return localStorage.getItem('nava:theme') || document.documentElement.dataset.theme || 'dark'; } catch (e) { return 'dark'; }
  }
  function applyTheme(theme, save) {
    const th = theme === 'light' ? 'light' : 'dark';
    document.documentElement.dataset.theme = th;
    if (save) { try { localStorage.setItem('nava:theme', th); } catch (e) {} }
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', th === 'light' ? '#f4f5f9' : '#0d0e12');
    const btn = $('#themeBtn');
    if (btn) {
      btn.title = t(lang, th === 'light' ? 'theme.dark' : 'theme.light');
      btn.setAttribute('aria-label', t(lang, 'theme.toggle'));
    }
  }
  function toggleTheme() { applyTheme(getTheme() === 'light' ? 'dark' : 'light', true); }

  /* --------------------------- Artwork fallback ---------------------- */
  function artImg(src, name, cls, fbCls) {
    const fb = fbCls || 'art-fallback';
    const initial = esc((name || '?').trim().charAt(0).toLocaleUpperCase?.() || (name || '?').trim().charAt(0));
    return `<img class="${cls}" src="${esc(src || '')}" alt="${esc(name || '')}" loading="lazy" data-art="${esc(name || '')}" data-fb="${fb}" onerror="this.outerHTML=window.__navaArtFb(this)" />`;
  }
  window.__navaArtFb = function (img) {
    const d = document.createElement('div');
    d.className = img.dataset.fb || 'art-fallback';
    d.textContent = (img.dataset.art || '?').trim().charAt(0).toUpperCase();
    img.replaceWith(d);
    return d.outerHTML;
  };

  /* --------------------------- Player core --------------------------- */
  function showPlayer() { playerEl.classList.remove('hidden'); document.body.style.setProperty('--player-h', '92px'); }


  function seekDurSec() {
    const d = state.current && state.current.duration ? Number(state.current.duration) : 0;
    if (d) return d > 10000 ? d / 1000 : d;
    return audio.duration || 0;
  }
  function syncSeekBars() {
    const dur = seekDurSec();
    const pct = dur ? (audio.currentTime / dur) * 100 : 0;
    let bufPct = 0;
    try { if (audio.buffered && audio.buffered.length) bufPct = (audio.buffered.end(audio.buffered.length - 1) / dur) * 100; } catch (e) {}
    ['seek', 'seekFull'].forEach((id) => {
      const el = document.getElementById(id);
      if (!el) return;
      if (document.activeElement !== el) el.value = Math.round(pct * 10);
      el.style.setProperty('--p', pct + '%');
      el.style.setProperty('--buf', Math.min(100, bufPct) + '%');
    });
    const t1 = $('#pTime'), t2 = $('#fpTime');
    if (t1) t1.textContent = fmtClock(audio.currentTime || 0);
    if (t2) t2.textContent = fmtClock(audio.currentTime || 0);
    const dl = fmtClock(dur);
    const d1 = $('#pDuration'), d2 = $('#fpDuration');
    if (d1) d1.textContent = dl;
    if (d2) d2.textContent = dl;
  }
  let _seekBubbleTimer = null;
  function showSeekBubble(input) {
    const wrap = input.closest('.seek-wrap');
    if (!wrap) return;
    const bubble = wrap.querySelector('.seek-bubble');
    if (!bubble) return;
    const dur = seekDurSec();
    const frac = Number(input.value) / 1000;
    bubble.textContent = fmtClock(frac * dur);
    bubble.style.left = (frac * 100) + '%';
    bubble.classList.remove('hidden');
    clearTimeout(_seekBubbleTimer);
    _seekBubbleTimer = setTimeout(() => bubble.classList.add('hidden'), 1400);
  }
  function syncFullPlayer() {
    const c = state.current;
    const fp = document.getElementById('fullPlayer');
    if (!fp || !c) return;
    const art = document.getElementById('fpArt');
    const bg = document.getElementById('fpBgArt');
    if (art && (c.artwork || '') && art.src !== c.artwork) art.src = c.artwork;
    if (bg && (c.artwork || '') && bg.src !== c.artwork) bg.src = c.artwork;
    const tt = document.getElementById('fpTitle');
    if (tt) tt.textContent = c.title || '';
    const pp = document.getElementById('fpPodcast');
    if (pp) pp.textContent = c.podcastName || '';
    fp.classList.toggle('is-playing', state.isPlaying);
  }
  function openFullPlayer() {
    if (!state.current) return;
    syncFullPlayer();
    const fp = document.getElementById('fullPlayer');
    if (fp) fp.classList.remove('hidden');
  }
  function closeFullPlayer() {
    const fp = document.getElementById('fullPlayer');
    if (fp) fp.classList.add('hidden');
  }
  function bindFullPlayer() {
    const media = $('.player-media');
    if (media) media.addEventListener('click', (e) => { if (!e.target.closest('#pFav')) openFullPlayer(); });
    const top = document.getElementById('fpTop');
    if (top) {
      let y0 = null;
      top.addEventListener('touchstart', (e) => { y0 = e.touches[0].clientY; }, { passive: true });
      top.addEventListener('touchend', (e) => { if (y0 != null && e.changedTouches[0].clientY - y0 > 70) closeFullPlayer(); y0 = null; }, { passive: true });
    }
  }
  function cycleSpeed() {
    const speeds = [0.5, 0.75, 1, 1.25, 1.5, 2];
    const i = speeds.indexOf(state.settings.speed);
    state.settings.speed = speeds[(i < 0 ? 2 : i + 1) % speeds.length] || 1;
    audio.playbackRate = state.settings.speed;
    saveJSON('nava:settings', state.settings);
    $$('.speed-label').forEach((el) => { el.textContent = state.settings.speed + '×'; });
    renderMenus();
  }
  function cycleSleep() {
    const t = state.sleep.type;
    if (t === 'eoe') { setSleep('off'); return; }
    if (t === 'off') { setSleep('min', 15); return; }
    const remainMin = (state.sleep.endsAt - Date.now()) / 60000;
    if (remainMin <= 16) setSleep('min', 30);
    else if (remainMin <= 31) setSleep('min', 45);
    else if (remainMin <= 46) setSleep('min', 60);
    else setSleep('eoe');
  }

  /* ---------------- Player swipe gestures (hide / reveal) ---------------- */
  let playerDismissed = false;
  function setPlayerDismissed(dismissed, announce) {
    playerDismissed = dismissed;
    document.body.classList.toggle('player-dismissed', dismissed);
    const bar = $('#player');
    if (bar) { bar.classList.remove('dragging'); bar.style.transform = ''; }
    if (dismissed && announce && !localStorage.getItem('nava:swipeHintSeen')) {
      try { localStorage.setItem('nava:swipeHintSeen', '1'); } catch (e) {}
      toast(t(lang, 'player.swipeHiddenHint'));
    }
  }
  function bindPlayerGestures() {
    const bar = $('#player');
    if (!bar || bar.dataset.gestureBound) return;
    bar.dataset.gestureBound = '1';
    let pid = null, startX = 0, startY = 0, dragging = false, startT = 0;
    bar.addEventListener('pointerdown', (e) => {
      if (e.target.closest('input[type="range"]')) return; // seek / volume drags keep native behavior
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      pid = e.pointerId; startX = e.clientX; startY = e.clientY; dragging = false; startT = Date.now();
    });
    bar.addEventListener('pointermove', (e) => {
      if (pid === null || e.pointerId !== pid) return;
      const dy = e.clientY - startY, dx = e.clientX - startX;
      if (!dragging && dy > 8 && dy > Math.abs(dx)) {
        dragging = true;
        bar.classList.add('dragging');
        try { bar.setPointerCapture(e.pointerId); } catch (err) {}
      }
      if (dragging) bar.style.transform = 'translateY(' + Math.max(0, dy) + 'px)';
    });
    const endDrag = (e) => {
      if (pid === null || e.pointerId !== pid) return;
      const wasDrag = dragging;
      const dy = e.clientY - startY;
      const dt = Math.max(1, Date.now() - startT);
      pid = null; dragging = false;
      bar.classList.remove('dragging');
      bar.style.transform = '';
      if (wasDrag) {
        bar.dataset.suppressClick = '1';
        setTimeout(() => { delete bar.dataset.suppressClick; }, 400);
        if (dy > 64 || (dy > 28 && dy / dt > 0.5)) setPlayerDismissed(true, true);
      }
    };
    bar.addEventListener('pointerup', endDrag);
    bar.addEventListener('pointercancel', endDrag);
    bar.addEventListener('click', (e) => {
      if (bar.dataset.suppressClick) { e.preventDefault(); e.stopPropagation(); }
    }, true);
    // Swipe up from the bottom edge (tab bar / handle zone) brings the player back.
    let bottomSwipe = null;
    const overlayOpen = () => {
      const fp = $('#fullPlayer'); if (fp && !fp.classList.contains('hidden')) return true;
      const tr = $('#transcriptPanel'); if (tr && !tr.classList.contains('hidden')) return true;
      const q = $('#queuePanel'); if (q && !q.classList.contains('hidden')) return true;
      return false;
    };
    document.addEventListener('pointerdown', (e) => {
      if (!playerDismissed || overlayOpen()) return;
      if (e.clientY > window.innerHeight - 130) bottomSwipe = { id: e.pointerId, y: e.clientY };
    });
    document.addEventListener('pointermove', (e) => {
      if (!bottomSwipe || e.pointerId !== bottomSwipe.id) return;
      if (bottomSwipe.y - e.clientY > 36) { bottomSwipe = null; setPlayerDismissed(false, false); }
    });
    const clearBottom = (e) => { if (bottomSwipe && e.pointerId === bottomSwipe.id) bottomSwipe = null; };
    document.addEventListener('pointerup', clearBottom);
    document.addEventListener('pointercancel', clearBottom);
    const handle = $('#playerHandle');
    if (handle) handle.addEventListener('click', () => setPlayerDismissed(false, false));
  }

  function updatePlayerUI() {
    const c = state.current;
    if (!c) { if (playerDismissed) setPlayerDismissed(false, false); return; }
    showPlayer();
    $('#pArt').src = c.artwork || '';
    $('#pArt').style.display = c.artwork ? '' : 'none';
    $('#pTitle').textContent = c.title || t(lang, 'player.nothingPlaying');
    $('#pPodcast').textContent = c.podcastName || '';
    $$('.playpause-btn').forEach((b) => { const p = b.querySelector('.ico-play'), q = b.querySelector('.ico-pause'); if (p) p.style.display = state.isPlaying ? 'none' : ''; if (q) q.style.display = state.isPlaying ? '' : 'none'; });
    $$('.fav-current-btn').forEach((b) => b.classList.toggle('active', isFav(c.id)));
    $('#player').classList.toggle('is-playing', state.isPlaying);
    const vb = document.getElementById('videoBox');
    if (vb) vb.classList.toggle('hidden', !c.video);
    syncSeekBars();
    syncFullPlayer();
    updateSleepLabel();
  }

  function playableUrl(u) {
    // Same upgrade as the server (see httpsifyAudioUrl in server.js) for
    // episodes already stored on-device (history/queue/favorites) that still
    // carry the old http:// BBC mediaselector URL.
    if (!u || typeof u !== 'string') return u;
    if (u.startsWith('http://media.blubrry.com/')) return 'https://' + u.slice(7);
    if (u.startsWith('http://open.live.bbc.co.uk/mediaselector/')) {
      return ('https://' + u.slice(7)).replace('/proto/http/', '/proto/https/');
    }
    if (/^http:\/\/(?:[\w-]+\.)*bbc\.co\.uk\//i.test(u)) return 'https://' + u.slice(7);
    return u;
  }

  async function loadAndPlay(ep, autoplay = true) {
    if (!ep || !ep.url) { toast(t(lang, 'toast.errorPlay')); return; }
    ep = { ...ep, url: playableUrl(ep.url) };
    const token = (state._playToken = (state._playToken || 0) + 1);
    const prevObjectUrl = state.currentObjectUrl;
    state.currentObjectUrl = null;
    state.current = {
      id: ep.id, podcastId: ep.podcastId, podcastName: ep.podcastName || '',
      title: ep.title, url: ep.url, artwork: ep.artwork || '', duration: ep.duration || 0,
      video: !!ep.video, transcript: ep.transcript || null,
    };
    saveJSON('nava:current', state.current);
    state.currentPos = 0;
    resetTranscriptForEpisode(ep.id);
    let src = ep.url;
    if (isDownloaded(ep.id)) {
      try {
        const rec = await idbGet(ep.id);
        if (token !== state._playToken) return;
        if (rec && rec.blob) { src = URL.createObjectURL(rec.blob); state.currentObjectUrl = src; }
      } catch (e) {}
    }
    audio.src = src;
    audio.dataset.epId = ep.id;
    if (prevObjectUrl && prevObjectUrl !== src) { try { URL.revokeObjectURL(prevObjectUrl); } catch (e) {} }
    audio.playbackRate = state.settings.speed;
    audio.volume = state.settings.volume;
    audio.muted = !!state.settings.muted;
    const h = histEntry(ep.id);
    const resumePos = h && h.position > 10 && h.position < (h.duration || Infinity) - 15 ? h.position : 0;
    if (resumePos) {
      audio.addEventListener('loadedmetadata', () => {
        if (token === state._playToken) { try { audio.currentTime = resumePos; } catch (e) {} }
      }, { once: true });
    }
    if (autoplay) {
      audio.play().then(() => { if (token !== state._playToken) return; state.isPlaying = true; updatePlayerUI(); refreshNowPlayingRows(); })
        .catch(() => { if (token === state._playToken) state.isPlaying = false; });
    } else {
      state.isPlaying = false;
    }
    saveHistoryEntry(ep, true);
    updatePlayerUI();
    refreshNowPlayingRows();
  }

  function playFromList(ep, listName, idx) {
    if (!ep) return;
    setPlayerDismissed(false, false);
    if (listName !== 'queue') {
      const list = getList(listName);
      state.queue = list.slice(idx + 1).map((e) => ({ ...e, podcastName: e.podcastName || (state.podcast?.meta?.name ?? '') }));
      saveJSON('nava:queue', state.queue);
    }
    loadAndPlay(ep, true);
  }

  function getVisibleEpisodes() {
    if (!state.podcast || !state.podcast.episodes) return [];
    const q = (state.podcast.epQuery || '').trim().toLowerCase();
    let list = state.podcast.episodes.slice();
    if (q) {
      list = list.filter((ep) => ((ep.title || '') + ' ' + (ep.description || '')).toLowerCase().includes(q));
    }
    const dir = state.podcast.epSort === 'asc' ? 1 : -1;
    list.sort((a, b) => {
      const ta = new Date(a.date || 0).getTime() || 0;
      const tb = new Date(b.date || 0).getTime() || 0;
      return dir * (ta - tb);
    });
    return list;
  }

  function epFromList(listName, idx) {
    switch (listName) {
      case 'episodes': return getVisibleEpisodes()[idx];
      case 'favs': return state.favs[idx];
      case 'history': return state.history[idx];
      case 'queue': return state.queue[idx];
      case 'downloads': return state.downloads[idx];
      default: return null;
    }
  }

  function getList(name) {
    switch (name) {
      case 'episodes': return getVisibleEpisodes();
      case 'favs': return state.favs;
      case 'history': return state.history.map((h) => ({ ...h }));
      case 'queue': return state.queue;
      case 'downloads': return state.downloads.map((d) => ({ ...d }));
      default: return [];
    }
  }

  function next() {
    if (!state.current) return;
    const idx = state.queue.findIndex((e) => e.id === state.current.id);
    if (idx >= 0 && idx + 1 < state.queue.length) {
      loadAndPlay(state.queue[idx + 1], true);
    } else if (idx === -1 && state.queue.length) {
      loadAndPlay(state.queue[0], true);
    } else {
      state.isPlaying = false;
      updatePlayerUI();
    }
  }
  function prev() {
    if (audio.currentTime > 3) { audio.currentTime = 0; return; }
    if (!state.current) return;
    const idx = state.queue.findIndex((e) => e.id === state.current.id);
    if (idx > 0) loadAndPlay(state.queue[idx - 1], true);
    else audio.currentTime = 0;
  }

  /* ------------------------- History & favorites --------------------- */
  function saveHistoryEntry(ep, force) {
    const pos = audio.currentTime || 0;
    const dur = ep.duration || audio.duration || 0;
    const existing = histEntry(ep.id);
    const entry = {
      id: ep.id, podcastId: ep.podcastId, podcastName: ep.podcastName || '',
      title: ep.title, url: ep.url, artwork: ep.artwork || '',
      position: pos, duration: dur, playedAt: new Date().toISOString(),
    };
    if (existing) state.history = state.history.filter((e) => e.id !== ep.id);
    state.history.unshift(entry);
    if (state.history.length > 200) state.history.length = 200;
    saveJSON('nava:history', state.history);
  }

  function toggleFav(ep) {
    if (!ep) return;
    if (isFav(ep.id)) {
      state.favs = state.favs.filter((e) => e.id !== ep.id);
      toast(t(lang, 'toast.favRemoved'));
    } else {
      state.favs.unshift({
        id: ep.id, podcastId: ep.podcastId, podcastName: ep.podcastName || '',
        title: ep.title, url: ep.url, artwork: ep.artwork || '', duration: ep.duration || 0, date: ep.date || ep.downloadedAt || '', favAt: new Date().toISOString(),
      });
      toast(t(lang, 'toast.favAdded'));
    }
    saveJSON('nava:favs', state.favs);
    updatePlayerUI();
    $$('[data-fav-id]').forEach((b) => b.classList.toggle('active', isFav(Number(b.dataset.favId))));
  }

  /* ---------------------------- Sleep timer -------------------------- */
  function clearSleepTimers() {
    if (state.sleep.timerId) clearTimeout(state.sleep.timerId);
    if (state.sleep.tickId) clearInterval(state.sleep.tickId);
    state.sleep.timerId = state.sleep.tickId = null;
  }
  function setSleep(type, minutes) {
    clearSleepTimers();
    if (type === 'off') {
      state.sleep = { type: 'off', timerId: null, tickId: null, endsAt: 0 };
      toast(t(lang, 'toast.sleepCancelled'));
    } else if (type === 'eoe') {
      state.sleep = { type: 'eoe', timerId: null, tickId: null, endsAt: 0 };
      toast(t(lang, 'toast.sleepEoE'));
    } else {
      const endsAt = Date.now() + minutes * 60000;
      state.sleep = { type: 'min', timerId: null, tickId: null, endsAt };
      state.sleep.timerId = setTimeout(() => {
        state.sleep = { type: 'off', timerId: null, tickId: null, endsAt: 0 };
        audio.pause();
        updateSleepLabel();
      }, minutes * 60000);
      toast(t(lang, 'toast.sleepSet')(fmtNum(minutes)));
    }
    updateSleepLabel();
    renderMenus();
  }
  function updateSleepLabel() {
    const els = $$('.sleep-label');
    const btns = $$('.sleep-btn');
    if (!els.length) return;
    const setAll = (txt, on) => { els.forEach((el) => { el.textContent = txt; }); btns.forEach((b) => b.classList.toggle('active', on)); };
    if (state.sleep.type === 'min') {
      const remain = Math.max(0, Math.round((state.sleep.endsAt - Date.now()) / 1000));
      setAll(fmtClock(remain), true);
    } else if (state.sleep.type === 'eoe') {
      setAll('⏭', true);
    } else {
      setAll('', false);
    }
  }

  /* ----------------------------- Audio events ------------------------ */
  audio.addEventListener('loadedmetadata', () => {
    if (state.current) {
      state.current.duration = Math.round(audio.duration * 1000);
      saveJSON('nava:current', state.current);
    }
    updatePlayerUI();
  });
  audio.addEventListener('play', () => { state.isPlaying = true; updatePlayerUI(); refreshNowPlayingRows(); maybeAutoTranscript(); });
  audio.addEventListener('pause', () => {
    state.isPlaying = false;
    if (state.current) saveHistoryEntry(state.current);
    updatePlayerUI(); refreshNowPlayingRows();
  });
  audio.addEventListener('timeupdate', () => {
    syncSeekBars();
    updateSleepLabel();
    if (Math.random() < 0.2 && state.current) saveHistoryEntry(state.current); // ~every 5s
    learnTick();
    syncTranscript();
  });
  audio.addEventListener('progress', () => syncSeekBars());
  audio.addEventListener('ended', () => {
    if (state.current) saveHistoryEntry(state.current);
    if (state.sleep.type === 'eoe') { setSleep('off'); return; }
    next();
  });
  audio.addEventListener('error', () => {
    const cur = state.current;
    if (!cur) return;
    // Safety net for ANY episode: if direct playback fails (mixed content,
    // hotlink/UA blocking, dead redirect chain), retry once through the
    // same-origin audio proxy, which follows redirects server-side and
    // supports Range seeking. Downloaded (blob) episodes are excluded.
    try {
      const failedSrc = audio.src || '';
      const viaProxy = failedSrc.includes('/api/audio?');
      if (cur.url && !cur._proxyTried && !state.currentObjectUrl && !viaProxy && audio.dataset.epId && audio.dataset.epId === cur.id) {
        cur._proxyTried = true;
        const pos = (isFinite(audio.currentTime) && audio.currentTime > 1) ? audio.currentTime : 0;
        audio.src = '/api/audio?url=' + encodeURIComponent(playableUrl(cur.url));
        if (pos > 1) audio.addEventListener('loadedmetadata', () => { try { audio.currentTime = pos; } catch (e) {} }, { once: true });
        audio.play().catch(() => {});
        return;
      }
    } catch (e) {}
    toast(t(lang, 'toast.errorPlay'));
  });

  setInterval(() => { if (state.sleep.type === 'min') updateSleepLabel(); }, 1000);

  function refreshNowPlayingRows() {
    $$('.ep-row').forEach((row) => {
      const rawId = row.dataset.epId;
      const id = Number.isNaN(Number(rawId)) ? rawId : Number(rawId);
      const playing = state.current && state.current.id === id && state.isPlaying;
      row.classList.toggle('playing', !!playing);
      const pb = row.querySelector('.play-ico-pause');
      const pp = row.querySelector('.play-ico-play');
      if (pb) pb.style.display = playing ? '' : 'none';
      if (pp) pp.style.display = playing ? 'none' : '';
    });
    // Marquee: scroll the playing title only when its TEXT (without the
    // trailing 3em loop gap) is wider than the visible title box. The
    // duplicate copy is hidden until mq-on, so measure the first copy.
    $$('.ep-row.playing .ep-track').forEach((track) => {
      const box = track.closest('.ep-title');
      const tt = track.querySelector('.ep-tt');
      if (!box || !tt) return;
      const cs = getComputedStyle(tt);
      const textW = tt.getBoundingClientRect().width - (parseFloat(cs.paddingInlineEnd) || 0);
      track.classList.toggle('mq-on', textW > box.clientWidth + 4);
    });
  }

  /* ------------------------------ Router ---------------------------- */
  function parseHash() {
    const h = location.hash || '#/';
    if (h.startsWith('#/podcast/')) return { name: 'podcast', param: h.split('/')[2] };
    if (h === '#/search') return { name: 'search' };
    if (h === '#/library') return { name: 'library' };
    if (h === '#/favorites') return { name: 'favorites' };
    if (h === '#/history') return { name: 'history' };
    if (h === '#/downloads') return { name: 'downloads' };
    if (h === '#/learn') return { name: 'learn' };
    return { name: 'home' };
  }

  function navigate(hash) { location.hash = hash; }

  async function render() {
    closeMenus();
    state.queueOpen = false;
    renderQueue();
    if (trState.open) toggleTranscript(); // close transcript panel on navigation (like queue)
    const route = parseHash();
    state.view = route;
    if (route.name !== 'podcast') stopEpNumObserver();
    $$('.tab').forEach((tab) => {
      const r = tab.dataset.route;
      const active = (route.name === 'home' && r === '#/') || (route.name !== 'home' && r === '#/' + route.name);
      tab.classList.toggle('active', active);
    });
    view.scrollTop = 0; window.scrollTo(0, 0);
    switch (route.name) {
      case 'home': return renderHome();
      case 'search': return renderSearch();
      case 'podcast': return renderPodcast(route.param);
      case 'library': return renderLibrary();
      case 'favorites': return renderFavorites();
      case 'history': return renderHistory();
      case 'downloads': return renderDownloads();
      case 'learn': return renderLearn();
    }
  }

  /* ------------------------------ Views ----------------------------- */
  function genreName(id) {
    const g = GENRES.find((x) => x.id === id);
    return g ? g[lang] : id;
  }

  function greetingText() {
    const h = new Date().getHours();
    if (h >= 5 && h < 12) return t(lang, 'home.greetMorning');
    if (h >= 12 && h < 15) return t(lang, 'home.greetAfternoon');
    if (h >= 15 && h < 19) return t(lang, 'home.greetEvening');
    return t(lang, 'home.greetNight');
  }

  function continueCard(ep, idx) {
    const dMs = histDurMs(ep); const pMs = histPosMs(ep);
    const pct = dMs ? Math.min(100, Math.round((pMs / dMs) * 100)) : 0;
    const leftMs = dMs > pMs ? dMs - pMs : 0;
    return `
      <button class="continue-card" data-action="play-episode" data-list="history" data-idx="${idx}">
        ${ep.artwork ? artImg(ep.artwork, ep.title, 'cc-art') : `<div class="cc-art-fallback">${esc((ep.title || '?').charAt(0))}</div>`}
        <span class="cc-body">
          <span class="cc-title">${esc(ep.title || '')}</span>
          <span class="cc-sub">${esc(ep.podcastName || '')}</span>
          <span class="cc-meta">${fmtNum(pct)}٪ · ${esc(fmtDurShort(leftMs))} ${esc(t(lang, 'home.remaining'))}</span>
          <span class="cc-bar"><i style="width:${pct}%"></i></span>
        </span>
        <span class="card-play cc-play"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#play"/></svg></span>
      </button>`;
  }

  function renderHome() {
    view.classList.remove('flat');
    const contItems = (state.history || []).map((ep, i) => ({ ep, i })).filter((x) => x.ep && x.ep.url && histDurMs(x.ep) > 0 && histPosMs(x.ep) > 10000 && histPosMs(x.ep) < histDurMs(x.ep) - 15000);
    view.innerHTML = `
      <section class="hero">
        <span class="greeting">${esc(greetingText())}</span>
        <h1>${esc(t(lang, 'home.heroTitle'))}</h1>
        <p>${esc(t(lang, 'home.heroSub'))}</p>
        <div class="searchbar" style="max-width:560px">
          <input id="heroSearch" type="search" placeholder="${esc(t(lang, 'home.searchPlaceholder'))}" aria-label="${esc(t(lang, 'nav.search'))}" />
          <span class="search-ico"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#search"/></svg></span>
        </div>
      </section>
      ${contItems.length ? `<div class="section-head"><h2>${esc(t(lang, 'home.continueListening'))}</h2></div><div class="continue-rail">${contItems.slice(0, 8).map((x) => continueCard(x.ep, x.i)).join('')}</div>` : ''}
      <div class="section-head">
        <h2>${esc(t(lang, 'home.topCharts'))}</h2>
        <span class="hint">${esc(t(lang, 'home.poweredBy'))}</span>
      </div>
      <div class="chips" id="genreChips"></div>
      <div id="topList" style="margin-top:16px"></div>
      <div class="section-head" style="margin-top:30px">
        <h2>${esc(t(lang, 'home.faSection'))}</h2>
        <span class="hint">${esc(t(lang, 'home.faSource'))}</span>
      </div>
      <div id="faGrid" style="margin-top:4px"><div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(6)}</div></div>
    `;
    renderChips();
    $('#heroSearch').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { state.searchTerm = e.target.value.trim(); navigate('#/search'); }
    });
    loadTop();
    loadFaHome();
  }

  function renderChips() {
    const box = $('#genreChips');
    if (!box) return;
    box.innerHTML = GENRES.map((g) => `<button class="chip ${state.genre === g.id ? 'active' : ''}" data-action="chip-genre" data-genre="${g.id}">${esc(g[lang])}</button>`).join('');
  }

  async function loadTop() {
    const box = $('#topList');
    if (!box) return;
    state.top.loading = true; state.top.error = false;
    box.innerHTML = skeletonRows(6);
    try {
      const data = await api(`/api/top?genre=${encodeURIComponent(state.genre)}&limit=50`);
      state.top.results = data.results || [];
      state.top.loading = false;
      if (!box.isConnected) return;
      if (!state.top.results.length) { box.innerHTML = emptyState('headphones', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint')); return; }
      box.innerHTML = `<div class="rank-list">` + state.top.results.slice(0, 50).map((p) => rankRow(p)).join('') + `</div>`;
    } catch (e) {
      state.top.error = true; state.top.loading = false;
      if (!box.isConnected) return;
      box.innerHTML = emptyState('refresh', t(lang, 'home.loadError'), '', true);
    }
  }

  function rankRow(p) {
    return `
      <button class="rank-row" data-action="open-podcast" data-id="${p.id}">
        <span class="rank-num">${fmtNum(p.rank || 0)}</span>
        ${p.artwork ? artImg(p.artwork, p.name, '', 'art-fallback-sm') : `<div class="art-fallback-sm">${esc((p.name || '?').charAt(0))}</div>`}
        <span class="rank-meta">
          <span class="name">${esc(p.name)}</span>
          <span class="sub">${esc(p.author || '')}${p.episodeCount ? ' · ' + fmtNum(p.episodeCount) + ' ' + esc(t(lang, 'podcast.episodesUnit')) : ''}</span>
        </span>
        <span class="rank-arrow"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#chevron-down"/></svg></span>
      </button>`;
  }

  function renderSearch() {
    view.classList.add('flat');
    view.innerHTML = `
      <div class="searchbar" style="max-width:720px;margin:6px auto 4px">
        <input id="searchInput" type="search" value="${esc(state.searchTerm)}" placeholder="${esc(t(lang, 'home.searchPlaceholder'))}" aria-label="${esc(t(lang, 'nav.search'))}" />
        <span class="search-ico"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#search"/></svg></span>
      </div>
            <div class="source-wrap"><div class="sort-seg" id="searchSourceSeg" role="group">
        <button type="button" class="sort-btn" data-src="itunes" aria-pressed="true">${esc(t(lang, 'search.sourceItunes'))}</button>
        <button type="button" class="sort-btn" data-src="fa" aria-pressed="false">${esc(t(lang, 'search.sourceFa'))}</button>
        <button type="button" class="sort-btn" data-src="shenoto" aria-pressed="false">${esc(t(lang, 'search.sourceShenoto'))}</button>
        <button type="button" class="sort-btn" data-src="gpodder" aria-pressed="false">${esc(t(lang, 'search.sourceGpodder'))}</button>
        <button type="button" class="sort-btn" data-src="archive" aria-pressed="false">${esc(t(lang, 'search.sourceArchive'))}</button>
        <button type="button" class="sort-btn" data-src="castbox" aria-pressed="false">${esc(t(lang, 'search.sourceCastbox'))}</button>
        <button type="button" class="sort-btn" data-src="librivox" aria-pressed="false">${esc(t(lang, 'search.sourceLibrivox'))}</button>
        <button type="button" class="sort-btn" data-src="commons" aria-pressed="false">${esc(t(lang, 'search.sourceCommons'))}</button>
      </div></div>
      <div class="source-wrap" id="shenotoKindWrap" hidden><div class="sort-seg" id="shenotoKindSeg" role="group">
        <button type="button" class="sort-btn" data-kind="channel" aria-pressed="true">${esc(t(lang, 'shenoto.channels'))}</button>
        <button type="button" class="sort-btn" data-kind="episode" aria-pressed="false">${esc(t(lang, 'shenoto.episodes'))}</button>
        <button type="button" class="sort-btn" data-kind="book" aria-pressed="false">${esc(t(lang, 'shenoto.books'))}</button>
      </div></div>
      <div class="source-wrap" id="archiveKindWrap" hidden><div class="sort-seg" id="archiveKindSeg" role="group">
        <button type="button" class="sort-btn" data-akind="podcast" aria-pressed="true">${esc(t(lang, 'archive.kindPodcast'))}</button>
        <button type="button" class="sort-btn" data-akind="book" aria-pressed="false">${esc(t(lang, 'archive.kindBook'))}</button>
      </div></div>
      <div class="source-wrap" id="librivoxByWrap" hidden><div class="sort-seg" id="librivoxBySeg" role="group">
        <button type="button" class="sort-btn" data-lvby="title" aria-pressed="true">${esc(t(lang, 'librivox.byTitle'))}</button>
        <button type="button" class="sort-btn" data-lvby="author" aria-pressed="false">${esc(t(lang, 'librivox.byAuthor'))}</button>
      </div></div>
      <div id="searchBody"></div>
    `;
    const input = $('#searchInput');
    let deb;
    input.addEventListener('input', () => {
      clearTimeout(deb);
      deb = setTimeout(async () => {
        state.searchTerm = input.value.trim();
        await runSearch();
      }, 420);
    });
    input.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { clearTimeout(deb); state.searchTerm = input.value.trim(); runSearch(); }
    });
    const applySource = () => {
      const src = state.searchSource || 'itunes';
      $$('#searchSourceSeg button').forEach((b) => { const on = b.dataset.src === src; b.classList.toggle('active', on); b.setAttribute('aria-pressed', String(on)); });
      const kw = $('#shenotoKindWrap'); if (kw) kw.hidden = src !== 'shenoto';
      const kind = state.shenotoKind || 'channel';
      $$('#shenotoKindSeg button').forEach((b) => { const on = b.dataset.kind === kind; b.classList.toggle('active', on); b.setAttribute('aria-pressed', String(on)); });
      const awrap = $('#archiveKindWrap'); if (awrap) awrap.hidden = src !== 'archive';
      const akind = state.archiveKind || 'podcast';
      $$('#archiveKindSeg button').forEach((b) => { const on = b.dataset.akind === akind; b.classList.toggle('active', on); b.setAttribute('aria-pressed', String(on)); });
      const lvwrap = $('#librivoxByWrap'); if (lvwrap) lvwrap.hidden = src !== 'librivox';
      const lvby = state.librivoxBy || 'title';
      $$('#librivoxBySeg button').forEach((b) => { const on = b.dataset.lvby === lvby; b.classList.toggle('active', on); b.setAttribute('aria-pressed', String(on)); });
      const ph = { fa: t(lang, 'search.placeholderFa'), shenoto: t(lang, 'search.placeholderShenoto'), gpodder: t(lang, 'search.placeholderGpodder'), archive: t(lang, 'search.placeholderArchive'), castbox: t(lang, 'search.placeholderCastbox'), librivox: t(lang, 'search.placeholderLibrivox'), commons: t(lang, 'search.placeholderCommons') };
      input.placeholder = ph[src] || t(lang, 'home.searchPlaceholder');
    };
    $$('#searchSourceSeg button').forEach((b) => b.addEventListener('click', () => { state.searchSource = b.dataset.src; applySource(); runSearch(); }));
    $$('#shenotoKindSeg button').forEach((b) => b.addEventListener('click', () => { state.shenotoKind = b.dataset.kind; applySource(); runSearch(); }));
    $$('#archiveKindSeg button').forEach((b) => b.addEventListener('click', () => { state.archiveKind = b.dataset.akind; applySource(); runSearch(); }));
    $$('#librivoxBySeg button').forEach((b) => b.addEventListener('click', () => { state.librivoxBy = b.dataset.lvby; applySource(); runSearch(); }));
    applySource();
    runSearch();
  }

  async function runSearch() {
    const body = $('#searchBody');
    if (!body) return;
    const source = state.searchSource || 'itunes';
    if (!state.searchTerm) {
      if (source === 'shenoto') { renderShenotoCategories(body); return; }
      if (source === 'gpodder') { runGpodder(body); return; }
      if (source === 'archive') { runArchive(body, state.archiveKind || 'podcast'); return; }
      if (source === 'librivox') { body.innerHTML = emptyState('headphones', t(lang, 'librivox.searchHint'), ''); return; }
      if (source === 'commons') { body.innerHTML = emptyState('headphones', t(lang, 'commons.searchHint'), ''); return; }
      if (source === 'castbox') { body.innerHTML = emptyState('headphones', t(lang, 'castbox.searchHint'), '') + castboxOpenHtml(''); return; }
      renderRecents(body); return;
    }
    state.searchLoading = true; state.searchError = false;
    body.innerHTML = `<div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(6)}</div>`;
    try {
      let html = '';
      if (source === 'fa') {
        const data = await api(`/api/fa-podcasts?q=${encodeURIComponent(state.searchTerm)}&limit=60`);
        const results = data.results || [];
        html = results.length
          ? `<div class="grid" style="margin-top:14px">` + results.map(podcastCard).join('') + `</div>`
          : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
      } else if (source === 'shenoto') {
        const kind = state.shenotoKind || 'channel';
        const data = await api(`/api/shenoto/search?kind=${kind}&q=${encodeURIComponent(state.searchTerm)}&limit=30`);
        const results = data.results || [];
        if (!results.length) html = emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
        else html = `<div class="grid" style="margin-top:14px">` + results.map(kind === 'channel' ? shnChannelCard : shnAlbumCard).join('') + `</div>`;
      } else if (source === 'gpodder') {
        const data = await api(`/api/gpodder/search?q=${encodeURIComponent(state.searchTerm)}&limit=30`);
        const results = data.results || [];
        html = results.length
          ? `<div class="grid" style="margin-top:14px">` + results.map(podcastCard).join('') + `</div>`
          : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
      } else if (source === 'archive') {
        html = await archiveSearchHtml(state.searchTerm, lang, state.archiveKind || 'podcast');
      } else if (source === 'librivox') {
        html = await librivoxSearchHtml(state.searchTerm, state.librivoxBy || 'title');
      } else if (source === 'commons') {
        html = await commonsSearchHtml(state.searchTerm);
      } else if (source === 'castbox') {
        const data = await api(`/api/castbox/search?q=${encodeURIComponent(state.searchTerm)}`);
        const results = data.results || [];
        html = results.length
          ? `<div class="grid" style="margin-top:14px">` + results.map(castboxCard).join('') + `</div>`
          : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint')) + castboxOpenHtml(state.searchTerm);
      } else {
        const data = await api(`/api/search?term=${encodeURIComponent(state.searchTerm)}&limit=40`);
        state.searchResults = data.results || [];
        html = state.searchResults.length
          ? `<div class="grid" style="margin-top:14px">` + state.searchResults.map(podcastCard).join('') + `</div>`
          : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
      }
      state.searchLoading = false;
      if (!body.isConnected) return;
      body.innerHTML = html;
      pushRecent(state.searchTerm);
    } catch (e) {
      state.searchLoading = false; state.searchError = true;
      if (!body.isConnected) return;
      body.innerHTML = searchErrorHtml(source, state.searchTerm);
    }
  }

  function renderRecents(body) {
    const recents = state.recents || [];
    body.innerHTML = `
      ${recents.length ? `
        <div class="section-head" style="margin-top:18px"><h2 style="font-size:16px">${esc(t(lang, 'home.recents'))}</h2>
          <button class="link-btn" data-action="clear-recents">${esc(t(lang, 'home.clearRecents'))}</button></div>
        <div class="chips">${recents.map((r) => `<button class="chip" data-action="recent-search" data-term="${esc(r)}">${esc(r)}</button>`).join('')}</div>` : ''}
      <div class="state"><div class="big"><svg class="ic empty-ic" aria-hidden="true"><use href="/icons/sprite.svg#headphones"/></svg></div><h3>${esc(t(lang, 'home.topCharts'))}</h3><p>${esc(t(lang, 'home.heroSub'))}</p></div>
    `;
  }

  function podcastCard(p) {
    return `
      <button class="card ${isFollowing(p.id) ? 'followed' : ''}" data-action="open-podcast" data-id="${p.id}">
        <div class="art-wrap">${p.artwork ? artImg(p.artwork, p.name, 'art') : `<div class="art-fallback">${esc((p.name || '?').charAt(0))}</div>`}<span class="card-play"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#play"/></svg></span></div>
        <div class="name">${esc(p.name)}</div>
        <div class="author">${esc(p.author || '')}</div>
        <div class="genre">${esc(p.genre || '')}</div>
        ${p.source ? `<span class="src-badge">${esc(t(lang, ({ fa: 'search.sourceFa', shenoto: 'search.sourceShenoto', gpodder: 'search.sourceGpodder', archive: 'search.sourceArchive', librivox: 'search.sourceLibrivox', commons: 'search.sourceCommons', castbox: 'search.sourceCastbox' })[p.source] || 'search.sourceItunes'))}</span>` : ''}
      </button>`;
  }

  async function loadFaHome() {
    const box = $('#faGrid');
    if (!box) return;
    try {
      const data = await api('/api/fa-podcasts?limit=24');
      if (!box.isConnected) return;
      const results = data.results || [];
      box.innerHTML = results.length ? `<div class="grid">` + results.map(podcastCard).join('') + `</div>` : '';
    } catch (e) { if (box.isConnected) box.innerHTML = ''; }
  }

  function shnChannelCard(c) {
    return `
      <button class="card" data-action="open-shenoto-channel" data-slug="${esc(c.slug || '')}">
        ${c.artwork ? artImg(c.artwork, c.name, 'art') : `<div class="art-fallback">${esc((c.name || '?').charAt(0))}</div>`}
        <div class="name">${esc(c.name || '')}</div>
        <div class="author">${c.episodeCount ? fmtNum(c.episodeCount) + ' ' + esc(t(lang, 'podcast.episodesUnit')) : esc(t(lang, 'shenoto.channelLabel'))}</div>
        <span class="src-badge">${esc(t(lang, 'search.sourceShenoto'))}</span>
      </button>`;
  }

  function shnAlbumCard(a) {
    const kind = a.kind === 'book' ? 'book' : 'episode';
    return `
      <button class="card" data-action="open-shenoto-album" data-id="${esc(a.albumId ?? a.id)}" data-kind="${kind}">
        ${a.artwork ? artImg(a.artwork, a.title, 'art') : `<div class="art-fallback">${esc((a.title || '?').charAt(0))}</div>`}
        <div class="name">${esc(a.title || '')}</div>
        <div class="author">${esc(a.podcastName || a.channel || '')}</div>
        <div class="genre">${a.durationDetail ? esc(a.durationDetail) : a.duration ? esc(fmtDurShort(a.duration)) : ''}</div>
        <span class="src-badge">${esc(t(lang, 'search.sourceShenoto'))}</span>
      </button>`;
  }

  function castboxOpenHtml(term) {
    const q = term || 'podcast';
    return `<div style="text-align:center;margin-top:16px"><a class="btn" href="https://castbox.fm/search/${encodeURIComponent(q)}" target="_blank" rel="noopener noreferrer">${esc(t(lang, 'castbox.openSearch'))}</a></div>`;
  }

  function searchErrorHtml(source) {
    if (source === 'shenoto') return emptyState('refresh', t(lang, 'shenoto.unavailable'), t(lang, 'shenoto.unavailableHint'), true);
    if (source === 'gpodder') return emptyState('refresh', t(lang, 'gpodder.unavailable'), t(lang, 'gpodder.unavailableHint'), true);
    if (source === 'archive') return emptyState('refresh', t(lang, 'archive.unavailable'), t(lang, 'archive.unavailableHint'), true);
    if (source === 'librivox') return emptyState('refresh', t(lang, 'librivox.unavailable'), t(lang, 'librivox.unavailableHint'), true);
    if (source === 'commons') return emptyState('refresh', t(lang, 'commons.unavailable'), t(lang, 'commons.unavailableHint'), true);
    if (source === 'castbox') return emptyState('refresh', t(lang, 'castbox.unavailable'), t(lang, 'castbox.unavailableHint'), true) + castboxOpenHtml(state.searchTerm || '');
    return emptyState('refresh', t(lang, 'home.loadError'), '', true);
  }

  async function runGpodder(body) {
    body.innerHTML = `<div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(6)}</div>`;
    try {
      const data = await api('/api/gpodder/toplist?limit=30');
      const results = data.results || [];
      if (!body.isConnected) return;
      body.innerHTML = results.length
        ? `<div class="grid" style="margin-top:14px">` + results.map(podcastCard).join('') + `</div>`
        : emptyState('search', t(lang, 'home.noResults'), '');
    } catch (e) { if (body.isConnected) body.innerHTML = searchErrorHtml('gpodder'); }
  }

  async function archiveSearchHtml(q, lg, kind) {
    const data = await api(`/api/archive/search?lang=${lg}&kind=${kind || 'podcast'}&q=${encodeURIComponent(q || '')}&limit=24`);
    const results = data.results || [];
    return results.length
      ? `<div class="grid" style="margin-top:14px">` + results.map(archiveCard).join('') + `</div>`
      : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
  }

  async function runArchive(body, kind) {
    body.innerHTML = `<div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(6)}</div>`;
    try {
      const html = await archiveSearchHtml('', lang, kind || 'podcast');
      if (body.isConnected) body.innerHTML = html;
    } catch (e) { if (body.isConnected) body.innerHTML = searchErrorHtml('archive'); }
  }

  async function librivoxSearchHtml(q, by) {
    const data = await api(`/api/librivox/search?by=${by === 'author' ? 'author' : 'title'}&q=${encodeURIComponent(q)}&limit=20`);
    const results = data.results || [];
    return results.length
      ? `<div class="grid" style="margin-top:14px">` + results.map(lvCard).join('') + `</div>`
      : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
  }

  function archiveCard(it) {
    return `
      <button class="card" data-action="open-podcast" data-id="ia:${esc(it.id)}">
        ${it.artwork ? artImg(it.artwork, it.title, 'art') : `<div class="art-fallback">${esc((it.title || '?').charAt(0))}</div>`}
        <div class="name">${esc(it.title || '')}</div>
        <div class="author">${esc(it.creator || '')}</div>
        <div class="genre">${it.date ? esc(fmtDate(it.date)) : ''}${it.downloads ? ' · ' + fmtNum(it.downloads) + ' ' + esc(t(lang, 'archive.downloads')) : ''}</div>
        <span class="src-badge">${esc(t(lang, 'search.sourceArchive'))}</span>
      </button>`;
  }

  function lvCard(b) {
    return `
      <button class="card" data-action="open-podcast" data-id="lv:${esc(b.id)}">
        ${b.artwork ? artImg(b.artwork, b.title, 'art') : `<div class="art-fallback">${esc((b.title || '?').charAt(0))}</div>`}
        <div class="name">${esc(b.title || '')}</div>
        <div class="author">${esc(b.author || '')}</div>
        <div class="genre">${b.sections ? fmtNum(b.sections) + ' ' + esc(t(lang, 'podcast.episodesUnit')) : ''}${b.language ? ' · ' + esc(b.language) : ''}</div>
        <span class="src-badge">${esc(t(lang, 'search.sourceLibrivox'))}</span>
      </button>`;
  }

  async function commonsSearchHtml(q) {
    const data = await api(`/api/commons/search?q=${encodeURIComponent(q)}&limit=24`);
    const results = data.results || [];
    return results.length
      ? `<div class="grid" style="margin-top:14px">` + results.map(commonsCard).join('') + `</div>`
      : emptyState('search', t(lang, 'home.noResults'), t(lang, 'home.noResultsHint'));
  }

  function commonsCard(c) {
    const sizeMb = c.size ? ' · ' + fmtNum(Math.max(1, Math.round(c.size / 1048576))) + 'MB' : '';
    return `
      <button class="card" data-action="open-podcast" data-id="wc:${esc(c.id)}">
        ${c.artwork ? artImg(c.artwork, c.title, 'art') : `<div class="art-fallback">${esc((c.title || '?').charAt(0))}</div>`}
        <div class="name">${esc(c.title || '')}</div>
        <div class="author">${esc(c.creator || '')}</div>
        <div class="genre">${c.license ? esc(c.license) : ''}${sizeMb}</div>
        <span class="src-badge">${esc(t(lang, 'search.sourceCommons'))}</span>
      </button>`;
  }

  function castboxCard(c) {
    const href = c.url || ('https://castbox.fm/search/' + encodeURIComponent(c.name || ''));
    return `
      <a class="card" href="${esc(href)}" target="_blank" rel="noopener noreferrer">
        ${c.artwork ? artImg(c.artwork, c.name, 'art') : `<div class="art-fallback">${esc((c.name || '?').charAt(0))}</div>`}
        <div class="name">${esc(c.name || '')}</div>
        <div class="author">${esc(c.author || '')}</div>
        <div class="genre">${esc((c.description || '').slice(0, 90))}</div>
        <span class="src-badge">${esc(t(lang, 'search.sourceCastbox'))}</span>
      </a>`;
  }

  async function renderShenotoCategories(body) {
    body.innerHTML = `<div class="section-head" style="margin-top:18px"><h2 style="font-size:16px">${esc(t(lang, 'shenoto.browseCategories'))}</h2></div>` + skeletonRows(4);
    try {
      const data = await api('/api/shenoto/categories');
      if (!body.isConnected) return;
      const flat = [];
      for (const c of (data.categories || [])) { flat.push(c); for (const ch of (c.children || [])) flat.push(ch); }
      body.innerHTML = `<div class="section-head" style="margin-top:18px"><h2 style="font-size:16px">${esc(t(lang, 'shenoto.browseCategories'))}</h2></div>` +
        (flat.length ? `<div class="chips">` + flat.map((c) => `<button class="chip" data-action="shenoto-browse" data-cat="${esc(c.id)}" data-title="${esc(c.title)}">${esc(c.title)}</button>`).join('') + `</div>`
        : emptyState('search', t(lang, 'home.noResults'), ''));
    } catch (e) {
      if (!body.isConnected) return;
      body.innerHTML = emptyState('refresh', t(lang, 'shenoto.unavailable'), t(lang, 'shenoto.unavailableHint'), true);
    }
  }

  async function openShenotoChannel(slug) {
    if (!slug) return;
    view.classList.add('flat');
    state.podcast = { meta: null, episodes: [], loading: true, error: false, visible: 60, descExpanded: false, epQuery: '', epSort: 'desc' };
    view.innerHTML = `<div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(8)}</div>`;
    try {
      const feed = await api('/api/shenoto/feed?slug=' + encodeURIComponent(slug));
      if (feed.podcast && (feed.episodes || []).length) {
        state.podcast = { meta: feed.podcast, episodes: feed.episodes || [], loading: false, error: false, visible: 60, descExpanded: false, epQuery: '', epSort: 'desc' };
        renderPodcastBody();
        return;
      }
    } catch (e) { /* fall through to metadata view */ }
    try {
      const ch = await api('/api/shenoto/channel?slug=' + encodeURIComponent(slug));
      renderShenotoChannelInfo(ch, slug);
    } catch (e) {
      view.innerHTML = emptyState('refresh', t(lang, 'shenoto.unavailable'), t(lang, 'shenoto.unavailableHint'), true);
    }
  }

  async function renderShenotoChannelInfo(ch, slug) {
    let eps = [];
    try { const d = await api('/api/shenoto/episodes?slug=' + encodeURIComponent(slug) + '&limit=30'); eps = d.results || []; } catch (e) {}
    view.innerHTML = `
      <button class="back-link" data-action="go-back">← ${esc(t(lang, 'nav.search'))}</button>
      <section class="pod-head">
        ${ch.artwork ? artImg(ch.artwork, ch.title, 'art', 'art-fallback') : `<div class="art-fallback">${esc((ch.title || '?').charAt(0))}</div>`}
        <div class="pod-info">
          <h1>${esc(ch.title || '')}</h1>
          <div class="author">${esc(t(lang, 'shenoto.channelLabel'))} · ${esc(t(lang, 'search.sourceShenoto'))}</div>
          <div class="pod-tags">
            ${(ch.categories || []).map((c) => `<span class="tag">${esc(c)}</span>`).join('')}
            ${ch.subscribers != null ? `<span class="tag">${fmtNum(ch.subscribers)} ${esc(t(lang, 'shenoto.subscribers'))}</span>` : ''}
            ${ch.listens != null ? `<span class="tag">${fmtNum(ch.listens)} ${esc(t(lang, 'shenoto.listens'))}</span>` : ''}
          </div>
          <p class="pod-desc">${esc(ch.description || '')}</p>
          <div class="pod-actions">
            ${ch.url ? `<a class="btn primary" href="${esc(ch.url)}" target="_blank" rel="noopener noreferrer">${esc(t(lang, 'shenoto.openInShenoto'))}</a>` : ''}
          </div>
          <p class="hint" style="margin-top:8px">${esc(t(lang, 'shenoto.noFeed'))}</p>
        </div>
      </section>
      ${eps.length ? `<div class="section-head"><h2>${esc(t(lang, 'shenoto.episodes'))}</h2><span class="hint">${fmtNum(eps.length)}</span></div><div class="grid" style="margin-top:14px">${eps.map(shnAlbumCard).join('')}</div>` : ''}`;
  }

  async function openShenotoAlbum(id, kind) {
    view.classList.add('flat');
    view.innerHTML = `<div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(4)}</div>`;
    try {
      const a = await api(`/api/shenoto/album?id=${encodeURIComponent(id)}&kind=${kind === 'book' ? 'book' : 'episode'}`);
      if (a.audioUrl) {
        const meta = {
          id: 'sh-album:' + a.albumId, name: a.channel || a.title || '', author: a.narrator || a.writer || '',
          artwork: a.artwork || '', genre: (a.categories || [])[0] || t(lang, 'search.sourceShenoto'),
          episodeCount: 1, url: a.url || '', description: a.description || '', source: 'shenoto',
        };
        const ep = {
          id: 'shn:' + (a.kind === 'book' ? 'book' : 'episode') + ':' + a.albumId,
          podcastId: meta.id, podcastName: meta.name, title: a.title || meta.name,
          description: a.description || '', url: a.audioUrl, artwork: a.artwork || '',
          date: a.createdAt || '', duration: a.duration || 0,
        };
        state.podcast = { meta, episodes: [ep], loading: false, error: false, visible: 60, descExpanded: false, epQuery: '', epSort: 'desc' };
        renderPodcastBody();
      } else {
        const credits = [a.narrator, a.writer, a.translator].filter(Boolean).join('، ');
        view.innerHTML = `
          <button class="back-link" data-action="go-back">← ${esc(t(lang, 'nav.search'))}</button>
          <section class="pod-head">
            ${a.artwork ? artImg(a.artwork, a.title, 'art', 'art-fallback') : `<div class="art-fallback">${esc((a.title || '?').charAt(0))}</div>`}
            <div class="pod-info">
              <h1>${esc(a.title || '')}</h1>
              <div class="author">${esc(a.channel || '')}${credits ? ' · ' + esc(credits) : ''}</div>
              <div class="pod-tags">
                ${(a.categories || []).map((c) => `<span class="tag">${esc(c)}</span>`).join('')}
                ${a.durationDetail ? `<span class="tag">${esc(a.durationDetail)}</span>` : ''}
                <span class="src-badge">${esc(t(lang, 'search.sourceShenoto'))}</span>
              </div>
              <p class="pod-desc">${esc(a.description || '')}</p>
              <div class="pod-actions">
                ${a.url ? `<a class="btn primary" href="${esc(a.url)}" target="_blank" rel="noopener noreferrer">${esc(t(lang, 'shenoto.openInShenoto'))}</a>` : ''}
              </div>
              <p class="hint" style="margin-top:8px">${esc(t(lang, 'shenoto.noPlayback'))}</p>
            </div>
          </section>`;
        toast(t(lang, 'shenoto.noPlayback'));
      }
    } catch (e) {
      view.innerHTML = emptyState('refresh', t(lang, 'shenoto.unavailable'), t(lang, 'shenoto.unavailableHint'), true);
    }
  }

  async function renderPodcast(id) {
    view.classList.add('flat');
    state.podcast = { meta: null, episodes: [], loading: true, error: false, visible: 60, descExpanded: false, epQuery: '', epSort: 'desc'  };
    view.innerHTML = `<div class="skeleton-grid">${'<div class="sk"><div class="a"></div><div class="l"></div><div class="l short"></div></div>'.repeat(8)}</div>`;
    try {
      const data = await api(podcastEndpoint(id));
      state.podcast = { meta: data.podcast, episodes: data.episodes || [], loading: false, error: false, visible: 60, descExpanded: false, epQuery: '', epSort: 'desc'  };
      renderPodcastBody();
    } catch (e) {
      state.podcast = { meta: null, episodes: [], loading: false, error: true, visible: 60, descExpanded: false, epQuery: '', epSort: 'desc'  };
      view.innerHTML = emptyState('refresh', t(lang, 'home.loadError'), '', true, id);
    }
  }

  function renderPodcastBody() {
    const { meta, episodes, visible, descExpanded } = state.podcast;
    if (!meta) return;
    const following = isFollowing(meta.id);
    view.innerHTML = `
      <button class="back-link" data-action="go-back">← ${esc(t(lang, 'nav.search'))}</button>
      ${meta.artwork ? `<div class="pod-backdrop" style="background-image:url('${esc(meta.artwork)}')"></div>` : ''}
      <section class="pod-head">
        ${meta.artwork ? artImg(meta.artwork, meta.name, 'art', 'art-fallback') : `<div class="art-fallback">${esc((meta.name || '?').charAt(0))}</div>`}
        <div class="pod-info">
          <h1>${esc(meta.name)}</h1>
          <div class="author">${esc(t(lang, 'podcast.by'))} ${esc(meta.author || '')}</div>
          <div class="pod-tags">
            ${meta.genre ? `<span class="tag">${esc(meta.genre)}</span>` : ''}
            <span class="tag">${fmtNum(meta.episodeCount)} ${esc(t(lang, 'podcast.episodesUnit'))}</span>
          </div>
          <p class="pod-desc ${descExpanded ? '' : 'clamped'}" id="podDesc">${esc(meta.description || '')}</p>
          ${(meta.description || '').length > 220 ? `<button class="link-btn" data-action="toggle-desc" style="padding-inline-start:0">${esc(descExpanded ? t(lang, 'podcast.showLess') : t(lang, 'podcast.showMore'))}</button>` : ''}
          <div class="pod-actions">
            <button class="btn primary" data-action="play-latest" data-id="${meta.id}">
              <svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#play"/></svg>
              ${esc(t(lang, 'podcast.playLatest'))}
            </button>
            <button class="btn ${following ? 'active' : ''}" data-action="follow" data-id="${meta.id}">
              ${following ? '✓ ' + esc(t(lang, 'podcast.following')) : esc(t(lang, 'podcast.follow'))}
            </button>
            ${meta.url ? `<a class="btn" href="${esc(meta.url)}" target="_blank" rel="noopener noreferrer">
              <svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#external"/></svg>
              ${esc(meta.source ? t(lang, 'podcast.website') : 'Apple')}</a>` : ''}
          </div>
        </div>
      </section>
      <div class="section-head"><h2>${esc(t(lang, 'podcast.episodes'))}</h2><span class="hint">${fmtNum(episodes.length)}</span></div>
      <div class="ep-toolbar">
        <div class="searchbar ep-searchbar">
          <input id="epSearchInput" type="search" value="${esc(state.podcast.epQuery || '')}" placeholder="${esc(t(lang, 'podcast.searchEpisodes'))}" aria-label="${esc(t(lang, 'podcast.searchEpisodes'))}" />
          <button class="icon-btn stroke-ico ep-clear-btn ${state.podcast.epQuery ? '' : 'hidden'}" id="epClearBtn" data-action="clear-ep-search" aria-label="${esc(t(lang, 'podcast.clearSearch'))}" title="${esc(t(lang, 'podcast.clearSearch'))}"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#close"/></svg></button>
          <span class="search-ico"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#search"/></svg></span>
        </div>
        <span class="sort-label">${esc(t(lang, 'podcast.sortLabel'))}</span>
        <div class="sort-seg" role="group" aria-label="${esc(t(lang, 'podcast.sortByDate'))}">
          <button class="sort-btn ${(state.podcast.epSort || 'desc') !== 'asc' ? 'active' : ''}" data-action="sort-episodes" data-sort="desc" aria-pressed="${(state.podcast.epSort || 'desc') !== 'asc'}"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#chevron-down"/></svg>${esc(t(lang, 'podcast.newestFirst'))}</button>
          <button class="sort-btn ${state.podcast.epSort === 'asc' ? 'active' : ''}" data-action="sort-episodes" data-sort="asc" aria-pressed="${state.podcast.epSort === 'asc'}"><svg class="ic icx" style="transform:rotate(180deg)"aria-hidden="true"><use href="/icons/sprite.svg#chevron-down"/></svg>${esc(t(lang, 'podcast.oldestFirst'))}</button>
        </div>
        <span class="filter-meta" id="epFilterMeta"></span>
      </div>
      <div class="ep-list" id="epList"></div>
      <div id="epMore"></div>
    `;
    renderEpList();
    const epInput = $('#epSearchInput');
    if (epInput) {
      let epDeb;
      epInput.addEventListener('input', () => {
        clearTimeout(epDeb);
        epDeb = setTimeout(() => {
          if (!state.podcast) return;
          state.podcast.epQuery = epInput.value;
          state.podcast.visible = 60;
          renderEpList();
        }, 250);
      });
    }
  }

  /* Episode number badge: a small animated counter that pops in beside the
     episode the user is looking at (scroll-settle on the podcast page, or a
     tap on its play button), then fades away after a couple of seconds. */
  let epNumObserver = null;
  let epNumHideTimer = null;
  function showEpNum(row) {
    if (!row) return;
    document.querySelectorAll('.ep-row.ep-num-show').forEach((r) => { if (r !== row) r.classList.remove('ep-num-show'); });
    row.classList.add('ep-num-show');
    clearTimeout(epNumHideTimer);
    epNumHideTimer = setTimeout(() => row.classList.remove('ep-num-show'), 2400);
  }
  function stopEpNumObserver() {
    if (epNumObserver) { epNumObserver.disconnect(); epNumObserver = null; }
    clearTimeout(epNumHideTimer);
  }
  function bindEpNumObserver() {
    stopEpNumObserver();
    const box = $('#epList');
    if (!box || !('IntersectionObserver' in window)) return;
    let settle = null;
    let candidate = null;
    epNumObserver = new IntersectionObserver((entries) => {
      for (const en of entries) { if (en.isIntersecting) candidate = en.target; }
      if (candidate) {
        const c = candidate;
        clearTimeout(settle);
        settle = setTimeout(() => { if (c.isConnected) showEpNum(c); }, 280);
      }
    }, { rootMargin: '-72px 0px -74% 0px', threshold: 0 });
    box.querySelectorAll('.ep-row').forEach((r) => epNumObserver.observe(r));
  }

  function renderEpList() {
    const box = $('#epList');
    if (!box || !state.podcast) return;
    const { episodes, visible } = state.podcast;
    const filtered = getVisibleEpisodes();
    const moreBox = $('#epMore');
    const metaEl = $('#epFilterMeta');
    const hasFilter = !!((state.podcast.epQuery || '').trim());
    if (metaEl) metaEl.textContent = (hasFilter || state.podcast.epSort === 'asc') ? `${fmtNum(filtered.length)} ${t(lang, 'podcast.resultsCount')}` : '';
    const clearBtn = $('#epClearBtn');
    if (clearBtn) clearBtn.classList.toggle('hidden', !hasFilter);
    if (!episodes.length) {
      box.innerHTML = `<div class="state"><div class="big"><svg class="ic empty-ic" aria-hidden="true"><use href="/icons/sprite.svg#library"/></svg></div><h3>${esc(t(lang, 'podcast.noEpisodes'))}</h3></div>`;
      if (moreBox) moreBox.innerHTML = '';
      return;
    }
    if (!filtered.length) {
      box.innerHTML = `<div class="state" style="padding:38px 16px"><div class="big"><svg class="ic empty-ic" aria-hidden="true"><use href="/icons/sprite.svg#search"/></svg></div><h3>${esc(t(lang, 'podcast.noEpisodeResults'))}</h3><p>${esc(t(lang, 'podcast.noEpisodeResultsHint'))}</p><button class="btn" data-action="clear-ep-search">${esc(t(lang, 'podcast.clearSearch'))}</button></div>`;
      if (moreBox) moreBox.innerHTML = '';
      return;
    }
    const list = filtered.slice(0, visible);
    box.innerHTML = list.map((ep, i) => epRow(ep, i, 'episodes')).join('');
    if (moreBox) {
      moreBox.innerHTML = filtered.length > visible
        ? `<div style="text-align:center;margin-top:14px"><button class="btn" data-action="show-more-eps">${esc(t(lang, 'podcast.showMore'))} (${fmtNum(filtered.length - visible)})</button></div>`
        : '';
    }
    bindEpNumObserver();
    refreshNowPlayingRows();
  }

  function titleTextDir(s) {
    const str = String(s || '');
    for (const ch of str) {
      const c = ch.codePointAt(0) || 0;
      if ((c >= 0x0590 && c <= 0x08FF) || (c >= 0xFB50 && c <= 0xFEFF)) return 'rtl';
      if ((c >= 65 && c <= 90) || (c >= 97 && c <= 122)) return 'ltr';
    }
    return 'ltr';
  }

  function epRow(ep, idx, listName) {
    const playing = state.current && state.current.id === ep.id && state.isPlaying;
    const mqDur = Math.max(7, Math.min(28, Math.round(String(ep.title || '').length * 0.32)));
    const fav = isFav(ep.id);
    const h = histEntry(ep.id);
    const pct = h && h.duration ? Math.min(100, Math.round((histPosMs(h) / histDurMs(h)) * 100)) : 0;
    return `
      <div class="ep-row ${playing ? 'playing' : ''}" data-ep-id="${ep.id}">
        <span class="ep-num" aria-hidden="true">#${fmtNum(idx + 1)}</span>
        <div class="ep-title-line"><span class="eq" aria-hidden="true"><i></i><i></i><i></i></span><div class="ep-title md-${titleTextDir(ep.title)}"><span class="ep-tt1">${esc(ep.title)}</span><span class="ep-track" style="animation-duration:${mqDur}s"><span class="ep-tt">${esc(ep.title)}</span><span class="ep-tt ep-tt2" aria-hidden="true">${esc(ep.title)}</span></span></div></div>
        ${pct ? `<div class="ep-progress"><i style="width:${pct}%"></i></div>` : ''}
        <div class="ep-bottom">
          ${ep.artwork ? `<img class="ep-thumb" src="${esc(ep.artwork)}" alt="" loading="lazy" data-art="${esc(ep.title)}" data-fb="ep-thumb-fallback" onerror="this.outerHTML=window.__navaArtFb(this)" />` : `<div class="ep-thumb-fallback">${esc((ep.title || '?').charAt(0))}</div>`}
          <div class="ep-sub">
            <span>${fmtDate(ep.date || ep.downloadedAt || '')}</span>
            <span class="dur">${fmtDurShort(ep.duration)}</span>
            ${h && histPosMs(h) > 5000 && histPosMs(h) < (histDurMs(h) || Infinity) - 15000 ? `<span>· ${esc(t(lang, 'ep.resume'))}</span>` : ''}
            <span class="offline-badge ${isDownloaded(ep.id) ? '' : 'hidden'}">· ✓ ${esc(t(lang, 'ep.offlineBadge'))}</span>
            ${listName === 'downloads' && ep.size ? `<span>· ${fmtBytes(ep.size)}</span>` : ''}
          </div>
          <div class="ep-actions">
            <button class="icon-btn fav ${fav ? 'active' : ''}" data-action="toggle-fav" data-id="${ep.id}" data-fav-id="${ep.id}" data-list="${listName}" data-idx="${idx}" aria-label="${esc(t(lang, 'ep.favorite'))}">
              <svg class="ic ic-heart" aria-hidden="true"><use href="/icons/sprite.svg#heart"/></svg><svg class="ic ic-heart-fill" aria-hidden="true"><use href="/icons/sprite.svg#heart-filled"/></svg>
            </button>
            <button class="icon-btn stroke-ico" data-action="add-queue" data-id="${ep.id}" data-list="${listName}" data-idx="${idx}" aria-label="${esc(t(lang, 'ep.addToQueue'))}">
              <svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#queue"/></svg>
            </button>
            ${listName === 'downloads'
              ? `<button class="icon-btn danger" data-action="remove-download" data-id="${ep.id}" aria-label="${esc(t(lang, 'ep.removeDownload'))}" title="${esc(t(lang, 'ep.removeDownload'))}">${TRASH_ICON}</button>`
              : `<button class="icon-btn ${isDownloaded(ep.id) ? 'downloaded' : ''}" data-action="download-episode" data-download-id="${ep.id}" data-id="${ep.id}" data-list="${listName}" data-idx="${idx}" aria-label="${esc(downloadBtnTitle(ep.id))}" title="${esc(downloadBtnTitle(ep.id))}">${downloadBtnInner(ep.id)}</button>`}
            <button class="icon-btn ${playing ? 'playing-now' : ''}" data-action="play-episode" data-list="${listName}" data-idx="${idx}" aria-label="${esc(t(lang, 'ep.play'))}">
              <svg class="ic play-ico-play" aria-hidden="true"><use href="/icons/sprite.svg#play"/></svg>
              <svg class="ic play-ico-pause" style="display:${playing ? '' : 'none'}" aria-hidden="true"><use href="/icons/sprite.svg#pause"/></svg>
            </button>
          </div>
        </div>
      </div>`;
  }

  /* ------------------------------ Library --------------------------- */
  // Library topic tables: [key, icon, genres]. Language/Audiobook are matched by podcast id
  // (BBC collections + the FA datasets), everything else by iTunes genre.
  const LIB_CATS = [
    ['all', 'layout-grid', null],
    ['catLanguage', 'languages', ['Education', 'Language']],
    ['catNews', 'newspaper', ['News', 'Politics', 'Government']],
    ['catMusic', 'music', ['Music']],
    ['catComedy', 'smile', ['Comedy']],
    ['catScience', 'cpu', ['Technology', 'Science', 'True Crime']],
    ['catBusiness', 'briefcase', ['Business', 'Investing', 'Marketing', 'Management', 'Entrepreneurship']],
    ['catHealth', 'activity', ['Health & Fitness', 'Fitness', 'Nutrition', 'Mental Health', 'Medicine', 'Health']],
    ['catArt', 'film', ['Arts', 'TV & Film', 'Film & TV', 'Performing Arts', 'Books', 'Literature']],
    ['catSociety', 'users', ['Society & Culture', 'History', 'Culture', 'Philosophy', 'Self-Help', 'Relationships']],
    ['catSports', 'trophy', ['Sports']],
    ['catReligion', 'sun', ['Religion & Spirituality', 'Spirituality', 'Christianity', 'Islam', 'Buddhism', 'Hinduism', 'Judaism']],
    ['catFiction', 'book-open', ['Fiction', 'Drama', 'Comedy Fiction']],
    ['catKids', 'heart', ['Kids & Family', 'Parenting', 'Family']],
    ['catLeisure', 'globe', ['Leisure', 'Games', 'Video Games', 'Hobbies', 'Animation', 'Automotive', 'Aviation', 'Fashion & Beauty', 'Home & Garden']],
    ['catOther', 'tag', []],
  ];
  const BBC_LEARN_IDS = new Set(['id1483779394', 'id1483779415', 'id1483779428', 'id1483779443', 'id1483779397', 'id1483779425', 'id1483779409']);
  const GENRE_FA = { 'Parenting': 'فرزندپروری', 'Family': 'خانواده', 'Fiction': 'داستان', 'Drama': 'نمایش', 'Comedy Fiction': 'داستان کمدی', 'Leisure': 'فراغت', 'Games': 'بازی', 'Video Games': 'بازی ویدیویی', 'Hobbies': 'سرگرمی', 'Animation': 'انیمیشن', 'Automotive': 'خودرو', 'Aviation': 'هوانوردی', 'Fashion & Beauty': 'مد و زیبایی', 'Home & Garden': 'خانه و باغ', 'Language': 'زبان', 'Government': 'دولت', 'Christianity': 'مسیحیت', 'Islam': 'اسلام', 'Buddhism': 'بودایی', 'Hinduism': 'هندو', 'Judaism': 'یهودیت', 'Investing': 'سرمایه‌گذاری', 'Marketing': 'بازاریابی', 'Management': 'مدیریت', 'Entrepreneurship': 'کارآفرینی', 'Fitness': 'تناسب اندام', 'Nutrition': 'تغذیه', 'Mental Health': 'سلامت روان', 'Medicine': 'پزشکی', 'Health': 'سلامت', 'Politics': 'سیاست', 'Books': 'کتاب', 'Literature': 'ادبیات', 'Philosophy': 'فلسفه', 'Self-Help': 'خودسازی', 'Relationships': 'روابط', 'Spirituality': 'معنویت', 'Performing Arts': 'هنرهای نمایشی', 'Film & TV': 'فیلم و سریال' };
  // ============ LibClassifier: smart library categorization ============
  // Classifies each followed podcast into a topic (category) and a subcategory.
  // Language learning is detected per *target* language with multi-signal scoring:
  // podcast name (strong) outweighs author (weak), keywords are recognized in Latin,
  // Arabic/Persian script, Cyrillic and CJK, Unicode script analysis (kana/Hangul/Han/
  // Cyrillic/Arabic-letter inventory) adds evidence, and the medium language is ignored
  // («آموزش اسپانیایی به فارسی» = Spanish, not Persian; author «آکادمی فارسی» cannot
  // override a Spanish podcast name).
  const LibClassifier = (() => {
    // code = i18n suffix (library.lang<code>); kws = keywords in any script
    const LANGS = [
      { code: 'English', kws: ['english', 'esl', 'efl', 'toefl', 'ielts', '6 minute', 'انگلیسی', 'الإنجليزية', 'английский', '英语', '英語', '영어'] },
      { code: 'Spanish', kws: ['spanish', 'español', 'espanol', 'castellano', 'اسپانیایی', 'الإسبانية', 'испанский', '西班牙语', 'スペイン語', '스페인어'] },
      { code: 'French', kws: ['french', 'français', 'francais', 'فرانسوی', 'الفرنسية', 'французский', '法语', 'フランス語', '프랑스어'] },
      { code: 'German', kws: ['german', 'deutsch', 'آلمانی', 'الألمانية', 'немецкий', '德语', 'ドイツ語', '독일어'] },
      { code: 'Italian', kws: ['italian', 'italiano', 'ایتالیایی', 'الإيطالية', 'итальянский', '意大利语', 'イタリア語', '이탈리아어'] },
      { code: 'Portuguese', kws: ['portuguese', 'português', 'portugues', 'پرتغالی', 'البرتغالية', 'португальский', '葡萄牙语', 'ポルトガル語', '포르투갈어'] },
      { code: 'Russian', kws: ['russian', 'русский', 'روسی', 'الروسية', '俄语', 'ロシア語', '러시아어'] },
      { code: 'Arabic', kws: ['arabic', 'العربية', 'عربی', 'арабский', '阿拉伯语', 'アラビア語', '아랍어'] },
      { code: 'Persian', kws: ['persian', 'farsi', 'فارسی', 'پارسی', 'الفارسية', 'персидский', '波斯语', '페르시아어'] },
      { code: 'Japanese', kws: ['japanese', 'nihongo', '日本語', 'ژاپنی', 'اليابانية', 'японский', '日语', '일본어'] },
      { code: 'Korean', kws: ['korean', '한국어', 'کره‌ای', 'الكورية', 'корейский', '韩语', '韓国語'] },
      { code: 'Chinese', kws: ['chinese', 'mandarin', 'cantonese', '中文', '汉语', '漢語', 'چینی', 'الصينية', 'китайский', '中国語', '중국어'] },
      { code: 'Turkish', kws: ['turkish', 'türkçe', 'turkce', 'ترکی', 'التركية', 'турецкий', '土耳其语', 'トルコ語', '튀르키예어'] },
    ];
    const normKw = (kw) => kw.replace(/\u200c/g, '').toLowerCase();
    const normText = (t) => String(t || '').replace(/\u200c/g, '').toLowerCase();
    const tokenize = (t) => t.split(/[\s\-–—·•|/(),.:«»"';:؟?،؛[\]{}<>]+/).filter(Boolean);
    const stripSuf = (t) => { const r = t.replace(/(ها|های|ام|را|رو|شو)$/, ''); return r.length >= 3 ? r : t; };
    const isCJK = (k) => /[\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7a3]/.test(k);
    const isArScript = (k) => /[\u0600-\u06ff]/.test(k);
    const isCyrillic = (k) => /[\u0400-\u04ff]/.test(k);
    function latinHit(text, kw) {
      if (kw.includes(' ')) return text.includes(kw);
      const toks = text.match(/[a-zà-ÿ0-9]+/g) || [];
      return toks.some((t) => t === kw || (t.startsWith(kw) && /^([0-9]|pod|cast|lessons?|class|courses?|daily|radio)/.test(t.slice(kw.length))));
    }
    // Does this language's keyword appear in the (normalized) text? tokens = tokenize(text).
    // Arabic-script hits immediately preceded by «به» are the *medium* language → ignored.
    function langHit(entry, norm, tokens) {
      for (const kw0 of entry.kws) {
        const kw = normKw(kw0);
        if (isCJK(kw) || isCyrillic(kw)) { if (norm.includes(kw)) return true; }
        else if (isArScript(kw)) {
          for (let i = 0; i < tokens.length; i++) {
            if (tokens[i] === kw || stripSuf(tokens[i]) === kw) {
              if (i > 0 && tokens[i - 1] === 'به') continue;
              return true;
            }
          }
        } else if (latinHit(norm, kw)) return true;
      }
      return false;
    }
    function firstIndex(entry, norm) {
      let best = Infinity;
      for (const kw0 of entry.kws) { const i = norm.indexOf(normKw(kw0)); if (i >= 0 && i < best) best = i; }
      return best;
    }
    // Unicode script evidence from the podcast name: [code, weight]
    function scriptSignal(name) {
      if (/[\u3040-\u30ff]/.test(name)) return ['Japanese', 4];
      if (/[\uac00-\ud7a3]/.test(name)) return ['Korean', 4];
      if (/[\u0400-\u04ff]/.test(name)) return ['Russian', 2];
      if (/[\u4e00-\u9fff]/.test(name)) return ['Chinese', 2];
      if (/[\u0600-\u06ff]/.test(name)) {
        if (/[گچپژ]/.test(name)) return ['Persian', 1];
        if (/[ةؤ]/.test(name)) return ['Arabic', 1];
      }
      return [null, 0];
    }
    // Returns { code, strong } or null. Name signals (3) >> author signals (1).
    function detectLanguage(p) {
      const name = String(p.name || ''), author = String(p.author || '');
      const nName = normText(name), nAuthor = normText(author), nDesc = normText(p.desc || '');
      const tName = tokenize(nName), tAuthor = tokenize(nAuthor), tDesc = tokenize(nDesc);
      const scores = {}; const authorOnly = {};
      let firstHit = null;
      for (const e of LANGS) {
        let s = 0;
        if (langHit(e, nName, tName)) {
          s += 3;
          const idx = firstIndex(e, nName);
          if (!firstHit || idx < firstHit.idx) firstHit = { code: e.code, idx };
        }
        if (nDesc && langHit(e, nDesc, tDesc)) s += 2;
        if (langHit(e, nAuthor, tAuthor)) { s += 1; if (!scores[e.code]) authorOnly[e.code] = true; }
        if (s) scores[e.code] = s;
      }
      const [scCode, scVal] = scriptSignal(name);
      if (scCode) scores[scCode] = (scores[scCode] || 0) + scVal;
      if (firstHit && scores[firstHit.code]) scores[firstHit.code] += 1;
      let best = null, bestScore = 0; const tied = [];
      for (const c in scores) {
        if (scores[c] > bestScore) { bestScore = scores[c]; best = c; tied.length = 0; tied.push(c); }
        else if (scores[c] === bestScore && bestScore > 0) tied.push(c);
      }
      if (!best) return null;
      if (tied.length > 1) {
        if (firstHit && tied.includes(firstHit.code)) best = firstHit.code;
        else return null; // genuinely ambiguous → Other languages
      }
      if (bestScore >= 3) return { code: best, strong: true, score: bestScore };
      if (bestScore >= 2) return { code: best, strong: false, score: bestScore };
      if (authorOnly[best] && bestScore === 1) return { code: best, strong: false, score: bestScore };
      return null;
    }
    const normGenres = (p) => {
      const g = p.genres || p.genre || [];
      return (Array.isArray(g) ? g : [g]).map((x) => String(x).trim()).filter(Boolean);
    };
    function categoryOf(p) {
      const id = String(p.id || '');
      if (BBC_LEARN_IDS.has(id)) return 'catLanguage';
      const genres = normGenres(p);
      const lang = detectLanguage(p);
      const isFA = id.startsWith('fa:') || id.startsWith('sh:');
      if (isFA) return lang && lang.code !== 'Persian' && lang.score >= 2 ? 'catLanguage' : 'catOther';
      if (lang && lang.score >= 2 && (genres.includes('Education') || genres.includes('Language') || !genres.length)) return 'catLanguage';
      for (const [key, , list] of LIB_CATS) {
        if (!list || !list.length) continue;
        if (genres.some((g) => list.includes(g))) return key;
      }
      if (lang && lang.strong) return 'catLanguage';
      return 'catOther';
    }
    function subOf(p) {
      const cat = categoryOf(p);
      if (cat === 'catOther') return null;
      if (cat === 'catLanguage') {
        if (BBC_LEARN_IDS.has(String(p.id || ''))) return 'English';
        const l = detectLanguage(p);
        return l ? l.code : 'Other';
      }
      const entry = LIB_CATS.find(([k]) => k === cat);
      const genres = normGenres(p);
      return (entry[2] || []).find((gen) => genres.includes(gen)) || null;
    }
    return { detectLanguage, categoryOf, subOf };
  })();
  function libCategoryOf(p) { return LibClassifier.categoryOf(p); }
  function libSubOf(p) { return LibClassifier.subOf(p); }
  function libSubLabel(cat, sub) {
    if (cat === 'catLanguage') return t(lang, `library.lang${sub}`);
    const g = GENRES.find((x) => x.en === sub);
    if (g) return g[lang];
    return lang === 'fa' ? (GENRE_FA[sub] || sub) : sub;
  }
  let libCatFilter = 'all';
  let libSubFilter = 'all';

  async function renderLibrary(skipRefresh = false) {
    view.classList.add('flat');
    if (!state.follows.length) {
      view.innerHTML = emptyState('library', t(lang, 'library.empty'), t(lang, 'library.emptyHint'));
      return;
    }
    const counts = {};
    for (const f of state.follows) { const c = libCategoryOf(f); counts[c] = (counts[c] || 0) + 1; }
    const activeCats = LIB_CATS.filter(([key]) => key === 'all' ? true : counts[key] > 0);
    if (!activeCats.some(([key]) => key === libCatFilter)) libCatFilter = 'all';
    const chips = activeCats.map(([key, icon]) => {
      const n = key === 'all' ? state.follows.length : counts[key];
      const label = key === 'all' ? t(lang, 'library.catAll') : t(lang, `library.${key}`);
      return `<button class="chip${libCatFilter === key ? ' active' : ''}" data-action="lib-cat" data-cat="${key}">${libIcon(icon)}<span>${esc(label)}</span><span class="chip-count">${fmtNum(n)}</span></button>`;
    }).join('');
    const subCounts = (items) => {
      const m = {};
      for (const f of items) { const s = libSubOf(f); if (s) m[s] = (m[s] || 0) + 1; }
      return m;
    };
    const showedSubs = (catKey, items) => {
      const sc = subCounts(items);
      const keys = Object.keys(sc);
      if (!keys.length) return null;
      return catKey === 'catLanguage' || keys.length > 1 ? sc : null;
    };
    let body = '';
    if (libCatFilter !== 'all') {
      const catItems = state.follows.filter((f) => libCategoryOf(f) === libCatFilter);
      const sc = showedSubs(libCatFilter, catItems);
      if (!sc || (libSubFilter !== 'all' && !sc[libSubFilter])) libSubFilter = 'all';
      const shown = libSubFilter === 'all' ? catItems : catItems.filter((f) => libSubOf(f) === libSubFilter);
      let subChips = '';
      if (sc) {
        subChips = `<div class="lib-cats lib-subs">${['all', ...Object.keys(sc)].map((sub) => {
          const lbl = sub === 'all' ? t(lang, 'library.subAll') : libSubLabel(libCatFilter, sub);
          const n = sub === 'all' ? catItems.length : sc[sub];
          return `<button class="chip${libSubFilter === sub ? ' active' : ''}" data-action="lib-sub" data-sub="${esc(sub)}"><span>${esc(lbl)}</span><span class="chip-count">${fmtNum(n)}</span></button>`;
        }).join('')}</div>`;
      }
      body = `${subChips}<div class="section-list">${shown.map(libCard).join('')}</div>`;
    } else {
      for (const [key] of activeCats) {
        if (key === 'all') continue;
        const items = state.follows.filter((f) => libCategoryOf(f) === key);
        if (!items.length) continue;
        const [, icon] = LIB_CATS.find(([k]) => k === key);
        body += `<div class="lib-sec-head">${libIcon(icon)}<span>${esc(t(lang, `library.${key}`))}</span><span class="lib-sec-count">${fmtNum(items.length)}</span></div>`;
        const sc = showedSubs(key, items);
        if (sc) {
          for (const sub of Object.keys(sc)) {
            const subItems = items.filter((f) => libSubOf(f) === sub);
            body += `<button class="lib-sub-head" data-action="lib-cat" data-cat="${key}" data-sub="${esc(sub)}"><span>${esc(libSubLabel(key, sub))}</span><span class="lib-sec-count">${fmtNum(sc[sub])}</span></button><div class="section-list">${subItems.map(libCard).join('')}</div>`;
          }
          const rest = items.filter((f) => !libSubOf(f));
          if (rest.length) body += `<div class="section-list">${rest.map(libCard).join('')}</div>`;
        } else {
          body += `<div class="section-list">${items.map(libCard).join('')}</div>`;
        }
      }
    }
    view.innerHTML = `
      <div class="section-head"><h2>${esc(t(lang, 'library.title'))}</h2><span class="hint">${fmtNum(state.follows.length)}</span></div>
      <div class="lib-cats" role="tablist" aria-label="${esc(t(lang, 'library.title'))}">${chips}</div>
      <div id="libBody">${body}</div>
    `;
    if (skipRefresh) return;
    // refresh in background
    const refreshed = await Promise.all(state.follows.map(async (f) => {
      try { const d = await api(podcastEndpoint(f.id)); return { ...f, name: d.podcast.name, author: d.podcast.author, artwork: d.podcast.artwork, episodeCount: d.podcast.episodeCount, latest: d.episodes?.[0]?.title || '', genres: d.podcast.genres || f.genres || [], desc: (d.podcast.description || f.desc || '').slice(0, 400) }; }
      catch (e) { return f; }
    }));
    state.follows = refreshed;
    saveJSON('nava:follows', state.follows);
    if ($('#libBody')) renderLibrary(true);
  }

  function libSkeleton(f) {
    return `<div class="lib-card" style="opacity:.7">
      <div class="art-fallback" style="width:74px;height:74px;border-radius:12px;display:flex;align-items:center;justify-content:center;color:var(--text-3);font-size:26px;font-weight:800">${esc((f.name || '?').charAt(0))}</div>
      <div class="lib-main"><div class="name">${esc(f.name)}</div><div class="sub">${esc(f.author || '')}</div></div></div>`;
  }
  function libIcon(name) { return `<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#${name}"/></svg>`; }
  function libCard(p) {
    return `
      <button class="lib-card" data-action="open-podcast" data-id="${p.id}">
        ${p.artwork ? `<img src="${esc(p.artwork)}" alt="" loading="lazy" data-art="${esc(p.name)}" data-fb="art-fallback" onerror="this.outerHTML=window.__navaArtFb(this)" />` : `<div class="art-fallback">${esc((p.name || '?').charAt(0))}</div>`}
        <div class="lib-main">
          <div class="name">${esc(p.name)}</div>
          <div class="sub">${esc(p.author || '')}${p.episodeCount ? ' · ' + fmtNum(p.episodeCount) + ' ' + esc(t(lang, 'library.episodesUnit')) : ''}</div>
          ${p.latest ? `<div class="latest">${esc(t(lang, 'library.latestEpisode'))}: ${esc(p.latest)}</div>` : ''}
        </div>
      </button>`;
  }

  async function toggleFollow(id) {
    if (isFollowing(id)) {
      state.follows = state.follows.filter((f) => f.id !== id);
      saveJSON('nava:follows', state.follows);
      toast(t(lang, 'toast.unfollowed'));
    } else {
      try {
        let d;
        if (state.podcast && state.podcast.meta && String(state.podcast.meta.id) === String(id)) d = { podcast: state.podcast.meta, episodes: state.podcast.episodes };
        else d = await api(podcastEndpoint(id));
        state.follows.unshift({ id: d.podcast.id, name: d.podcast.name, author: d.podcast.author, artwork: d.podcast.artwork, episodeCount: d.podcast.episodeCount, latest: d.episodes?.[0]?.title || '', genres: d.podcast.genres || [], desc: (d.podcast.description || '').slice(0, 400) });
        saveJSON('nava:follows', state.follows);
      } catch (e) {}
      toast(t(lang, 'toast.followed'));
    }
    // update current view button if on podcast page
    const btn = $(`[data-action="follow"][data-id="${id}"]`);
    if (btn) {
      const following = isFollowing(id);
      btn.classList.toggle('active', following);
      btn.textContent = following ? '✓ ' + t(lang, 'podcast.following') : t(lang, 'podcast.follow');
    }
  }

  /* ----------------------------- Favorites -------------------------- */
  function renderFavorites() {
    view.classList.add('flat');
    if (!state.favs.length) {
      view.innerHTML = emptyState('heart', t(lang, 'favs.empty'), t(lang, 'favs.emptyHint'));
      return;
    }
    view.innerHTML = `
      <div class="section-head"><h2>${esc(t(lang, 'favs.title'))}</h2><span class="hint">${fmtNum(state.favs.length)}</span></div>
      <div class="ep-list">${state.favs.map((ep, i) => epRow(ep, i, 'favs')).join('')}</div>
    `;
    refreshNowPlayingRows();
  }

  /* ------------------------------ History --------------------------- */
  function renderHistory() {
    view.classList.add('flat');
    if (!state.history.length) {
      view.innerHTML = emptyState('history', t(lang, 'history.empty'), t(lang, 'history.emptyHint'));
      return;
    }
    view.innerHTML = `
      <div class="section-head">
        <h2>${esc(t(lang, 'history.title'))}</h2><span class="hint">${fmtNum(state.history.length)}</span>
        <button class="link-btn" data-action="clear-history" style="margin-inline-start:auto">${esc(t(lang, 'history.clear'))}</button>
      </div>
      <div class="ep-list">${state.history.map((ep, i) => {
        const pct = ep.duration ? Math.min(100, Math.round((ep.position / ep.duration) * 100)) : 0;
        const done = ep.duration && ep.position >= ep.duration - 15;
        return `
        <div class="ep-row ${state.current && state.current.id === ep.id ? 'playing' : ''}" data-ep-id="${ep.id}">
          <div class="ep-title md-${titleTextDir(ep.title)}">${esc(ep.title)}</div>
          <div class="ep-progress"><i style="width:${pct}%"></i></div>
          <div class="ep-bottom">
            ${ep.artwork ? `<img class="ep-thumb" src="${esc(ep.artwork)}" alt="" loading="lazy" data-art="${esc(ep.title)}" data-fb="ep-thumb-fallback" onerror="this.outerHTML=window.__navaArtFb(this)" />` : `<div class="ep-thumb-fallback">${esc((ep.title || '?').charAt(0))}</div>`}
            <div class="ep-sub">
              <span>${esc(ep.podcastName || '')}</span>
              <span>${fmtDate(ep.playedAt)}</span>
              <span class="dur">${done ? esc(t(lang, 'history.finished')) : esc(t(lang, 'history.remaining')) + ': ' + fmtClock(Math.max(0, ((ep.duration || 0) - (ep.position || 0)) / 1000))}</span>
            </div>
            <div class="ep-actions">
            <button class="icon-btn ${isDownloaded(ep.id) ? 'downloaded' : ''}" data-action="download-episode" data-download-id="${ep.id}" data-id="${ep.id}" data-list="history" data-idx="${i}" aria-label="${esc(downloadBtnTitle(ep.id))}" title="${esc(downloadBtnTitle(ep.id))}">${downloadBtnInner(ep.id)}</button>
            <button class="icon-btn ${state.current && state.current.id === ep.id && state.isPlaying ? 'playing-now' : ''}" data-action="play-episode" data-list="history" data-idx="${i}" aria-label="${esc(t(lang, 'ep.resume'))}">
              <svg class="ic play-ico-play" aria-hidden="true"><use href="/icons/sprite.svg#play"/></svg>
              <svg class="ic play-ico-pause" style="display:none" aria-hidden="true"><use href="/icons/sprite.svg#pause"/></svg>
            </button>
            </div>
          </div>
        </div>`;
      }).join('')}</div>
    `;
    refreshNowPlayingRows();
  }

  /* ----------------------------- Downloads -------------------------- */
  /* ---- Media cache: images + streamed audio are fetched once, then served
     from storage. Native app: disk cache via the ShenavaNative bridge.
     Web/PWA: Cache Storage 'nava-media-v1' (images, via the service worker).
     Explicit offline downloads (IndexedDB) are separate and never touched. ---- */
  function hasNativeBridge() {
    return !!(window.ShenavaNative && window.ShenavaNative.cacheSizesJson);
  }
  function cacheCardHtml() {
    const native = hasNativeBridge();
    return `<div class="cache-card">
      <div class="cache-head"><h3>${esc(t(lang, 'cache.title'))}</h3><button class="btn cache-clear-all" data-action="clear-cache-all">${esc(t(lang, 'cache.clearAll'))}</button></div>
      <p class="cache-hint">${esc(t(lang, 'cache.hint'))}</p>
      <div class="cache-row">
        <span class="cache-label">${esc(t(lang, 'cache.images'))}</span>
        <span class="cache-size" id="cacheSizeImages">…</span>
        <button class="btn cache-clear-btn" data-action="clear-cache-images">${esc(t(lang, 'cache.clear'))}</button>
      </div>
      ${native ? `<div class="cache-row">
        <span class="cache-label">${esc(t(lang, 'cache.audio'))}</span>
        <span class="cache-size" id="cacheSizeAudio">…</span>
        <button class="btn cache-clear-btn" data-action="clear-cache-audio">${esc(t(lang, 'cache.clear'))}</button>
      </div>` : ''}
    </div>`;
  }
  async function mediaCacheSizes() {
    const sizes = { images: 0, audio: 0 };
    try {
      if (hasNativeBridge()) {
        const d = JSON.parse(window.ShenavaNative.cacheSizesJson());
        sizes.images = d.images || 0;
        sizes.audio = d.audio || 0;
      } else if ('caches' in window && (await caches.keys()).includes('nava-media-v1')) {
        const c = await caches.open('nava-media-v1');
        const keys = await c.keys();
        let total = 0;
        for (const req of keys) {
          try { const res = await c.match(req); if (res) total += (await res.clone().blob()).size; } catch (e) {}
        }
        sizes.images = total;
      }
    } catch (e) {}
    return sizes;
  }
  async function refreshCacheStats() {
    const sz = await mediaCacheSizes();
    const ei = $('#cacheSizeImages'); if (ei) ei.textContent = fmtBytes(sz.images);
    const ea = $('#cacheSizeAudio'); if (ea) ea.textContent = fmtBytes(sz.audio);
  }
  async function clearMediaCache(kind) {
    try {
      if (hasNativeBridge()) {
        window.ShenavaNative.clearCache(kind);
      } else if ((kind === 'images' || kind === 'all') && 'caches' in window) {
        await caches.delete('nava-media-v1');
      }
    } catch (e) {}
    toast(t(lang, 'cache.cleared'));
    refreshCacheStats();
  }

  function renderDownloads() {
    view.classList.add('flat');
    if (!state.downloads.length) {
      view.innerHTML = `<div class="state"><div class="big"><svg class="ic empty-ic" aria-hidden="true"><use href="/icons/sprite.svg#download"/></svg></div><h3>${esc(t(lang, 'downloads.empty'))}</h3><p>${esc(t(lang, 'downloads.emptyHint'))}</p><button class="btn primary" data-action="go-search">${esc(t(lang, 'downloads.browseBtn'))}</button></div>` + cacheCardHtml();
      refreshCacheStats();
      return;
    }
    const totalSize = state.downloads.reduce((s, e) => s + (e.size || 0), 0);
    view.innerHTML = `
      <div class="section-head"><h2>${esc(t(lang, 'downloads.title'))}</h2></div>
      <div class="dl-stats">
        <div class="dl-stat"><b>${fmtNum(state.downloads.length)}</b><span>${esc(t(lang, 'downloads.countLabel'))}</span></div>
        <div class="dl-stat"><b>${fmtBytes(totalSize)}</b><span>${esc(t(lang, 'downloads.totalSize'))}</span></div>
        <div class="dl-stat"><b>✓ ${esc(t(lang, 'ep.offlineBadge'))}</b><span>${esc(t(lang, 'downloads.storageLabel'))}</span></div>
      </div>
      ${cacheCardHtml()}
      <div class="ep-list">${state.downloads.map((ep, i) => epRow(ep, i, 'downloads')).join('')}</div>
    `;
    refreshCacheStats();
    refreshNowPlayingRows();
  }

  /* ------------------------------ Queue ----------------------------- */
  function renderQueue() {
    const panel = $('#queuePanel');
    const overlay = $('#queueOverlay');
    panel.classList.toggle('hidden', !state.queueOpen);
    overlay.classList.toggle('hidden', !state.queueOpen);
    if (!state.queueOpen) return;
    const list = $('#queueList');
    const curIdx = state.current ? state.queue.findIndex((e) => e.id === state.current.id) : -1;
    if (!state.queue.length) {
      list.innerHTML = `<div class="q-empty"><div class="big"><svg class="ic empty-ic" aria-hidden="true"><use href="/icons/sprite.svg#queue"/></svg></div><h3>${esc(t(lang, 'player.emptyQueue'))}</h3><p>${esc(t(lang, 'player.emptyQueueHint'))}</p></div>`;
      return;
    }
    list.innerHTML = `<div style="color:var(--text-3);font-size:11.5px;font-weight:700;padding:4px 8px 8px;text-transform:uppercase;letter-spacing:.5px">${esc(t(lang, 'player.upNext'))}</div>` +
      state.queue.map((ep, i) => {
        const isCur = i === curIdx;
        return `
        <div class="q-row ${isCur ? 'current' : ''}">
          ${ep.artwork ? `<img src="${esc(ep.artwork)}" alt="" loading="lazy" data-art="${esc(ep.title)}" data-fb="art-fallback" onerror="this.outerHTML=window.__navaArtFb(this)" />` : `<div class="art-fallback" style="width:46px;height:46px;border-radius:9px;font-size:16px">${esc((ep.title || '?').charAt(0))}</div>`}
          <div class="q-main">
            <div class="q-title">${esc(ep.title)}</div>
            <div class="q-sub">${esc(ep.podcastName || '')} · ${fmtDurShort(ep.duration)}</div>
          </div>
          ${isCur ? `<span class="tag" style="font-size:10.5px;padding:3px 8px">▶</span>` : ''}
          ${!isCur ? `<button class="icon-btn" data-action="remove-queue" data-idx="${i}" aria-label="${esc(t(lang, 'a11y.close'))}"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#close"/></svg></button>` : ''}
        </div>`;
      }).join('');
  }

  function addToQueue(ep) {
    if (!ep || !ep.url) return;
    if (state.queue.some((e) => e.id === ep.id)) return;
    state.queue.push({ ...ep });
    saveJSON('nava:queue', state.queue);
    toast(t(lang, 'player.addedToQueue'));
  }

  /* ------------------------------ Menus ----------------------------- */
  function closeMenus() {
    state.menuOpen = null;
    $$('.popover').forEach((p) => p.classList.add('hidden'));
  }
  function toggleMenu(name) {
    if (state.menuOpen === name) { closeMenus(); return; }
    closeMenus();
    state.menuOpen = name;
    renderMenus();
    const panel = $(`[data-menu-panel="${name}"]`);
    panel.classList.remove('hidden');
  }
  function renderMenus() {
    const speeds = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];
    $('#speedMenu').innerHTML = `
      <div class="menu-title">${esc(t(lang, 'player.speed'))}</div>
      ${speeds.map((s) => `<button data-action="set-speed" data-speed="${s}" class="${state.settings.speed === s ? 'active' : ''}"><span>${s}×</span>${state.settings.speed === s ? '<span>✓</span>' : '<span></span>'}</button>`).join('')}
    `;
    const opts = [5, 10, 15, 30, 45, 60];
    $('#sleepMenu').innerHTML = `
      <div class="menu-title">${esc(t(lang, 'player.sleep'))}</div>
      ${opts.map((m) => `<button data-action="set-sleep" data-min="${m}" class="${state.sleep.type === 'min' && state.sleep.endsAt - Date.now() <= m * 60000 && state.sleep.endsAt - Date.now() > (m - 1) * 60000 ? 'active' : ''}"><span>${fmtNum(m)} ${esc(t(lang, 'player.min'))}</span></button>`).join('')}
      <div class="sep"></div>
      <button data-action="set-sleep-eoe" class="${state.sleep.type === 'eoe' ? 'active' : ''}"><span>${esc(t(lang, 'player.endOfEpisode'))}</span></button>
      <button data-action="set-sleep-off" class="${state.sleep.type === 'off' ? 'active' : ''}"><span>${esc(t(lang, 'player.sleepOff'))}</span></button>
    `;
    $$('.speed-label').forEach((el) => { el.textContent = `${state.settings.speed}×`; });
  }

  /* --------------------------- Static states ------------------------ */
  function emptyState(icon, title, hint, retry, retryParam) {
    return `<div class="state">
      <div class="big"><svg class="ic empty-ic" aria-hidden="true"><use href="/icons/sprite.svg#${icon}"/></svg></div>
      <h3>${esc(title)}</h3>
      ${hint ? `<p>${esc(hint)}</p>` : ''}
      ${retry ? `<button class="btn" data-action="retry">${esc(t(lang, 'home.retry'))}</button>` : ''}
    </div>`;
  }
  function skeletonRows(n) {
    return Array.from({ length: n }).map(() => `<div class="rank-row" style="pointer-events:none"><div class="rank-num">&nbsp;</div><div class="art-fallback-sm" style="background:linear-gradient(90deg,#1b1e27 25%,#232836 50%,#1b1e27 75%);background-size:200% 100%;animation:shimmer 1.3s infinite"></div><div class="rank-meta"><div class="name" style="background:linear-gradient(90deg,#1b1e27 25%,#232836 50%,#1b1e27 75%);background-size:200% 100%;animation:shimmer 1.3s infinite;height:12px;border-radius:6px"></div><div class="sub" style="background:linear-gradient(90deg,#1b1e27 25%,#232836 50%,#1b1e27 75%);background-size:200% 100%;animation:shimmer 1.3s infinite;height:10px;border-radius:5px;margin-top:8px;width:60%"></div></div></div>`).join('');
  }

  /* ------------------------------ i18n ------------------------------ */
  function applyI18n() {
    document.documentElement.lang = lang;
    document.documentElement.dir = lang === 'fa' ? 'rtl' : 'ltr';
    $$('[data-i18n]').forEach((el) => { el.textContent = t(lang, el.dataset.i18n); });
    $$('.lang-btn').forEach((b) => b.classList.toggle('active', b.dataset.lang === lang));
    applyTheme(document.documentElement.dataset.theme || 'dark', false);
  }
  function setLang(l) {
    if (!I18N[l]) return;
    lang = l;
    localStorage.setItem('nava:lang', l);
    applyI18n();
    render();
  }

  /* --------------------------- Recents ------------------------------ */
  function pushRecent(term) {
    if (!term) return;
    state.recents = [term, ...state.recents.filter((r) => r !== term)].slice(0, 6);
    saveJSON('nava:recents', state.recents);
  }


  /* --------------------------- Learning (Phase 1+3) --------------------------- */
  const b64url = (s) => btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');

  function getLangPair() {
    if (!state.langpair || !state.langpair.target || !state.langpair.native || state.langpair.target === state.langpair.native) {
      const target = lang === 'fa' ? 'en' : 'fa';
      state.langpair = { target, native: target === 'en' ? 'fa' : 'en' };
    }
    return state.langpair;
  }
  function saveLangPair() { saveJSON('nava:langpair', state.langpair); }

  const seekSteps = Object.assign({ fwd: 30, back: 10 }, loadJSON('nava:seeksteps', null) || {});
  seekSteps.fwd = Math.max(5, Math.min(300, Number(seekSteps.fwd) || 30));
  seekSteps.back = Math.max(5, Math.min(300, Number(seekSteps.back) || 10));
  function seekStepFor(btn) { return Number((btn && btn.dataset.delta) || 0) < 0 ? seekSteps.back : seekSteps.fwd; }
  function saveSeekSteps() { saveJSON('nava:seeksteps', seekSteps); }
  function updateSeekBadges() {
    $$('[data-action="seek-relative"]').forEach((b) => {
      let badge = b.querySelector('.seek-step-badge');
      if (!badge) { badge = document.createElement('span'); badge.className = 'seek-step-badge'; b.appendChild(badge); }
      const def = Number(b.dataset.delta) < 0 ? 10 : 30;
      const cur = seekStepFor(b);
      badge.textContent = fmtNum(cur);
      badge.classList.toggle('hidden', cur === def);
    });
  }
  let seekGesture = null;
  let suppressSeekClick = false;
  function showSeekBubble(btn, val, dx) {
    const b = document.getElementById('seekStepBubble');
    if (!b || !btn) return;
    const num = b.querySelector('.ssb-num');
    if (num) num.textContent = fmtNum(Math.max(5, Math.min(300, Math.round(Number(val) || 0) || 5)));
    const r = btn.getBoundingClientRect();
    b.style.left = Math.max(40, Math.min(window.innerWidth - 40, r.left + r.width / 2)) + 'px';
    b.style.top = (r.top - 12) + 'px';
    b.classList.remove('hidden');
    const l = b.querySelector('.ssb-left'), rr = b.querySelector('.ssb-right');
    if (l) l.style.opacity = dx !== undefined && dx < -6 ? '1' : '0.35';
    if (rr) rr.style.opacity = dx !== undefined && dx > 6 ? '1' : '0.35';
  }
  document.addEventListener('pointerdown', (e) => {
    const btn = e.target && e.target.closest ? e.target.closest('[data-action="seek-relative"]') : null;
    if (!btn) return;
    const dirKey = Number(btn.dataset.delta) < 0 ? 'back' : 'fwd';
    seekGesture = { btn, dirKey, startX: e.clientX, startStep: seekSteps[dirKey], long: false,
      timer: setTimeout(() => {
        if (!seekGesture) return;
        seekGesture.long = true;
        try { if (navigator.vibrate) navigator.vibrate(15); } catch (err) {}
        showSeekBubble(btn, seekSteps[dirKey]);
      }, 380) };
  }, { passive: true });
  document.addEventListener('pointermove', (e) => {
    if (!seekGesture || !seekGesture.long) return;
    const dx = e.clientX - seekGesture.startX;
    let v = seekGesture.startStep + Math.round(dx / 4) * 5;
    v = Math.max(5, Math.min(300, v));
    seekSteps[seekGesture.dirKey] = v;
    showSeekBubble(seekGesture.btn, v, dx);
  }, { passive: true });
  function endSeekGesture() {
    if (!seekGesture) return;
    clearTimeout(seekGesture.timer);
    const wasLong = seekGesture.long;
    seekGesture = null;
    if (wasLong) {
      suppressSeekClick = true;
      setTimeout(() => { suppressSeekClick = false; }, 700);
      saveSeekSteps();
      updateSeekBadges();
      const b = document.getElementById('seekStepBubble');
      if (b) { b.classList.add('ssb-out'); setTimeout(() => { b.classList.add('hidden'); b.classList.remove('ssb-out'); }, 180); }
    }
  }
  document.addEventListener('pointerup', endSeekGesture);
  document.addEventListener('pointercancel', endSeekGesture);
  document.addEventListener('click', (e) => {
    if (!suppressSeekClick) return;
    const btn = e.target && e.target.closest ? e.target.closest('[data-action="seek-relative"]') : null;
    if (btn) { e.preventDefault(); e.stopPropagation(); }
  }, true);
  updateSeekBadges();


  const LEARN_COLLECTIONS = [
    { pid: 'feed:' + b64url('https://podcasts.files.bbci.co.uk/p02pc9tn.rss'), name: 'BBC 6 Minute English', lang: 'en', level: 'B1', color: '#e2231a', desc: { fa: 'انگلیسی کوتاه و ساده — مناسب شروع یادگیری', en: 'Short, simple English — great for starters' } },
    { pid: 'feed:' + b64url('https://feeds.megaphone.fm/allearsenglish'), name: 'All Ears English', lang: 'en', level: 'B1', color: '#f59e0b', desc: { fa: 'انگلیسی روزمره آمریکایی با تمرکز بر مکالمه', en: 'Everyday American English conversation' } },
    { pid: 'feed:' + b64url('https://americanenglishpodcast.com/feed/'), name: 'American English Podcast', lang: 'en', level: 'A2', color: '#0ea5e9', desc: { fa: 'آموزش قدم‌به‌قدم انگلیسی آمریکایی، آهسته و واضح', en: 'Step-by-step American English, slow and clear' } },
    { pid: 'feed:' + b64url('https://feeds.acast.com/public/shows/62b0ada25c7ea10012f541cb'), name: 'Teacher Luke', lang: 'en', level: 'B2', color: '#8b5cf6', desc: { fa: 'انگلیسی پیشرفته با شوخی و فرهنگ بریتانیا', en: 'Advanced English with British humor & culture' } },
    { pid: 'fa:c42a638dd3', name: 'آی‌قصه', lang: 'fa', level: 'A2', color: '#10b981', desc: { fa: 'قصه‌های ساده و روان — شروع خوب فارسی', en: 'Simple fluent stories — a great Persian start' } },
    { pid: 'fa:58664d9e8a', name: 'بارون', lang: 'fa', level: 'B1', color: '#ec4899', desc: { fa: 'روایت داستانی فارسی خوش‌خوان', en: 'Enjoyable Persian storytelling' } },
    { pid: 'fa:9b8db88cf6', name: 'راوی گنبد کبود', lang: 'fa', level: 'B1', color: '#6366f1', desc: { fa: 'داستان و روایت فارسی', en: 'Persian stories and narration' } },
    { pid: 'fa:e172f119e1', name: 'چشم‌انداز بامدادی', lang: 'fa', level: 'B2', color: '#f97316', desc: { fa: 'مرور اخبار صبحگاهی — فارسی رسمی و روان', en: 'Morning news review — formal fluent Persian' } },
    { pid: 'feed:' + b64url('https://slowgerman.com/feed/podcast/'), name: 'Slow German', lang: 'de', level: 'B1', color: '#ca8a04', desc: { fa: 'آلمانی آرام و واضح درباره فرهنگ و زندگی روزمره', en: 'Slow, clear German about culture and daily life' } },
    { pid: 'feed:' + b64url('https://proxyfeed.svmaudio.com/feeds/easygerman/feed.xml'), name: 'Easy German', lang: 'de', level: 'A2', color: '#78716c', desc: { fa: 'مکالمه واقعی خیابانی آلمانی با خود مردم آلمان', en: 'Real street conversations with people in Germany' } },
    { pid: 'feed:' + b64url('https://podcast.innerfrench.com/feed.xml'), name: 'InnerFrench', lang: 'fr', level: 'A2', color: '#3b82f6', desc: { fa: 'فرانسوی آرام و ساخت‌یافته، مناسب شروع', en: 'Calm structured French, great for starters' } },
    { pid: 'feed:' + b64url('https://francaisauthentique.libsyn.com/rss'), name: 'Français Authentique', lang: 'fr', level: 'B1', color: '#818cf8', desc: { fa: 'فرانسوی طبیعی و روزمره، پر از انگیزه', en: 'Natural everyday French, full of motivation' } },
    { pid: 'feed:' + b64url('https://www.hoyhablamos.com/feed/podcast/'), name: 'Hoy Hablamos', lang: 'es', level: 'B1', color: '#f97316', desc: { fa: 'پادکست روزانه اسپانیایی با موضوعات متنوع', en: 'Daily Spanish podcast on varied topics' } },
    { pid: 'feed:' + b64url('https://feeds.fireside.fm/easyspanish/rss'), name: 'Easy Spanish', lang: 'es', level: 'A2', color: '#ef4444', desc: { fa: 'اسپانیایی واقعی خیابانی مکزیک و اسپانیا', en: 'Real street Spanish from Mexico and Spain' } },
    { pid: 'feed:' + b64url('https://rss.buzzsprout.com/2413795.rss'), name: 'Podcast Italiano', lang: 'it', level: 'B1', color: '#22c55e', desc: { fa: 'ایتالیایی متوسط تا پیشرفته با موضوعات جذاب', en: 'Intermediate to advanced Italian, engaging topics' } },
    { pid: 'feed:' + b64url('https://feeds.fireside.fm/easyitalian/rss'), name: 'Easy Italian', lang: 'it', level: 'A2', color: '#16a34a', desc: { fa: 'ایتالیایی خیابانی با مردم ایتالیا', en: 'Street Italian conversations in Italy' } },
    { pid: 'feed:' + b64url('https://www.practiceportuguese.com/feed/podcast/'), name: 'Practice Portuguese', lang: 'pt', level: 'A2', color: '#0d9488', desc: { fa: 'پرتغالی اروپایی با دوره ساخت‌یافته', en: 'European Portuguese structured course' } },
    { pid: 'feed:' + b64url('https://feeds.acast.com/public/shows/640719db1d175d00119320be'), name: 'Coffee Break Portuguese', lang: 'pt', level: 'A2', color: '#14b8a6', desc: { fa: 'شروع آرام و درس‌به‌درس پرتغالی از صفر', en: 'Gentle lesson-by-lesson Portuguese from zero' } },
    { pid: 'feed:' + b64url('https://rss.libsyn.com/shows/75566/destinations/334707.xml'), name: 'Slow Russian', lang: 'ru', level: 'B1', color: '#2563eb', desc: { fa: 'روسی آرام درباره فرهنگ و زندگی روزمره', en: 'Slow Russian about culture and everyday life' } },
    { pid: 'feed:' + b64url('https://feeds.fireside.fm/easyrussian/rss'), name: 'Easy Russian', lang: 'ru', level: 'A2', color: '#1d4ed8', desc: { fa: 'روسی واقعی خیابانی مسکو', en: 'Real street Russian from Moscow' } },
    { pid: 'feed:' + b64url('http://nihongoconteppei.com/feed/podcast'), name: 'Nihongo con Teppei', lang: 'ja', level: 'A2', color: '#f43f5e', desc: { fa: 'ژاپنی مبتدی با تپی — ساده، صمیمی و پرتکرار', en: 'Beginner Japanese with Teppei — simple and friendly' } },
    { pid: 'feed:' + b64url('https://anchor.fm/s/6cbdbe8/podcast/rss'), name: 'Slow Japanese Podcast', lang: 'ja', level: 'B1', color: '#be185d', desc: { fa: 'ژاپنی آرامِ تمام‌ژاپنی برای تقویت شنیدار', en: 'All-Japanese slow listening practice' } },
    { pid: 'feed:' + b64url('https://rss.libsyn.com/shows/18454/destinations/12619.xml'), name: 'Talk To Me In Korean', lang: 'ko', level: 'A2', color: '#0891b2', desc: { fa: 'دوره معروف کره‌ای از صفر تا متوسط', en: 'The famous Korean course from zero to intermediate' } },
    { pid: 'feed:' + b64url('https://anchor.fm/s/db958680/podcast/rss'), name: 'Easy Korean with Yeoni', lang: 'ko', level: 'A1', color: '#06b6d4', desc: { fa: 'کره‌ای آسان و شاد برای مبتدیان مطلق', en: 'Easy cheerful Korean for absolute beginners' } },
    { pid: 'feed:' + b64url('https://anchor.fm/s/5669fedc/podcast/rss'), name: 'Slow Chinese with Mei', lang: 'zh', level: 'A2', color: '#dc2626', desc: { fa: 'چینی ماندارین آرام با داستان و خبر، سطح‌بندی‌شده', en: 'Slow Mandarin stories and news, leveled by difficulty' } },
    { pid: 'feed:' + b64url('https://rss.buzzsprout.com/1979812.rss'), name: 'Complete Arabic Audio Course', lang: 'ar', level: 'A1', color: '#059669', desc: { fa: 'دوره صوتی کامل عربی برای مبتدیان مطلق', en: 'Complete Arabic audio course for absolute beginners' } },
    { pid: 'feed:' + b64url('https://feeds.fireside.fm/easyturkish/rss'), name: 'Easy Turkish', lang: 'tr', level: 'B1', color: '#d97706', desc: { fa: 'ترکی روزمره با بحث درباره فرهنگ ترکیه', en: 'Everyday Turkish with Turkish culture chats' } },
    { pid: 'feed:' + b64url('https://feeds.castos.com/r3m45'), name: 'News in Easy Turkish', lang: 'tr', level: 'A2', color: '#b45309', desc: { fa: 'خبرهای ساده و آرام به زبان ترکی', en: 'Slow simple news in Turkish' } },
  ];

  const LANG_ORDER = ['en', 'fa', 'de', 'fr', 'es', 'it', 'pt', 'ru', 'ja', 'ko', 'zh', 'ar', 'tr'];
  const LANG_LABELS = { en: 'English', fa: 'فارسی', de: 'Deutsch', fr: 'Français', es: 'Español', it: 'Italiano', pt: 'Português', ru: 'Русский', ja: '日本語', ko: '한국어', zh: '中文', ar: 'العربية', tr: 'Türkçe' };

  function statCard(icon, num, label) {
    return `<div class="stat-card"><div class="stat-ico">${icon}</div><div class="stat-num">${num}</div>${label ? `<div class="stat-lbl">${esc(label)}</div>` : ''}</div>`;
  }

  function collectionCard(c) {
    return `<button class="card" data-action="open-podcast" data-id="${esc(c.pid)}">
      <div class="art-wrap"><div class="art-fallback" style="background:${esc(c.color)}">${esc(c.name.charAt(0))}</div><span class="card-play"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#play"/></svg></span></div>
      <div class="name">${esc(c.name)}</div>
      <div class="genre">${esc(c.desc[lang] || c.desc.en)}</div>
      <span class="lang-badge">${esc(LANG_LABELS[c.lang] || c.lang)}</span><span class="level-badge lvl-${esc(c.level)}">${esc(c.level)}</span>
    </button>`;
  }

  /* -------- vocab + SM-2 spaced repetition -------- */
  function saveVocab() { saveJSON('nava:vocab', state.vocab); }

  function saveWordEntry(entry) {
    const pair = getLangPair();
    const w = String(entry.word || '').trim();
    if (!w) return false;
    if (state.vocab.some((v) => v.word.toLowerCase() === w.toLowerCase() && v.from === pair.target)) return false;
    state.vocab.unshift({
      word: w, from: pair.target, to: pair.native,
      phonetic: entry.phonetic || '', audio: entry.audio || '',
      definition: entry.definition || '', translation: entry.translation || '',
      example: entry.example || '', sentence: entry.sentence || '',
      ts: Date.now(), srs: { ease: 2.5, int: 0, reps: 0, due: Date.now() },
    });
    saveVocab();
    return true;
  }

  function deleteVocab(word) {
    state.vocab = state.vocab.filter((v) => v.word !== word);
    saveVocab();
    if (state.view && state.view.name === 'learn') renderLearn();
  }

  function dueWords() {
    const now = Date.now();
    return state.vocab.filter((v) => !v.srs || !v.srs.due || v.srs.due <= now);
  }

  function gradeWord(v, grade) { // SM-2 lite: 1=again, 3=good, 5=easy
    const s = v.srs || (v.srs = { ease: 2.5, int: 0, reps: 0, due: Date.now() });
    const now = Date.now();
    if (grade === 1) {
      s.reps = 0; s.int = 0;
      s.ease = Math.max(1.3, s.ease - 0.2);
      s.due = now + 10 * 60 * 1000;
      return;
    }
    s.reps += 1;
    if (s.reps === 1) s.int = 1;
    else if (s.reps === 2) s.int = 3;
    else s.int = Math.round(s.int * s.ease) || 1;
    if (grade === 5) { s.ease += 0.15; s.int = Math.max(1, Math.round(s.int * 1.3)); }
    if (s.int < 1) s.int = 1;
    s.due = now + s.int * 86400000;
  }

  /* -------- flashcard review session -------- */
  let reviewSession = null;

  const SVG_VOL = '<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#pronounce"/></svg>';
  const SVG_TRASH = '<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#trash"/></svg>';
  const SVG_LOOP = '<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#loop-sentence"/></svg>';

  function startReview() {
    const q = dueWords();
    if (!q.length) { toast(t(lang, 'learn.noWords')); return; }
    reviewSession = { queue: q.slice(), idx: 0, flipped: false, done: false };
    renderLearn();
    const box = $('#reviewBox');
    if (box) setTimeout(() => box.scrollIntoView({ behavior: 'smooth', block: 'center' }), 30);
  }

  function flipReviewCard() {
    if (!reviewSession || reviewSession.done) return;
    reviewSession.flipped = true;
    renderLearn();
  }

  function gradeReviewCard(g) {
    if (!reviewSession || reviewSession.done) return;
    const apply = () => {
      const v = reviewSession.queue[reviewSession.idx];
      if (v) gradeWord(v, Number(g));
      saveVocab();
      state.learnStats.reviews = (state.learnStats.reviews || 0) + 1;
      saveJSON('nava:learnstats', state.learnStats);
      reviewSession.idx += 1;
      reviewSession.flipped = false;
      if (reviewSession.idx >= reviewSession.queue.length) reviewSession.done = true;
      renderLearn();
    };
    const card = $('.flash-card');
    if (card && !window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      card.classList.add('card-exit');
      setTimeout(apply, 190);
    } else {
      apply();
    }
  }

  function reviewHtmlFn() {
    const rs = reviewSession;
    if (!rs) return '';
    if (rs.done) {
      return `<div class="flash-done"><div style="font-size:20px;font-weight:800">${esc(t(lang, 'srs.doneTitle'))}</div><p>${esc(t(lang, 'srs.doneHint'))}</p><button class="primary-btn" data-action="exit-review" style="margin-top:12px">${esc(t(lang, 'srs.back'))}</button></div>`;
    }
    const v = rs.queue[rs.idx];
    if (!v) return '';
    const dir = v.from === 'fa' ? 'rtl' : 'ltr';
    return `<div class="flash-wrap">
      <div class="flash-top"><span class="flash-progress">${esc(t(lang, 'srs.cardOf'))} ${fmtNum(rs.idx + 1)} / ${fmtNum(rs.queue.length)}</span><button class="link-btn" data-action="exit-review">${esc(t(lang, 'srs.exit'))} <svg class="ic btn-ic-sm" aria-hidden="true"><use href="/icons/sprite.svg#close"/></svg></button></div>
      <div class="flash-card ${rs.flipped ? 'flipped' : ''}" ${rs.flipped ? '' : 'data-action="flip-card"'}>
        <div class="flash-inner">
          <div class="flash-face flash-front">
            <div class="flash-word" dir="${dir}">${esc(v.word)}</div>
            ${v.phonetic ? `<div class="flash-phon">${esc(v.phonetic)}</div>` : ''}
            <div class="flash-hint">${esc(t(lang, 'srs.tapCard'))}</div>
          </div>
          <div class="flash-face flash-back">
            <div class="flash-word" dir="${dir}" style="font-size:24px">${esc(v.word)}</div>
            ${v.translation ? `<div class="flash-trans" dir="${v.to === 'fa' ? 'rtl' : 'ltr'}">${esc(v.translation)}</div>` : ''}
            ${v.definition ? `<div class="flash-def" dir="${dir}">${esc(v.definition)}</div>` : ''}
            ${v.example ? `<div class="flash-ex" dir="${dir}">“${esc(v.example)}”</div>` : ''}
            ${v.sentence ? `<div class="flash-ex" dir="${dir}">${esc(v.sentence)}</div>` : ''}
            ${v.audio ? `<button class="pill-btn" data-action="vocab-audio" data-word="${esc(v.word)}">${SVG_VOL} ${esc(t(lang, 'transcript.playPron'))}</button>` : ''}
          </div>
        </div>
      </div>
      ${rs.flipped ? `<div class="grade-row">
        <button class="grade-btn g-again" data-action="grade-card" data-grade="1">${esc(t(lang, 'srs.again'))}</button>
        <button class="grade-btn g-good" data-action="grade-card" data-grade="3">${esc(t(lang, 'srs.good'))}</button>
        <button class="grade-btn g-easy" data-action="grade-card" data-grade="5">${esc(t(lang, 'srs.easy'))}</button>
      </div>` : ''}
    </div>`;
  }

  function vocabListHtml() {
    if (!state.vocab.length) return emptyState('save-word', t(lang, 'learn.noWords'), '');
    const now = Date.now();
    return state.vocab.map((v) => `<div class="vocab-row">
      <div class="vocab-main">
        <span class="vocab-word" dir="${v.from === 'fa' ? 'rtl' : 'ltr'}">${esc(v.word)}</span>
        ${v.phonetic ? `<span class="vocab-phon">${esc(v.phonetic)}</span>` : ''}
        ${v.translation ? `<span class="vocab-trans" dir="${v.to === 'fa' ? 'rtl' : 'ltr'}">${esc(v.translation)}</span>` : ''}
        ${v.definition && !v.translation ? `<span class="vocab-def" dir="${v.from === 'fa' ? 'rtl' : 'ltr'}">${esc(v.definition.slice(0, 90))}</span>` : ''}
      </div>
      ${v.srs && v.srs.due && v.srs.due <= now ? `<span class="due-badge">${esc(t(lang, 'learn.dueBadge'))}</span>` : ''}
      ${v.audio ? `<button class="icon-btn" data-action="vocab-audio" data-word="${esc(v.word)}" aria-label="Pronunciation">${SVG_VOL}</button>` : ''}
      <button class="icon-btn danger" data-action="delete-vocab" data-word="${esc(v.word)}" aria-label="Delete">${SVG_TRASH}</button>
    </div>`).join('');
  }

  /* -------- learn stats -------- */
  function learnDayKey(ts) {
    const d = new Date(ts);
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
  }
  let _learnLastTick = 0, _learnLastSave = 0;
  function learnTick() {
    const now = Date.now();
    if (state.isPlaying && _learnLastTick) {
      const dt = (now - _learnLastTick) / 1000;
      if (dt > 0 && dt < 5) {
        const st = state.learnStats;
        st.listenSec = (st.listenSec || 0) + dt;
        st.days = st.days || {};
        const k = learnDayKey(now);
        st.days[k] = (st.days[k] || 0) + dt;
      }
    }
    _learnLastTick = now;
    if (now - _learnLastSave > 10000) { _learnLastSave = now; saveJSON('nava:learnstats', state.learnStats); }
  }
  function streakDays(st) {
    if (!st || !st.days) return 0;
    let streak = 0;
    const d = new Date();
    if (!st.days[learnDayKey(d.getTime())]) d.setDate(d.getDate() - 1);
    while (st.days[learnDayKey(d.getTime())]) { streak++; d.setDate(d.getDate() - 1); }
    return streak;
  }

  /* -------- Learn view -------- */
  /* -------- Independent learning-resource directories --------
     Each source is a self-contained entry: if one site goes down, only its
     own card is affected — the rest of Learn keeps working. Live features
     (Tatoeba sample sentences) go through the server proxy with per-source
     error handling. */
  const LEARN_RESOURCES = [
    { id: 'awesome', name: 'Awesome Language Learning', url: 'https://github.com/IgnacioLD/awesome-language-learning', kind: 'directory', desc: { fa: 'فهرست گزیده منابع یادگیری زبان: دیکشنری، چت‌بات، فلش‌کارت، دوره، ابزار ترجمه و منابع توسعه‌دهندگان.', en: 'A curated list of language courses, dictionaries, chatbots, flashcards, translation tools and developer resources.' } },
    { id: 'linguacommons', name: 'LinguaCommons', url: 'https://www.linguacommons.com/', kind: 'library', desc: { fa: 'کتابخانه آموزش زبان‌های زنده، باستانی و کمترشناخته‌شده؛ شامل راهنما، تلفظ و فلش‌کارت.', en: 'A free library of living, ancient, endangered and invented languages — guides, pronunciation and flashcards.' } },
    { id: 'mondelibrary', name: 'MondeLibrary', url: 'https://library.mondecast.com', kind: 'directory', desc: { fa: 'دایرکتوری گزیده منابع یادگیری شامل دوره‌ها، پادکست‌ها، فیلم‌ها، ویدئوها و ابزارهای آموزشی، با امتیازدهی کاربران.', en: 'A curated library of learning resources — courses, podcasts, films, videos and tools, ranked by learners.' } },
    { id: 'openculture', name: 'Open Culture', url: 'https://www.openculture.com/', kind: 'courses', desc: { fa: 'دوره‌ها و منابع رایگان یادگیری زبان از دانشگاه‌ها و مؤسسات معتبر جهان.', en: 'Free language courses and resources curated from top universities and institutions worldwide.' } },
    { id: 'fsi', name: 'FSI Language Courses', url: 'https://www.fsi-language-courses.org/', kind: 'courses', desc: { fa: 'دوره‌های زبان برای بیش از ۷۰ زبان با فایل‌های آموزشی و صوتی (مؤسسه خدمات خارجی آمریکا؛ رایگان و در مالکیت عمومی).', en: 'U.S. Foreign Service Institute courses for 70+ languages with textbooks and audio — free and public domain.' } },
    { id: 'languagetransfer', name: 'Language Transfer', url: 'https://www.languagetransfer.org/courses', kind: 'courses', desc: { fa: 'دوره‌های صوتی رایگان با روش یادگیری مکالمه‌محور و تفکرمحور؛ مناسب ساختن جمله از همان درس‌های اول.', en: 'Free audio courses by the Thinking Method — listen, pause, think and answer out loud. Deep conversational learning.' } },
    { id: 'tatoeba', name: 'Tatoeba', url: 'https://tatoeba.org/', kind: 'sentences', feature: 'tatoeba', desc: { fa: 'دیتابیس بزرگ جملات چندزبانه و ترجمه آن‌ها؛ بسیار مناسب برای مثال‌های آموزشی.', en: 'A huge multilingual sentence database with translations — great for example sentences.' } },
  ];

  function resourceCard(r) {
    try {
      const desc = (r.desc && (r.desc[lang] || r.desc.fa || r.desc.en)) || '';
      const kindLabel = t(lang, 'learn.kind.' + r.kind);
      const sampleBtn = r.feature === 'tatoeba' ? `<button class="res-open" data-action="tatoeba-sample">${esc(t(lang, 'learn.sampleSentence'))}</button>` : '';
      const sampleOut = r.feature === 'tatoeba' ? `<div class="tt-out" id="tatoebaOut" hidden></div>` : '';
      return `<div class="res-card">
        <div class="res-top"><div class="res-name">${esc(r.name)}</div><span class="res-kind">${esc(kindLabel)}</span></div>
        <p class="res-desc">${esc(desc)}</p>
        ${sampleOut}
        <div class="res-actions">${sampleBtn}<a class="res-open" href="${esc(r.url)}" target="_blank" rel="noopener noreferrer">${esc(t(lang, 'learn.openSite'))}<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#external"/></svg></a></div>
      </div>`;
    } catch (e) { return ''; }
  }

  async function loadTatoebaSample(out) {
    if (!out) return;
    const pair = getLangPair();
    try {
      const ctrl = new AbortController();
      const timer = setTimeout(() => ctrl.abort(), 12000);
      let res;
      try {
        res = await fetch('/api/tatoeba?from=' + encodeURIComponent(pair.target) + '&to=' + encodeURIComponent(pair.native), { headers: { Accept: 'application/json' }, signal: ctrl.signal });
      } finally { clearTimeout(timer); }
      if (!res.ok) throw new Error('HTTP ' + res.status);
      const d = await res.json();
      if (!d || !d.sentence || !d.sentence.text) throw new Error('empty');
      out.innerHTML = '<div class="tt-text" dir="auto">' + esc(d.sentence.text) + '</div>' + (d.translation && d.translation.text ? '<div class="tt-trans" dir="auto">' + esc(d.translation.text) + '</div>' : '');
    } catch (e) {
      out.innerHTML = '<span class="tt-err">' + esc(t(lang, 'learn.tatoebaError')) + '</span>';
    }
  }

  function renderLearn() {
    view.classList.remove('flat');
    const pair = getLangPair();
    const due = dueWords();
    const st = state.learnStats || { listenSec: 0, reviews: 0, days: {} };
    const mins = Math.round((st.listenSec || 0) / 60);
    const levels = ['all', 'A1', 'A2', 'B1', 'B2', 'C1'];
    const colls = LEARN_COLLECTIONS.filter((c) => (state.learnLang === 'all' || c.lang === state.learnLang) && (state.learnLevel === 'all' || c.level === state.learnLevel));
    view.innerHTML = `
      <div class="learn-hero">
        <h2>${esc(t(lang, 'learn.title'))}</h2>
        <p>${esc(t(lang, 'learn.subtitle'))}</p>
      </div>
      <div class="stat-grid">
        ${statCard('<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#headphones"/></svg>', fmtNum(mins), t(lang, 'learn.statsListening'))}
        ${statCard('<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#translate"/></svg>', fmtNum(state.vocab.length), t(lang, 'learn.statsWords'))}
        ${statCard('<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#flashcard"/></svg>', fmtNum(st.reviews || 0), t(lang, 'learn.statsReviews'))}
        ${statCard('<svg class="ic" aria-hidden="true"><use href="/icons/sprite.svg#streak"/></svg>', fmtNum(streakDays(st)), t(lang, 'learn.statsStreak'))}
      </div>
      <div class="pair-card">
        <label>${esc(t(lang, 'learn.iLearn'))}
          <select id="pairTarget">${LANG_ORDER.map((l) => `<option value="${l}" ${pair.target === l ? 'selected' : ''}>${LANG_LABELS[l]}</option>`).join('')}</select>
        </label>
        <label>${esc(t(lang, 'learn.iSpeak'))}
          <select id="pairNative">${LANG_ORDER.map((l) => `<option value="${l}" ${pair.native === l ? 'selected' : ''}>${LANG_LABELS[l]}</option>`).join('')}</select>
        </label>
        ${due.length ? `<button class="primary-btn review-cta" data-action="start-review"><svg class="ic btn-ic" aria-hidden="true"><use href="/icons/sprite.svg#flashcard"/></svg> ${esc(t(lang, 'learn.startReview'))} · ${fmtNum(due.length)} ${esc(t(lang, 'learn.reviewDue'))}</button>` : ''}
      </div>
      <div id="reviewBox">${reviewHtmlFn()}</div>
      <div class="section-head"><h2>${esc(t(lang, 'learn.collections'))}</h2><span class="hint">${fmtNum(colls.length)}</span></div>
      <div class="chips lang-chips">
        <button class="chip ${state.learnLang === 'all' ? 'active' : ''}" data-action="lang-filter" data-lg="all">${esc(t(lang, 'learn.allLanguages'))}</button>
        ${LANG_ORDER.filter((l) => LEARN_COLLECTIONS.some((c) => c.lang === l)).map((l) => `<button class="chip ${state.learnLang === l ? 'active' : ''}" data-action="lang-filter" data-lg="${l}">${LANG_LABELS[l] || l}</button>`).join('')}
      </div>
      <div class="chips learn-chips">${levels.map((l) => `<button class="chip ${state.learnLevel === l ? 'active' : ''}" data-action="level-filter" data-level="${l}">${l === 'all' ? esc(t(lang, 'learn.allLevels')) : l}</button>`).join('')}</div>
      <div class="grid" style="margin-top:14px">${colls.map(collectionCard).join('') || emptyState('learn', t(lang, 'learn.noCollections'), '')}</div>
      <div class="section-head" style="margin-top:30px"><h2>${esc(t(lang, 'learn.resources'))}</h2><span class="hint">${esc(t(lang, 'learn.resourceHint'))}</span></div>
      <div class="res-grid">${LEARN_RESOURCES.map(resourceCard).join('')}</div>
      <div class="section-head" style="margin-top:30px"><h2>${esc(t(lang, 'learn.myWords'))}</h2><span class="hint">${fmtNum(state.vocab.length)} ${esc(t(lang, 'learn.wordsCount'))}</span></div>
      <div id="vocabList">${vocabListHtml()}</div>
    `;
    const onPair = () => {
      const p = getLangPair();
      const pt = $('#pairTarget'), pn = $('#pairNative');
      if (pt) p.target = pt.value;
      if (pn) p.native = pn.value;
      if (p.target === p.native) p.native = p.target === 'en' ? 'fa' : 'en';
      state.langpair = p;
      saveLangPair();
      renderLearn();
    };
    const pt = $('#pairTarget'), pn = $('#pairNative');
    if (pt) pt.addEventListener('change', onPair);
    if (pn) pn.addEventListener('change', onPair);
  }

  /* -------- Transcript panel -------- */
  const trState = { open: false, epId: null, cues: null, loopIdx: -1, activeIdx: -1, dict: null, userHoldUntil: 0 };
  const autoTrSkip = new Set();
  function maybeAutoTranscript() {
    const ep = state.current;
    if (!ep || !ep.url || autoTrSkip.has(ep.id) || trJobs.has(ep.id)) return;
    const native = window.ShenavaNative;
    if (!native || typeof native.whisperTranscribeAsync !== 'function') return;
    const cached = trCacheGet(ep.id);
    if (cached && cached.cues && cached.cues.length) {
      if (trState.epId !== ep.id || !trState.cues) {
        trState.epId = ep.id; trState.cues = cached.cues; trState.activeIdx = -1;
      }
      syncCaption();
      if (cached.done) return;
      genTranscript({ auto: true }); // partial transcript: resume where it left off
      return;
    }
    genTranscript({ auto: true });
  }

  function trCacheGet(epId) { const c = loadJSON('nava:trcache', {}); const e = c[epId]; return (e && e.cv === 3) ? e : null; } // cv<3 = wrong-timing cues from old engine: regenerate
  function trCachePut(epId, cues, langCode, done) {
    const c = loadJSON('nava:trcache', {});
    const prev = c[epId];
    c[epId] = { cues, cv: 3, lang: langCode || (prev && prev.lang) || '', ts: Date.now(), done: done === undefined ? (prev ? !!prev.done : false) : !!done };
    const keys = Object.keys(c);
    if (keys.length > 12) {
      keys.sort((a, b) => (c[a].ts || 0) - (c[b].ts || 0)).slice(0, keys.length - 12).forEach((k) => delete c[k]);
    }
    saveJSON('nava:trcache', c);
  }
  function saveTranscript(epId, obj) {
    if (epId && obj && obj.cues) trCachePut(epId, obj.cues, obj.lang || '', obj.done);
  }

  function syncTrBtn() {
    $$('.tr-btn').forEach((b) => b.classList.toggle('active', trState.open));
  }

  function toggleTranscript() {
    trState.open = !trState.open;
    const p = document.getElementById('transcriptPanel');
    const ov = document.getElementById('transcriptOverlay');
    if (p) p.classList.toggle('hidden', !trState.open);
    if (ov) ov.classList.toggle('hidden', !trState.open);
    syncTrBtn();
    if (trState.open) ensureTranscript();
    else closeDict();
  }

  function resetTranscriptForEpisode(epId) {
    trState.epId = epId;
    trState.cues = null;
    trState.loopIdx = -1;
    trState.activeIdx = -1;
    trState.dict = null;
    closeDict(true);
    if (trState.open) ensureTranscript();
  }

  function trBody() { return document.getElementById('transcriptBody'); }

  function renderTrGenerateOffer() {
    const body = trBody();
    if (!body) return;
    body.innerHTML = `<div class="tr-empty"><p>${esc(t(lang, 'transcript.none'))}</p><button class="primary-btn" data-action="gen-transcript"><svg class="ic btn-ic" aria-hidden="true"><use href="/icons/sprite.svg#ai"/></svg> ${esc(t(lang, 'transcript.generate'))}</button><button class="tr-browser-btn" data-action="gen-transcript-browser"><svg class="ic btn-ic" aria-hidden="true"><use href="/icons/sprite.svg#transcript"/></svg> ${esc(t(lang, 'transcript.generateBrowser'))}</button><p class="tr-hint-line">${esc(t(lang, 'transcript.browserHint'))}</p></div>`;
  }

  async function ensureTranscript() {
    const body = trBody();
    if (!body) return;
    const ep = state.current;
    if (!ep || !ep.url) { body.innerHTML = `<div class="tr-empty">${esc(t(lang, 'transcript.none'))}</div>`; return; }
    if (trState.epId === ep.id && trState.cues) { renderCues(); return; }
    trState.epId = ep.id;
    const cached = trCacheGet(ep.id);
    if (cached && cached.cues && cached.cues.length) {
      trState.cues = cached.cues; renderCues();
      if (!cached.done && !autoTrSkip.has(ep.id) && !trJobs.has(ep.id)) genTranscript({ auto: true });
      return;
    }
    if (ep.transcript && ep.transcript.url) {
      body.innerHTML = `<div class="tr-empty"><div class="tr-spinner"></div><p>${esc(t(lang, 'transcript.loading'))}</p></div>`;
      try {
        const d = await api('/api/transcript?url=' + encodeURIComponent(ep.transcript.url));
        if (state.current && state.current.id === ep.id && d.cues && d.cues.length) {
          trState.cues = d.cues;
          trCachePut(ep.id, d.cues, '', true);
          renderCues();
          return;
        }
      } catch (e) {}
      if (state.current && state.current.id === ep.id) renderTrGenerateOffer();
      return;
    }
    if (trJobs.has(ep.id)) { renderTrProgress(trJobs.get(ep.id)); return; }
    renderTrGenerateOffer();
  }

  /* -------- Server transcription jobs (async + polling) --------
     Generation runs as a background job on the server and the panel polls
     its real progress, so a multi-minute job is never one fragile HTTP
     request. Jobs are kept per episode: closing/reopening the panel or
     switching episodes re-attaches to the same running job. */
  const trJobs = new Map(); // epId -> {id, stage, progress, elapsed, failures}
  let trPollTimer = null;

  function renderTrProgress(job) {
    const body = trBody();
    const ep = state.current;
    if (!body || !ep || !job || job.epId !== ep.id) return;
    const stageKey = job.stage === 'queued' ? 'transcript.jobQueued'
      : (job.stage === 'transcribing' ? 'transcript.jobTranscribing' : 'transcript.jobDownloading');
    body.innerHTML = `<div class="tr-empty"><div class="tr-spinner"></div><p><span class="tr-gen-msg">${esc(t(lang, stageKey))}${job.progress ? ' ' + fmtNum(job.progress) + '%' : ''}</span> <span class="tr-gen-elapsed">(${fmtNum(job.elapsed)}s)</span></p><div class="tr-progress"><div class="tr-progress-bar" style="width:${job.progress || 0}%"></div></div><button class="tr-browser-btn" data-action="gen-transcript-cancel">${esc(t(lang, 'transcript.jobCancel'))}</button></div>`;
  }

  function ensureTrPolling() {
    if (trPollTimer) return;
    trPollTimer = setInterval(pollTrJobs, 2500);
  }

  async function pollTrJobs() {
    if (!trJobs.size) { clearInterval(trPollTimer); trPollTimer = null; return; }
    for (const job of [...trJobs.values()]) {
      try {
        const d = await api('/api/transcribe-status?job=' + encodeURIComponent(job.id));
        job.failures = 0;
        job.stage = d.stage || job.stage;
        job.progress = d.progress || 0;
        job.elapsed = d.elapsed || 0;
        if (d.status === 'done') {
          trJobs.delete(job.epId);
          if (d.result && d.result.cues && d.result.cues.length) {
            trCachePut(job.epId, d.result.cues, d.result.lang || '', true);
            if (state.current && state.current.id === job.epId) { trState.cues = d.result.cues; trState.epId = job.epId; renderCues(); }
            toast(t(lang, 'toast.transcriptReady'));
          } else if (state.current && state.current.id === job.epId) renderTrGenerateOffer();
        } else if (d.status === 'error') {
          const cancelled = d.error === 'cancelled';
          trJobs.delete(job.epId);
          if (state.current && state.current.id === job.epId) renderTrGenerateOffer();
          if (!cancelled) toast(t(lang, 'toast.transcriptFail'));
        } else {
          if (state.current && state.current.id === job.epId) renderTrProgress(job);
        }
      } catch (e) {
        job.failures += 1;
        if (job.failures >= 60) { // tolerate long outages (tunnel drops); polling continues meanwhile
          trJobs.delete(job.epId);
          if (state.current && state.current.id === job.epId) renderTrGenerateOffer();
          toast(t(lang, 'toast.transcriptFail'));
        }
      }
    }
    if (!trJobs.size) { clearInterval(trPollTimer); trPollTimer = null; }
  }

  async function genTranscript(opts) {
    const auto = !!(opts && opts.auto);
    const ep = state.current;
    if (!ep || !ep.url) return;
    const existing = trJobs.get(ep.id);
    if (existing) { renderTrProgress(existing); ensureTrPolling(); return; }
    const job = { epId: ep.id, id: null, stage: 'downloading', progress: 5, elapsed: 0, failures: 0 };
    trJobs.set(ep.id, job);
    renderTrProgress(job);
    try {
      const native = window.ShenavaNative;
      if (native && typeof native.whisperTranscribeAsync === 'function') {
        job.native = true;
        job.stage = 'downloading'; renderTrProgress(job);
        const ticker = setInterval(() => {
          if (trJobs.get(ep.id) !== job) { clearInterval(ticker); return; }
          job.elapsed = (job.elapsed || 0) + 1;
          renderTrProgress(job);
        }, 1000);
        window.__navaWhisperProgress = (stage, pct) => {
          if (trJobs.get(ep.id) !== job) return;
          job.stage = stage === 'model' ? 'downloading' : 'transcribing';
          job.progress = pct; renderTrProgress(job);
        };
        window.__navaWhisperCues = (raw2) => {
          try {
            const d = JSON.parse(raw2);
            if (!d || !d.cues || !d.cues.length) return;
            const targetId = d.epId || ep.id;
            if (state.current && targetId !== state.current.id && trState.epId !== targetId) return;
            mergeCues(targetId, d.cues);
            trCachePut(ep.id, trState.cues, '', false);
            if (trState.open && trState.epId === ep.id) renderCues();
            syncCaption();
          } catch (e) {}
        };
        const raw = await new Promise((resolve) => {
          let done = false;
          window.__navaWhisper = (r) => { if (!done) { done = true; resolve(r); } };
          let resumeHint = 0;
          const cached0 = trCacheGet(ep.id);
          if (cached0 && cached0.cues && cached0.cues.length && !cached0.done) {
            for (const c of cached0.cues) { if (c && (c.end || 0) > resumeHint) resumeHint = c.end || 0; }
          }
          try { native.whisperTranscribeAsync(ep.url, ep.id, getLangPair().target, Math.floor(audio.currentTime || 0), resumeHint); } catch (e) { resolve(null); return; }
          setTimeout(() => { if (!done) { done = true; resolve(null); } }, 30 * 60 * 1000);
        });
        clearInterval(ticker);
        let res = null; try { res = raw ? JSON.parse(raw) : null; } catch (e) {}
        if (res && !res.ok && res.error === 'cancelled') { trJobs.delete(ep.id); if (auto) autoTrSkip.add(ep.id); return; }
        if (res && res.ok && res.cues && res.cues.length) {
          mergeCues(ep.id, res.cues);
          saveTranscript(ep.id, { cues: trState.cues, lang: res.lang || getLangPair().target, translated: res.translated, done: true });
          trJobs.delete(ep.id);
          if (trState.open && trState.epId === ep.id) { renderTrProgress(null); renderCues(); }
          syncTranscript(true); syncCaption();
          if (!auto && !trState.open) toggleTranscript(true);
          return;
        }
        throw new Error((res && res.error) || 'native-failed');
      }
    } catch (e) { /* fall through to the server/browser engine below */ }
    try {
      const pair = getLangPair();
      const jobUrl = '/api/transcribe-job?url=' + encodeURIComponent(ep.url) + '&lang=' + encodeURIComponent(pair.target);
      let res;
      try { res = await fetch(jobUrl, { method: 'POST', headers: { Accept: 'application/json' } }); }
      catch (e) { res = await fetch(jobUrl, { headers: { Accept: 'application/json' } }); } // WebView may not intercept POSTs; same endpoint accepts GET
      if (!res.ok) throw new Error('HTTP ' + res.status);
      const d = await res.json();
      if (d.status === 'done' && d.result && d.result.cues && d.result.cues.length) {
        trJobs.delete(ep.id);
        trCachePut(ep.id, d.result.cues, d.result.lang || '', true);
        if (state.current && state.current.id === ep.id) { trState.cues = d.result.cues; trState.epId = ep.id; renderCues(); }
        toast(t(lang, 'toast.transcriptReady'));
        return;
      }
      if (!d.jobId) throw new Error('no job id');
      job.id = d.jobId;
      job.stage = d.stage || job.stage;
      job.progress = d.progress || job.progress;
      ensureTrPolling();
      pollTrJobs();
    } catch (e) {
      trJobs.delete(ep.id);
      toast(t(lang, 'toast.transcriptFail'));
      renderTrGenerateOffer();
    }
  }

  async function cancelTrJob() {
    const ep = state.current;
    const job = ep ? trJobs.get(ep.id) : [...trJobs.values()][0];
    if (!job) return;
    trJobs.delete(job.epId);
    if (job.native) { autoTrSkip.add(job.epId); try { const n = window.ShenavaNative; if (n && n.whisperCancel) n.whisperCancel(); } catch (e) {} }
    if (job.id) { try { await fetch('/api/transcribe-cancel?job=' + encodeURIComponent(job.id), { method: 'POST' }); } catch (e) { try { await fetch('/api/transcribe-cancel?job=' + encodeURIComponent(job.id)); } catch (e2) {} } }
    if (state.current && state.current.id === job.epId) renderTrGenerateOffer();
  }

  /* -------- Browser speech-to-text engine (Edge/Chrome SpeechRecognition) --------
     Plays the episode through the speakers and lets the browser speech engine
     listen via the microphone. Firefox has no SpeechRecognition API: we detect
     that and steer the user to the server engine instead. */
  const trBrowser = { running: false, rec: null, cues: [], lastEnd: 0, epId: null, prevRate: 1, onEnded: null, onPause: null, onPlay: null };
  function bcp47(code) {
    return ({ fa: 'fa-IR', en: 'en-US', de: 'de-DE', fr: 'fr-FR', es: 'es-ES', it: 'it-IT', pt: 'pt-PT', ru: 'ru-RU', ja: 'ja-JP', ko: 'ko-KR', zh: 'zh-CN', ar: 'ar-SA', tr: 'tr-TR' })[code] || 'en-US';
  }
  async function genTranscriptBrowser() {
    const ep = state.current;
    if (!ep || !ep.url) return;
    if (trBrowser.running) { stopBrowserTranscript(true); return; }
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    const hasNativeSTT = !!(window.ShenavaNative && window.ShenavaNative.startSTT);
    if (!SR && !hasNativeSTT) { toast(t(lang, 'transcript.browserUnsupported')); return; }
    if (!hasNativeSTT) {
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false } });
        stream.getTracks().forEach((track) => track.stop());
      } catch (e) { toast(t(lang, 'transcript.micDenied')); return; }
    }
    const body = trBody();
    trBrowser.running = true;
    trBrowser.cues = [];
    trBrowser.lastEnd = 0;
    trBrowser.epId = ep.id;
    trBrowser.prevRate = audio.playbackRate || 1;
    if (body) body.innerHTML = `<div class="tr-empty"><p>${esc(t(lang, 'transcript.browserRunning'))}</p><div class="tr-live"></div><button class="tr-browser-btn" data-action="gen-transcript-browser-stop"><svg class="ic btn-ic" aria-hidden="true"><use href="/icons/sprite.svg#close"/></svg> ${esc(t(lang, 'transcript.browserStop'))}</button></div>`;
    const live = body ? body.querySelector('.tr-live') : null;
    const pushFinalCue = (text) => {
      const now = audio.currentTime || trBrowser.lastEnd;
      const start = Math.min(trBrowser.lastEnd, now);
      const end = Math.max(now, start + 0.4);
      trBrowser.cues.push({ start: Math.round(start * 100) / 100, end: Math.round(end * 100) / 100, text });
      trBrowser.lastEnd = end;
      if (live) {
        const d = document.createElement('div');
        d.className = 'tr-live-cue';
        d.textContent = text;
        live.appendChild(d);
        live.scrollTop = live.scrollHeight;
      }
    };
    let rec;
    if (hasNativeSTT) {
      // Android app: on-device recognizer through the native bridge. The
      // WebView exposes no usable SpeechRecognition and grants no mic access
      // by itself, which is why this engine always failed in the APK.
      rec = {
        start() {
          window.__navaSTT = {
            onResult: (text, isFinal) => { if (isFinal && text && text.trim()) pushFinalCue(text.trim()); },
            onError: (code) => {
              if (code === 'mic-denied') { toast(t(lang, 'transcript.micDenied')); stopBrowserTranscript(false); }
              else if (code === 'not-available') { toast(t(lang, 'transcript.browserUnsupported')); stopBrowserTranscript(false); }
            },
          };
          let ok = false;
          try { ok = window.ShenavaNative.startSTT(bcp47(getLangPair().target)); } catch (e) {}
          if (!ok) { toast(t(lang, 'transcript.browserUnsupported')); stopBrowserTranscript(false); }
        },
        stop() {
          try { window.ShenavaNative.stopSTT(); } catch (e) {}
          window.__navaSTT = null;
        },
      };
    } else {
      rec = new SR();
      rec.lang = bcp47(getLangPair().target);
      rec.continuous = true;
      rec.interimResults = false;
      rec.onresult = (e) => {
        for (let i = e.resultIndex; i < e.results.length; i++) {
          const r = e.results[i];
          if (!r.isFinal) continue;
          const text = r[0].transcript.trim();
          if (text) pushFinalCue(text);
        }
      };
      rec.onerror = (e) => {
        if (e.error === 'not-allowed' || e.error === 'service-not-allowed') {
          toast(t(lang, 'transcript.micDenied'));
          stopBrowserTranscript(false);
        }
        // no-speech / audio-capture / network: keep going while audio plays (onend restarts)
      };
      rec.onend = () => {
        if (trBrowser.running && !audio.paused && audio.currentTime < (audio.duration || Infinity) - 0.3) {
          try { rec.start(); } catch (err) {}
        }
      };
    }
    trBrowser.rec = rec;
    trBrowser.onEnded = () => stopBrowserTranscript(true);
    trBrowser.onPause = () => { if (trBrowser.running) { try { rec.stop(); } catch (err) {} } };
    trBrowser.onPlay = () => { if (trBrowser.running && trBrowser.rec === rec) { try { rec.start(); } catch (err) {} } };
    audio.addEventListener('ended', trBrowser.onEnded);
    audio.addEventListener('pause', trBrowser.onPause);
    audio.addEventListener('play', trBrowser.onPlay);
    if (audio.playbackRate !== 1) audio.playbackRate = 1;
    try { audio.currentTime = 0; } catch (e) {}
    audio.play().catch(() => {});
    try { rec.start(); } catch (e) { stopBrowserTranscript(false); toast(t(lang, 'transcript.browserUnsupported')); }
  }
  function stopBrowserTranscript(save) {
    if (!trBrowser.running) return;
    trBrowser.running = false;
    try { trBrowser.rec && trBrowser.rec.stop(); } catch (e) {}
    trBrowser.rec = null;
    if (trBrowser.onEnded) { audio.removeEventListener('ended', trBrowser.onEnded); trBrowser.onEnded = null; }
    if (trBrowser.onPause) { audio.removeEventListener('pause', trBrowser.onPause); trBrowser.onPause = null; }
    if (trBrowser.onPlay) { audio.removeEventListener('play', trBrowser.onPlay); trBrowser.onPlay = null; }
    audio.pause();
    if (audio.playbackRate !== (trBrowser.prevRate || 1)) audio.playbackRate = trBrowser.prevRate || 1;
    const epId = trBrowser.epId;
    const cues = trBrowser.cues;
    trBrowser.cues = [];
    if (save && cues && cues.length && epId) {
      trCachePut(epId, cues, getLangPair().target, true);
      if (state.current && state.current.id === epId) { trState.cues = cues; trState.epId = epId; renderCues(); }
      toast(t(lang, 'transcript.browserDone'));
    } else {
      if (save) toast(t(lang, 'transcript.browserNoSpeech'));
      if (state.current && state.current.id === epId) renderTrGenerateOffer();
    }
  }

  function wordsHtml(text) {
    return String(text || '').split(/(\s+)/).map((tok) => {
      if (!tok.trim()) return esc(tok);
      return `<span class="w" data-word="${esc(tok)}">${esc(tok)}</span>`;
    }).join('');
  }

  function renderCues() {
    const body = trBody();
    if (!body || !trState.cues) return;
    const pair = getLangPair();
    body.innerHTML = `<div class="tr-hint">${esc(t(lang, 'transcript.hint'))}</div>` + trState.cues.map((c, i) => `
      <div class="cue ${i === trState.activeIdx ? 'active' : ''} ${i === trState.loopIdx ? 'looping' : ''}" data-idx="${i}">
        ${c.start != null ? `<span class="cue-time">${fmtClock(c.start)}</span>` : ''}
        <span class="cue-text" dir="${pair.target === 'fa' ? 'rtl' : 'ltr'}">${wordsHtml(c.text)}</span>
        <button class="cue-loop icon-btn ${i === trState.loopIdx ? 'on' : ''}" data-action="cue-loop" data-idx="${i}" aria-label="${esc(t(lang, 'transcript.loop'))}">${SVG_LOOP}</button>
      </div>`).join('');
    syncTranscript(true);
  }

  function toggleCueLoop(idx) {
    trState.loopIdx = trState.loopIdx === idx ? -1 : idx;
    $$('.cue').forEach((el) => {
      const on = Number(el.dataset.idx) === trState.loopIdx;
      el.classList.toggle('looping', on);
      const b = el.querySelector('.cue-loop');
      if (b) b.classList.toggle('on', on);
    });
    if (trState.loopIdx >= 0 && trState.cues && trState.cues[trState.loopIdx] && trState.cues[trState.loopIdx].start != null) {
      audio.currentTime = trState.cues[trState.loopIdx].start;
      audio.play().catch(() => {});
    }
  }

  function syncTranscript(force) {
    syncCaption();
    if (!trState.open || !trState.cues || !trState.cues.length) return;
    const pos = audio.currentTime || 0;
    if (trState.loopIdx >= 0) {
      const c = trState.cues[trState.loopIdx];
      if (c && c.start != null && c.end != null && pos >= c.end + 0.05) {
        audio.currentTime = c.start;
        if (audio.paused) audio.play().catch(() => {});
        return;
      }
    }
    let idx = -1;
    const cues = trState.cues;
    if (cues[0] && cues[0].start != null) {
      let lo = 0, hi = cues.length - 1;
      while (lo <= hi) {
        const mid = (lo + hi) >> 1;
        if (cues[mid].start <= pos) { idx = mid; lo = mid + 1; } else { hi = mid - 1; }
      }
    }
    if (!force && idx === trState.activeIdx) return;
    trState.activeIdx = idx;
    const body = trBody();
    if (!body) return;
    $$('.cue', body).forEach((el) => el.classList.toggle('active', Number(el.dataset.idx) === idx));
    const rb = document.getElementById('trReturnBtn');
    if (rb) rb.classList.toggle('hidden', Date.now() > trState.userHoldUntil);
    if (idx >= 0 && Date.now() > trState.userHoldUntil) {
      const el = body.querySelector(`.cue[data-idx="${idx}"]`);
      if (el) body.scrollTo({ top: Math.max(0, el.offsetTop - body.clientHeight / 2 + 40), behavior: 'smooth' });
    }
  }

  function mergeCues(epId, incoming) {
    if (!incoming || !incoming.length) return;
    if (!trState.cues || trState.epId !== epId) {
      const cPrev = trCacheGet(epId);
      trState.cues = (cPrev && cPrev.cues && cPrev.cues.length) ? cPrev.cues.slice() : [];
      trState.epId = epId; trState.activeIdx = -1; trState.dict = null;
    }
    const keyOf = (c) => Math.round((c.start || 0) * 2) / 2 + '|' + (c.text || '');
    const seen = new Set(trState.cues.map(keyOf));
    for (const c of incoming) {
      const k = keyOf(c);
      if (seen.has(k)) continue;
      const dup = (c.text || '').length > 3 && trState.cues.some((x) => Math.abs((x.start || 0) - (c.start || 0)) < 1.6 && (x.text || '').slice(0, 18) === (c.text || '').slice(0, 18));
      if (dup) continue;
      trState.cues.push(c); seen.add(k);
    }
    trState.cues.sort((x, y) => (x.start || 0) - (y.start || 0));
  }

  function syncCaption() {
    const cap = document.getElementById('fpCaption');
    if (!cap) return;
    const textEl = cap.querySelector('.fp-cap-text');
    const trEl = cap.querySelector('.fp-cap-tr');
    const hintEl = cap.querySelector('.fp-cap-hint');
    const job = state.current ? trJobs.get(state.current.id) : null;
    const building = !!(job && job.native);
    const buildingMsg = () => t(lang, 'transcript.captionBuilding') + (job && job.progress ? ' ' + fmtNum(job.progress) + '%' : '');
    const setHint = (msg) => { if (hintEl && hintEl.textContent !== msg) hintEl.textContent = msg; };
    const showHintOnly = () => {
      cap.dataset.idx = '';
      if (textEl) textEl.textContent = '';
      if (trEl) trEl.classList.add('hidden');
      if (hintEl) { hintEl.classList.remove('hidden'); setHint(building ? buildingMsg() : t(lang, 'transcript.captionHint')); }
    };
    if (!trState.cues || !trState.cues.length || (state.current && trState.epId && trState.epId !== state.current.id)) { showHintOnly(); return; }
    const pos = audio.currentTime || 0;
    const cues = trState.cues;
    if (!cues[0] || cues[0].start == null) { showHintOnly(); return; }
    let idx = -1, lo = 0, hi = cues.length - 1;
    while (lo <= hi) { const mid = (lo + hi) >> 1; if (cues[mid].start <= pos) { idx = mid; lo = mid + 1; } else { hi = mid - 1; } }
    if (idx < 0 || pos > (cues[idx].end || 0) + 10) { showHintOnly(); return; }
    cap.classList.remove('hidden');
    if (hintEl) hintEl.classList.add('hidden');
    const c = cues[idx];
    if (cap.dataset.idx !== String(idx)) {
      cap.dataset.idx = String(idx);
      textEl.textContent = c.text || '';
      const tr = c.tr ? c.tr.text : '';
      if (tr && trEl) { trEl.textContent = tr; trEl.classList.remove('hidden'); } else if (trEl) { trEl.classList.add('hidden'); }
    }
    if (c.text && !c.tr) c.tr = { text: '', loaded: false };
    if (c.tr && c.tr.text && c.tr.loaded === undefined) c.tr.loaded = true;
    if (c.tr && !c.tr.loaded && c.text) {
      c.tr.loaded = true;
      api('/api/translate?text=' + encodeURIComponent(c.text) + '&from=' + getLangPair().target + '&to=' + getLangPair().native)
        .then((d) => { if (d && d.text) { c.tr.text = d.text; if (cap.dataset.idx === String(idx)) { trEl.textContent = d.text; trEl.classList.remove('hidden'); } saveTranscript(trState.epId, { cues, lang: c.lang || null, translated: true }); } })
        .catch(() => { c.tr.loaded = false; });
    }
  }

  function cleanWord(w) {
    return String(w || '').replace(/^[^\p{L}\p{N}''’-]+|[^\p{L}\p{N}''’-]+$/gu, '');
  }

  async function lookupWord(rawWord, anchorEl) {
    const word = cleanWord(rawWord);
    if (!word || word.length < 2) return;
    const pair = getLangPair();
    $$('.w.picked').forEach((e) => e.classList.remove('picked'));
    if (anchorEl) anchorEl.classList.add('picked');
    const card = document.getElementById('dictCard');
    if (!card) return;
    card.classList.remove('hidden');
    card.innerHTML = `<div class="dict-loading">${esc(t(lang, 'transcript.loading'))}</div>`;
    try {
      const d = await api('/api/dict?word=' + encodeURIComponent(word) + '&from=' + pair.target + '&to=' + pair.native);
      const cueEl = anchorEl && anchorEl.closest('.cue');
      const sentence = cueEl ? (cueEl.querySelector('.cue-text') || {}).textContent || '' : '';
      trState.dict = Object.assign({}, d, { sentence });
      renderDictCard();
    } catch (e) {
      card.innerHTML = `<div class="dict-empty">${esc(t(lang, 'transcript.lookupEmpty'))}</div>`;
    }
  }

  function renderDictCard() {
    const card = document.getElementById('dictCard');
    if (!card) return;
    const d = trState.dict;
    if (!d) { card.classList.add('hidden'); return; }
    const pair = getLangPair();
    const exists = state.vocab.some((v) => v.word.toLowerCase() === String(d.word || '').toLowerCase() && v.from === pair.target);
    card.innerHTML = `
      <button class="dict-close icon-btn" data-action="dict-close" aria-label="Close"><svg class="ic icx" aria-hidden="true"><use href="/icons/sprite.svg#close"/></svg></button>
      <div class="dict-wordrow">
        <span class="dict-word" dir="${d.from === 'fa' ? 'rtl' : 'ltr'}">${esc(d.word)}</span>
        ${d.phonetic ? `<span class="dict-phon">${esc(d.phonetic)}</span>` : ''}
        ${d.audio ? `<button class="pill-btn" data-action="dict-audio" data-src="${esc(d.audio)}">${SVG_VOL} ${esc(t(lang, 'transcript.playPron'))}</button>` : ''}
      </div>
      ${d.translation ? `<div class="dict-trans" dir="${pair.native === 'fa' ? 'rtl' : 'ltr'}">${esc(d.translation)}</div>` : ''}
      ${d.definition ? `<div class="dict-def" dir="${d.from === 'fa' ? 'rtl' : 'ltr'}">${esc(d.definition)}</div>` : ''}
      ${!d.translation && !d.definition ? `<div class="dict-empty">${esc(t(lang, 'transcript.lookupEmpty'))}</div>` : ''}
      ${d.example ? `<div class="dict-ex">“${esc(d.example)}”</div>` : ''}
      <div class="dict-actions">
        ${exists
          ? `<button class="pill-btn" data-action="remove-word">${esc(t(lang, 'transcript.savedWord'))}</button>`
          : `<button class="primary-btn" data-action="save-word">＋ ${esc(t(lang, 'transcript.saveWord'))}</button>`}
      </div>`;
  }

  function closeDict(silent) {
    const card = document.getElementById('dictCard');
    if (card) card.classList.add('hidden');
    $$('.w.picked').forEach((e) => e.classList.remove('picked'));
    if (!silent) trState.dict = null;
  }

  function saveCurrentWord() {
    const d = trState.dict;
    if (!d) return;
    if (saveWordEntry({ word: d.word, phonetic: d.phonetic, audio: d.audio, definition: d.definition, translation: d.translation, example: d.example, sentence: d.sentence })) {
      toast(t(lang, 'toast.wordSaved'));
    }
    renderDictCard();
  }

  function removeCurrentWord() {
    const d = trState.dict;
    if (!d) return;
    const pair = getLangPair();
    state.vocab = state.vocab.filter((v) => !(v.word.toLowerCase() === String(d.word || '').toLowerCase() && v.from === pair.target));
    saveVocab();
    toast(t(lang, 'toast.wordRemoved'));
    renderDictCard();
  }

  function bindTranscriptPanel() {
    const body = trBody();
    if (!body) return;
    body.addEventListener('click', (e) => {
      if (e.target.closest('[data-action="cue-loop"]')) return; // handled by the global action delegator
      const w = e.target.closest('.w');
      if (w) { lookupWord(w.dataset.word, w); return; }
      const cue = e.target.closest('.cue');
      if (cue && trState.cues) {
        const c = trState.cues[Number(cue.dataset.idx)];
        if (c && c.start != null) { audio.currentTime = c.start; audio.play().catch(() => {}); }
      }
    });
    ['wheel', 'touchstart'].forEach((ev) => body.addEventListener(ev, () => { trState.userHoldUntil = Date.now() + 4000; }, { passive: true }));
  }

  /* --------------------------- Event wiring ------------------------- */
  document.addEventListener('click', async (e) => {
    const langBtn = e.target.closest('[data-lang]');
    if (langBtn) return setLang(langBtn.dataset.lang);

    const routeBtn = e.target.closest('[data-route]');
    if (routeBtn) return navigate(routeBtn.dataset.route);

    const el = e.target.closest('[data-action]');
    if (!el) {
      if (state.menuOpen && !e.target.closest('.popover')) closeMenus();
      return;
    }
    const a = el.dataset.action;
    const rawId = el.dataset.id;
    const id = rawId === undefined || rawId === '' ? null : (Number.isNaN(Number(rawId)) ? rawId : Number(rawId));

    switch (a) {
      case 'open-shenoto-channel': return openShenotoChannel(el.dataset.slug);
      case 'open-shenoto-album': return openShenotoAlbum(el.dataset.id, el.dataset.kind);
      case 'shenoto-browse': {
        const body = $('#searchBody');
        if (!body) return;
        body.innerHTML = skeletonRows(6);
        try {
          const data = await api(`/api/shenoto/browse?category_id=${encodeURIComponent(el.dataset.cat)}&limit=30`);
          const results = data.results || [];
          body.innerHTML = `<div class="section-head" style="margin-top:18px"><h2 style="font-size:16px">${esc(el.dataset.title || '')}</h2></div>` +
            (results.length ? `<div class="grid" style="margin-top:14px">` + results.map(shnChannelCard).join('') + `</div>` : emptyState('search', t(lang, 'home.noResults'), ''));
        } catch (e) {
          body.innerHTML = emptyState('refresh', t(lang, 'shenoto.unavailable'), t(lang, 'shenoto.unavailableHint'), true);
        }
        return;
      }
      case 'open-podcast': return navigate('#/podcast/' + id);
      case 'lib-cat': libCatFilter = el.dataset.cat || 'all'; libSubFilter = el.dataset.sub || 'all'; return renderLibrary(true);
      case 'lib-sub': libSubFilter = el.dataset.sub || 'all'; return renderLibrary(true);
      case 'follow': return toggleFollow(id);
      case 'close-fullplayer': return closeFullPlayer();
      case 'cycle-speed': return cycleSpeed();
      case 'cycle-sleep': return cycleSleep();
      case 'tr-return': trState.userHoldUntil = 0; { const rb = document.getElementById('trReturnBtn'); if (rb) rb.classList.add('hidden'); syncTranscript(true); } return;
      case 'toggle-transcript': return toggleTranscript();
      case 'gen-transcript-browser-stop': stopBrowserTranscript(true); return;
      case 'gen-transcript-browser': genTranscriptBrowser(); return;
      case 'gen-transcript-cancel': cancelTrJob(); return;
      case 'gen-transcript': return genTranscript();
      case 'cue-loop': return toggleCueLoop(Number(el.dataset.idx));
      case 'dict-audio': { const u = el.dataset.src; if (u) { try { new Audio(u).play().catch(() => {}); } catch (e) {} } return; }
      case 'save-word': return saveCurrentWord();
      case 'remove-word': return removeCurrentWord();
      case 'dict-close': return closeDict();
      case 'tatoeba-sample': {
        const out = document.getElementById('tatoebaOut');
        if (out) { out.hidden = false; out.innerHTML = '<span class="tt-err">' + esc(t(lang, 'learn.tatoebaLoading')) + '</span>'; }
        loadTatoebaSample(out);
        return;
      }
      case 'lang-filter': state.learnLang = el.dataset.lg || 'all'; renderLearn(); return;
      case 'level-filter': state.learnLevel = el.dataset.level || 'all'; renderLearn(); return;
      case 'start-review': return startReview();
      case 'flip-card': return flipReviewCard();
      case 'grade-card': return gradeReviewCard(el.dataset.grade);
      case 'exit-review': reviewSession = null; renderLearn(); return;
      case 'delete-vocab': return deleteVocab(el.dataset.word);
      case 'vocab-audio': { const w = state.vocab.find((v) => v.word === el.dataset.word); if (w && w.audio) { try { new Audio(w.audio).play().catch(() => {}); } catch (e) {} } return; }
      case 'toggle-theme': return toggleTheme();
      case 'sort-episodes': {
        if (!state.podcast) return;
        state.podcast.epSort = el.dataset.sort === 'asc' ? 'asc' : 'desc';
        state.podcast.visible = 60;
        $$('.sort-btn').forEach((b) => { const on = b.dataset.sort === state.podcast.epSort; b.classList.toggle('active', on); b.setAttribute('aria-pressed', String(on)); });
        renderEpList();
        return;
      }
      case 'clear-ep-search': {
        if (!state.podcast) return;
        state.podcast.epQuery = '';
        state.podcast.visible = 60;
        const inp = $('#epSearchInput');
        if (inp) { inp.value = ''; inp.focus(); }
        renderEpList();
        return;
      }
      case 'download-episode': {
        const epDl = epFromList(el.dataset.list, Number(el.dataset.idx)) || state.downloads.find((x) => x.id === id) || (state.podcast ? state.podcast.episodes.find((x) => x.id === id) : null);
        if (epDl) toggleDownload(epDl);
        return;
      }
      case 'go-back': return navigate('#/search');
      case 'toggle-desc': {
        if (!state.podcast) return;
        state.podcast.descExpanded = !state.podcast.descExpanded;
        const d = $('#podDesc'); if (d) d.classList.toggle('clamped', !state.podcast.descExpanded);
        const b = $(('[data-action="toggle-desc"]')); if (b) b.textContent = state.podcast.descExpanded ? t(lang, 'podcast.showLess') : t(lang, 'podcast.showMore');
        return;
      }
      case 'show-more-eps': {
        if (!state.podcast) return;
        state.podcast.visible = Number.MAX_SAFE_INTEGER; // show ALL episodes (one tap)
        renderEpList();
        return;
      }
      case 'play-latest': {
        if (state.podcast && state.podcast.episodes.length) {
          const newest = state.podcast.episodes.slice().sort((a, b) => (new Date(b.date || 0).getTime() || 0) - (new Date(a.date || 0).getTime() || 0))[0];
          const vi = getVisibleEpisodes().findIndex((e) => e.id === newest.id);
          if (vi >= 0) playFromList(newest, 'episodes', vi);
          else { state.queue = []; saveJSON('nava:queue', state.queue); setPlayerDismissed(false, false); loadAndPlay(newest, true); }
        }
        return;
      }
      case 'play-episode': {
        showEpNum(el.closest('.ep-row'));
        const listName = el.dataset.list;
        const idx = Number(el.dataset.idx);
        const ep = epFromList(listName, idx);
        if (!ep) return;
        if (state.current && state.current.id === ep.id) { audio.paused ? audio.play() : audio.pause(); return; }
        playFromList(ep, listName, idx);
        return;
      }
      case 'toggle-fav': {
        let ep = null;
        if (el.dataset.list === 'episodes' && state.podcast) ep = state.podcast.episodes.find((x) => x.id === id);
        else if (el.dataset.list === 'favs') ep = state.favs.find((x) => x.id === id);
        else if (el.dataset.list === 'history') ep = state.history.find((x) => x.id === id);
        else if (el.dataset.list === 'downloads') ep = state.downloads.find((x) => x.id === id);
        if (ep) toggleFav(ep);
        return;
      }
      case 'toggle-fav-current': return toggleFav(state.current);
      case 'add-queue': {
        const ep = epFromList(el.dataset.list, Number(el.dataset.idx));
        if (ep) addToQueue(ep);
        return;
      }
      case 'playpause': return audio.paused ? audio.play().catch(() => {}) : audio.pause();
      case 'next': return next();
      case 'prev': return prev();
      case 'seek-relative': {
        const sgn = Number(el.dataset.delta) < 0 ? -1 : 1;
        const d = sgn * (sgn < 0 ? seekSteps.back : seekSteps.fwd);
        audio.currentTime = Math.max(0, Math.min((state.current?.duration || audio.duration || 0) / 1000, audio.currentTime + d));
        return;
      }
      case 'mute': {
        state.settings.muted = !state.settings.muted;
        audio.muted = state.settings.muted;
        saveJSON('nava:settings', state.settings);
        $('#muteBtn').classList.toggle('muted', !!state.settings.muted);
        return;
      }
      case 'toggle-menu': return toggleMenu(el.dataset.menu);
      case 'set-speed': {
        const s = Number(el.dataset.speed);
        state.settings.speed = s;
        audio.playbackRate = s;
        saveJSON('nava:settings', state.settings);
        renderMenus();
        return;
      }
      case 'set-sleep': return setSleep('min', Number(el.dataset.min));
      case 'set-sleep-eoe': return setSleep('eoe');
      case 'set-sleep-off': return setSleep('off');
      case 'toggle-queue': state.queueOpen = !state.queueOpen; closeMenus(); return renderQueue();
      case 'remove-download': {
        const btn = el;
        if (!btn.classList.contains('confirming')) {
          btn.classList.add('confirming');
          btn.innerHTML = t(lang, 'downloads.confirmDelete');
          btn.title = t(lang, 'downloads.confirmDelete');
          setTimeout(() => {
            if (btn.isConnected && btn.classList.contains('confirming')) {
              btn.classList.remove('confirming');
              btn.innerHTML = TRASH_ICON;
              btn.title = t(lang, 'ep.removeDownload');
              btn.setAttribute('aria-label', t(lang, 'ep.removeDownload'));
            }
          }, 3000);
          return;
        }
        return removeDownload(id);
      }
      case 'clear-cache-images': clearMediaCache('images'); return;
      case 'clear-cache-audio': clearMediaCache('audio'); return;
      case 'clear-cache-all': clearMediaCache('all'); return;
      case 'go-search': return navigate('#/search');
      case 'remove-queue': {
        const i = Number(el.dataset.idx);
        state.queue.splice(i, 1);
        saveJSON('nava:queue', state.queue);
        renderQueue();
        return;
      }
      case 'clear-queue':
        state.queue = []; saveJSON('nava:queue', state.queue); renderQueue(); return;
      case 'chip-genre': {
        state.genre = el.dataset.genre;
        renderChips();
        return loadTop();
      }
      case 'retry': {
        const r = state.view.name;
        if (r === 'home') return loadTop();
        if (r === 'podcast') return renderPodcast(state.view.param);
        if (r === 'search') return runSearch();
        return;
      }
      case 'recent-search': {
        state.searchTerm = el.dataset.term;
        const input = $('#searchInput');
        if (input) input.value = state.searchTerm;
        pushRecent(state.searchTerm);
        return runSearch();
      }
      case 'clear-recents':
        state.recents = []; saveJSON('nava:recents', state.recents);
        return runSearch();
      case 'clear-history':
        state.history = []; saveJSON('nava:history', state.history);
        return renderHistory();
    }
  });

  document.addEventListener('input', (e) => {
    if (e.target.id === 'seek' || e.target.id === 'seekFull') {
      const dur = seekDurSec();
      if (dur) audio.currentTime = (Number(e.target.value) / 1000) * dur;
      e.target.style.setProperty('--p', (Number(e.target.value) / 10) + '%');
      showSeekBubble(e.target);
    } else if (e.target.id === 'volume') {
      state.settings.volume = Number(e.target.value);
      audio.volume = state.settings.volume;
      if (state.settings.volume > 0) { state.settings.muted = false; audio.muted = false; $('#muteBtn').classList.remove('muted'); }
      e.target.style.setProperty('--p', (state.settings.volume * 100) + '%');
      saveJSON('nava:settings', state.settings);
    }
  });

  document.addEventListener('keydown', (e) => {
    if (e.code === 'Space' && !/INPUT|TEXTAREA|BUTTON/.test(document.activeElement?.tagName || '')) {
      if (state.current) { e.preventDefault(); audio.paused ? audio.play().catch(() => {}) : audio.pause(); }
    }
  });

  window.addEventListener('hashchange', render);
  window.addEventListener('beforeunload', () => { if (state.current && !audio.paused) saveHistoryEntry(state.current); });

  /* ------------------------------ Init ------------------------------ */
  function init() {
    applyI18n();
    renderMenus();
    bindTranscriptPanel();
    bindFullPlayer();
    bindPlayerGestures();
    // restore volume/speed
    audio.playbackRate = state.settings.speed;
    audio.volume = state.settings.volume;
    audio.muted = !!state.settings.muted;
    $('#volume').value = state.settings.volume;
    $('#volume').style.setProperty('--p', (state.settings.volume * 100) + '%');
    $('#muteBtn').classList.toggle('muted', !!state.settings.muted);
    // restore last session (paused)
    if (state.current && state.current.url) {
      const c = state.current;
      c.url = playableUrl(c.url);
      const h = histEntry(c.id);
      audio.playbackRate = state.settings.speed;
      const trySeek = () => { if (h && h.position > 5) { try { audio.currentTime = h.position; } catch (e) {} } };
      (async () => {
        let src = c.url;
        if (isDownloaded(c.id)) {
          try {
            const rec = await idbGet(c.id);
            if (rec && rec.blob) { src = URL.createObjectURL(rec.blob); state.currentObjectUrl = src; }
          } catch (e) {}
        }
        if (state.current !== c) return;
        audio.src = src;
        audio.dataset.epId = c.id;
        if (audio.readyState >= 1) trySeek();
        else audio.addEventListener('loadedmetadata', trySeek, { once: true });
      })();
      showPlayer();
      $('#pArt').src = c.artwork || '';
      $('#pTitle').textContent = c.title || '';
      $('#pPodcast').textContent = c.podcastName || '';
      $('#pDuration').textContent = fmtClock((c.duration || 0) / 1000);
      state.isPlaying = false;
      updatePlayerUI();
    }
    if ('serviceWorker' in navigator && location.protocol.startsWith('http') && location.hostname !== 'app.shenava.local') {
      navigator.serviceWorker.register('/sw.js', { updateViaCache: 'none' }).catch(() => {});
    // ---- PWA install prompt (Android/Chrome) ----
    let deferredInstallPrompt = null;
    const pwaBanner = $('#pwaBanner');
    const isStandalone = window.matchMedia('(display-mode: standalone)').matches || window.navigator.standalone === true;
    function showPwaBanner() { if (pwaBanner && !isStandalone) pwaBanner.classList.remove('hidden'); }
    function hidePwaBanner() { if (pwaBanner) pwaBanner.classList.add('hidden'); }
    window.addEventListener('beforeinstallprompt', (e) => {
      e.preventDefault();
      deferredInstallPrompt = e;
      if (!localStorage.getItem('nava:pwaDismissed')) showPwaBanner();
    });
    window.addEventListener('appinstalled', () => {
      deferredInstallPrompt = null;
      hidePwaBanner();
      localStorage.setItem('nava:pwaInstalled', '1');
      toast(t(lang, 'pwa.installed'));
    });
    const pwaInstallBtn = $('#pwaInstallBtn');
    if (pwaInstallBtn) pwaInstallBtn.addEventListener('click', async () => {
      if (deferredInstallPrompt && typeof deferredInstallPrompt.prompt === 'function') {
        deferredInstallPrompt.prompt();
        try { const r = await deferredInstallPrompt.userChoice; if (r && r.outcome === 'accepted') hidePwaBanner(); } catch (e) {}
        deferredInstallPrompt = null;
      } else {
        toast(t(lang, 'pwa.manual'));
      }
    });
    const pwaCloseBtn = $('#pwaCloseBtn');
    if (pwaCloseBtn) pwaCloseBtn.addEventListener('click', () => { hidePwaBanner(); localStorage.setItem('nava:pwaDismissed', '1'); });
      let swReloading = false;
      navigator.serviceWorker.addEventListener('controllerchange', () => {
        if (swReloading) return;
        swReloading = true;
        try {
          if (sessionStorage.getItem('nava:swreloaded') === '1') return;
          sessionStorage.setItem('nava:swreloaded', '1');
        } catch (e) {}
        location.reload();
      });
    }
    render();
  }

  init();
})();
