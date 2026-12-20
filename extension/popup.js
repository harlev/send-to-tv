// Picks the page's video stream (see background.js), sends it to the TV, and works as a remote after.

const $ = (id) => document.getElementById(id);
let tv = ''; // host:port of the TV app, as its idle screen shows it
let tab, page = { title: '', videos: [], tracks: [] }, streams = [], subs = [], maybe = [], best = null;
let videoFrames = []; // ids of the frames that have a <video>

function kindOf(url) {
  const path = url.split(/[?#]/)[0].toLowerCase();
  if (/\.(vtt|webvtt|srt|ttml|dfxp)$/.test(path)) return 'subs';
  if (path.endsWith('.m3u8')) return 'hls';
  if (path.endsWith('.mpd')) return 'dash';
  return 'file';
}

async function api(path, body) {
  if (!tv) throw new Error('No TV address set');
  const res = await fetch(`http://${tv}${path}`, body === undefined ? {} : {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  });
  return res.json();
}

/**
 * Runs in every frame of the page: what its <video> elements are playing, and the stream addresses
 * the frame has loaded (which covers videos that started before the extension was watching).
 */
function readPage() {
  const videos = [...document.querySelectorAll('video')].map((v) => {
    const r = v.getBoundingClientRect();
    return {
      src: v.currentSrc || v.src || '', time: v.currentTime, duration: v.duration,
      playing: !v.paused, area: r.width * r.height, frame: location.href,
    };
  });
  const resources = performance.getEntriesByType('resource');
  const loaded = resources.map((e) => ({ url: e.name, at: e.startTime }))
      .filter((e) => /\.(m3u8|mpd|mp4|webm|mov|m4v|vtt|webvtt|srt|ttml|dfxp)$/i.test(e.url.split(/[?#]/)[0])
          && !/thumb|sprite|storyboard/i.test(e.url.split(/[?#]/)[0]));
  // What a frame playing a video fetched: a disguised playlist is among the first (see background.js).
  const maybe = videos.length ? resources
      .filter((e) => /^(xmlhttprequest|fetch)$/.test(e.initiatorType)
          && !/\.(js|css|png|jpe?g|gif|svg|webp|ico|woff2?|json|ts|m4s|mp4|aac)$/i.test(e.name.split(/[?#]/)[0]))
      .slice(0, 60).map((e) => ({ url: e.name, at: e.startTime })) : [];

  // Caption tracks: from <track> files, or, when the player added the lines itself, the lines as WebVTT.
  const stamp = (t) => new Date(t * 1000).toISOString().slice(11, 23);
  const tracks = [];
  document.querySelectorAll('video').forEach((v) => {
    const elements = [...v.querySelectorAll('track')];
    [...v.textTracks].forEach((t) => {
      if (t.kind !== 'subtitles' && t.kind !== 'captions') return;
      const info = { lang: t.language, label: t.label, showing: t.mode === 'showing' };
      const el = elements.find((e) => e.track === t);
      if (el && el.src) {
        tracks.push({ ...info, url: el.src });
      } else if (t.cues && t.cues.length) {
        const lines = [...t.cues].map((c) => `${stamp(c.startTime)} --> ${stamp(c.endTime)}\n${c.text}`);
        tracks.push({ ...info, text: 'WEBVTT\n\n' + lines.join('\n\n') + '\n' });
      }
    });
  });
  return { videos, loaded, maybe, tracks, frame: location.href, userAgent: navigator.userAgent };
}

function pauseVideos() {
  document.querySelectorAll('video').forEach((v) => v.pause());
}

/** The page's main video: playing beats paused, then the biggest. */
function mainVideo() {
  return page.videos.slice().sort((a, b) => (b.playing - a.playing) || (b.area - a.area))[0];
}

function choose() {
  const v = mainVideo();
  if (v && /^https?:/.test(v.src)) {
    const seen = streams.find((s) => s.url === v.src);
    return { url: v.src, kind: kindOf(v.src), headers: seen ? seen.headers : { Referer: v.frame } };
  }
  // The video plays from a stream (blob: URL): use what the page downloaded. The first playlist is
  // usually the master one listing every quality; the player picks the best the TV can do.
  for (const kind of ['hls', 'dash', 'file']) {
    const s = streams.filter((x) => x.kind === kind).sort((a, b) => a.at - b.at)[0];
    if (s) return s;
  }
  return null;
}

/** p, or after ms, fallback. */
function within(ms, p, fallback) {
  return Promise.race([p, new Promise((resolve) => setTimeout(() => resolve(fallback), ms))]);
}

/** Whether a frame's answer to url is a playlist: 'hls', 'dash' or null. Runs in that frame, as its player did. */
async function sniff(url) {
  // With cookies first; a server answering "Access-Control-Allow-Origin: *" refuses that, though the
  // player's own request (without them) worked, so then again without.
  for (const credentials of ['include', 'omit']) {
    try {
      const res = await fetch(url, { credentials, signal: AbortSignal.timeout(4000) });
      if (!res.ok) return null;
      // Only the start: a video piece can be megabytes.
      const reader = res.body.getReader();
      const { value } = await reader.read();
      reader.cancel();
      const head = new TextDecoder().decode((value || new Uint8Array()).slice(0, 1024)).replace(/^\uFEFF/, '').trimStart();
      if (head.startsWith('#EXTM3U')) return 'hls';
      if (/^(<\?xml[^>]*>\s*)?<MPD[\s>]/.test(head)) return 'dash';
      return null;
    } catch (e) {
      // Not readable from here (refused, or timed out): try the other way.
    }
  }
  return null;
}

/**
 * A stream whose playlist doesn't say what it is (no .m3u8 / .mpd, served as text): checks what the
 * playing frames fetched, oldest first, so the master playlist wins over the per-quality ones.
 */
async function findDisguised() {
  // Ad-heavy pages fetch plenty besides the video: what the video's own frames fetched comes first.
  const fromVideo = (c) => videoFrames.includes(c.frameId);
  const candidates = maybe.slice().sort((a, b) => (fromVideo(b) - fromVideo(a)) || (a.at - b.at));
  const check = async (c) => {
    const [r] = await within(9000, chrome.scripting.executeScript({
      target: { tabId: tab.id, frameIds: [c.frameId] }, func: sniff, args: [c.url], injectImmediately: true }), [{}])
        .catch(() => [{}]);
    return r && r.result ? { url: c.url, kind: r.result, headers: c.headers, at: c.at } : null;
  };
  // A few at a time; the earliest playlist of a batch wins (the master one lists every quality).
  for (let i = 0; i < candidates.length; i += 6) {
    const found = (await Promise.all(candidates.slice(i, i + 6).map(check))).find(Boolean);
    if (found) return found;
  }
  return null;
}

/** Streams the page loaded before background.js saw them, with the headers it would have sent. */
async function addLoaded(frames) {
  for (const f of frames) {
    for (const e of f.maybe) {
      if (maybe.some((m) => m.url === e.url)) continue;
      maybe.push({ url: e.url, frameId: f.frameId, headers: await headersFor(e.url, f), at: 1e13 + e.at });
    }
    for (const e of f.loaded) {
      const kind = kindOf(e.url);
      const list = kind === 'subs' ? subs : streams;
      const known = list.find((s) => s.url === e.url);
      // When a caption file was last fetched (the page's history lists each fetch): the player fetches
      // the one picked on the page. Later than any time background.js kept, like `at` below.
      if (kind === 'subs' && known) known.last = Math.max(known.last || 0, 1e13 + e.at);
      if (known || (kind === 'subs' && subs.length >= 20)) continue;
      // performance times are relative to each frame; offset them after anything already captured.
      list.push({ url: e.url, kind, headers: await headersFor(e.url, f), at: 1e13 + e.at, last: 1e13 + e.at });
    }
  }
}

/** The headers the frame's own request for url carried: as Chrome sends them by default. */
async function headersFor(url, frame) {
  const from = new URL(frame.frame);
  const headers = { 'User-Agent': frame.userAgent };
  if (new URL(url).origin === from.origin) {
    headers.Referer = from.href;
  } else {
    // Another site gets only the page's origin as referer, and an Origin header (the player's fetch is CORS).
    headers.Referer = from.origin + '/';
    headers.Origin = from.origin;
  }
  const cookies = await chrome.cookies.getAll({ url });
  if (cookies.length) headers.Cookie = cookies.map((c) => `${c.name}=${c.value}`).join('; ');
  return headers;
}

/**
 * Caption tracks to send with the stream. HLS and DASH streams usually carry their own, which the TV
 * finds in the playlist; these are the ones the page adds beside the video. The one showing on the
 * page (else one in the browser's language) is marked to be on.
 */
function captions(stream) {
  // An HLS / DASH stream carries its captions; a page's player copies them into the video as lines,
  // which would only duplicate them (partially). Send just the files, and the language it showed.
  const streamed = stream.kind === 'hls' || stream.kind === 'dash';
  const out = page.tracks.filter((t) => !streamed || t.url);
  // Caption files the page fetched itself (players often load an HLS stream's captions as separate
  // whole files), but not the pieces of the stream's own captions: those sit next to its playlists,
  // or are numbered in a series (seg1.vtt, seg2.vtt, ...). Whole files in several languages can share
  // a folder.
  if (!out.some((t) => t.url)) {
    const dir = (u) => u.split(/[?#]/)[0].replace(/[^/]*$/, '');
    const series = (u) => u.split(/[?#]/)[0].replace(/\d+/g, '#');
    const streamDirs = streams.filter((s) => s.kind === 'hls').map((s) => dir(s.url));
    const count = (u) => subs.filter((s) => series(s.url) === series(u)).length;
    for (const s of subs) {
      if (streamed && (streamDirs.includes(dir(s.url)) || count(s.url) >= 3)) continue;
      out.push({ url: s.url, headers: s.headers, last: s.last || s.at, ...guessLanguage(s.url) });
    }
  }
  // Tracks are often labeled without a language code: match the language's name too.
  const lang = navigator.language.slice(0, 2);
  const name = new Intl.DisplayNames([navigator.language], { type: 'language' }).of(lang).toLowerCase();
  const inLang = (t) => (t.lang || '').toLowerCase().startsWith(lang) || (t.label || '').toLowerCase().includes(name);
  // Sites often offer several files in one language, each timed for a different cut of the film, and
  // draw the captions themselves, so none shows as on. The one fetched last is the one picked on the page.
  const latest = (list) => list.filter((t) => t.last).sort((a, b) => b.last - a.last)[0];
  const on = out.find((t) => t.showing) || latest(out.filter(inLang)) || out.find(inLang) || latest(out) || out[0];
  // Same-named tracks get numbers, in the page's order, to tell them apart in the TV's caption menu.
  const named = (t) => t.label || t.lang || 'Captions';
  const total = (n) => out.filter((t) => named(t) === n).length;
  const seen = {};
  return out.map((track) => {
    const { last, ...t } = track;
    const n = named(t);
    const label = total(n) > 1 ? `${n} ${(seen[n] = (seen[n] || 0) + 1)}` : t.label;
    return { ...t, label, selected: track === on };
  });
}

/** A caption file's language from its name ("eng-2.vtt", "/en/...", "Spanish.vtt"), when it says. */
function guessLanguage(url) {
  const name = decodeURIComponent(url.split(/[?#]/)[0]).toLowerCase();
  const english = new Intl.DisplayNames(['en'], { type: 'language' });
  for (const code of ['en', 'es', 'fr', 'de', 'it', 'pt', 'ru', 'ar', 'he', 'tr', 'nl', 'pl', 'ja', 'ko', 'zh', 'hi']) {
    const words = [code, english.of(code).toLowerCase(),
      { en: 'eng', es: 'spa', fr: 'fre', de: 'ger', it: 'ita', pt: 'por', ru: 'rus', ar: 'ara', he: 'heb',
        tr: 'tur', nl: 'dut', pl: 'pol', ja: 'jpn', ko: 'kor', zh: 'chi', hi: 'hin' }[code]];
    // The word stands alone in the name: "eng-2.vtt", "/en/", "_spanish.", not inside "general".
    if (words.some((w) => new RegExp(`(^|[^a-z0-9])${w}([^a-z0-9]|$)`).test(name.replace(/^.*\/\/[^/]*/, '')))) {
      return { lang: code, label: english.of(code) };
    }
  }
  return { lang: '', label: '' };
}

function describe(s) {
  const host = new URL(s.url).hostname;
  return `${{ hls: 'HLS stream', dash: 'DASH stream', file: 'Video file' }[s.kind]} from ${host}`;
}

async function send(stream) {
  const v = mainVideo();
  const position = v && isFinite(v.duration) ? v.time : 0;
  $('message').textContent = 'Sending…';
  try {
    await api('/play', {
      url: stream.url, kind: stream.kind, headers: stream.headers, title: page.title, position,
      subtitles: captions(stream),
      language: navigator.language,
      captionLanguage: (page.tracks.find((t) => t.showing) || {}).lang || '',
    });
    chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func: pauseVideos });
    $('message').textContent = '';
    poll();
  } catch (e) {
    $('message').textContent = tv
        ? `Couldn't reach the TV at ${tv}. Is it on, with the Send to TV app installed?`
        : 'Enter the TV address below first: the Send to TV app shows it on the TV.';
  }
}

let polling;
function poll() {
  clearInterval(polling);
  const tick = async () => {
    try {
      const s = await api('/status');
      $('remote').hidden = !s.active;
      if (s.error) $('message').textContent = `The TV couldn't play it: ${s.error}`;
      if (!s.active) return;
      const t = (x) => new Date(x * 1000).toISOString().slice(x >= 3600 ? 11 : 14, 19);
      $('now').textContent = `On TV: ${s.title || 'video'} · ${t(s.position)}${s.duration ? ' / ' + t(s.duration) : ''}`;
      $('toggle').textContent = s.playing ? 'Pause' : 'Play';
      $('cc').disabled = !s.hasCaptions;
      $('cc').textContent = s.captions ? 'Captions off' : 'Captions on';
    } catch (e) {
      $('remote').hidden = true;
    }
  };
  tick();
  polling = setInterval(tick, 1000);
}

async function init() {
  tv = (await chrome.storage.sync.get('tv')).tv || '';
  $('tv').value = tv;
  const askForTv = () => {
    $('message').textContent = tv ? '' : 'Enter the TV address below: the Send to TV app shows it on the TV.';
  };
  askForTv();
  $('tv').addEventListener('change', () => {
    // A bare IP address gets the app's port.
    tv = $('tv').value.trim().replace(/^https?:\/\//, '').replace(/\/.*$/, '');
    if (tv && !/:\d+$/.test(tv)) tv += ':8765';
    $('tv').value = tv;
    chrome.storage.sync.set({ tv });
    askForTv();
    poll();
  });
  document.querySelectorAll('[data-seek]').forEach((b) =>
    b.addEventListener('click', () => api('/control', { action: 'seek', seconds: Number(b.dataset.seek) })));
  $('toggle').addEventListener('click', () => api('/control', { action: 'toggle' }));
  $('stop').addEventListener('click', () => api('/control', { action: 'stop' }));
  $('cc').addEventListener('click', () => api('/control', { action: 'captions' }));
  poll();

  [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  page.title = tab.title;
  $('title').textContent = tab.title || 'Send to TV';
  const stored = await chrome.storage.session.get([String(tab.id), `${tab.id}:subs`, `${tab.id}:maybe`]);
  streams = stored[String(tab.id)] || [];
  subs = stored[`${tab.id}:subs`] || [];
  maybe = stored[`${tab.id}:maybe`] || [];
  try {
    // Without waiting for frames still loading (ads that never finish would hold everything up).
    const frames = (await within(4000, chrome.scripting.executeScript({
      target: { tabId: tab.id, allFrames: true }, func: readPage, injectImmediately: true }), []))
        .filter((f) => f.result).map((f) => ({ ...f.result, frameId: f.frameId }));
    page.videos = frames.flatMap((f) => f.videos);
    videoFrames = frames.filter((f) => f.videos.length).map((f) => f.frameId);
    page.tracks = frames.flatMap((f) => f.tracks);
    // A <track> file gets the same headers the page would send for it.
    for (const t of page.tracks) {
      if (t.url) t.headers = await headersFor(t.url, frames.find((f) => f.tracks.includes(t)));
    }
    await addLoaded(frames);
  } catch (e) {
    // Chrome's own pages can't be read.
  }

  best = choose();
  if ((!best || best.kind === 'file') && page.videos.some((v) => !/^https?:/.test(v.src))) {
    // The video plays from a stream we haven't recognized (a blob: address, or none shown).
    $('found').textContent = 'Looking for the stream…';
    const found = await findDisguised();
    if (found) {
      streams.push(found);
      best = found;
    }
  }
  if (!best) {
    $('found').textContent = page.videos.length
      ? 'The video is playing, but its stream wasn\'t found. Reload the page, start the video, then open this again.'
      : 'No video found on this page. Start playing it, then open this again.';
    return;
  }
  $('found').textContent = describe(best);
  const cc = captions(best);
  if (cc.length) {
    $('captions').hidden = false;
    $('captions').textContent = `Captions: ${cc.map((t) => t.label || t.lang || 'unnamed').join(', ')}`;
  } else if (best.kind !== 'file') {
    $('captions').hidden = false;
    $('captions').textContent = 'Captions: any in the stream itself';
  }
  $('send').disabled = false;
  $('send').addEventListener('click', () => send(best));
  // What was chosen and with which headers, to try the same request elsewhere. Has the site's cookies.
  $('copy').hidden = false;
  $('copy').addEventListener('click', async () => {
    const source = (s) => (s.at < 1e13 ? 'seen live' : 'from the page\'s history');
    await navigator.clipboard.writeText(JSON.stringify({
      page: tab.url,
      chosen: { ...best, source: source(best) },
      others: streams.filter((s) => s !== best).map((s) => ({ url: s.url, kind: s.kind, source: source(s) })),
      captions: captions(best).map(({ headers, text, ...t }) => ({ ...t, lines: text ? text.split('\n\n').length - 1 : undefined })),
      pageTracks: page.tracks.map(({ headers, text, ...t }) => t),
      videos: page.videos,
    }, null, 2));
    $('copy').textContent = 'Copied';
  });

  const others = streams.filter((s) => s.url !== best.url);
  if (others.length) {
    $('others').hidden = false;
    for (const s of others) {
      const b = document.createElement('button');
      b.textContent = `${describe(s)}: …${s.url.split(/[?#]/)[0].slice(-40)}`;
      b.title = s.url;
      b.addEventListener('click', () => send(s));
      const li = document.createElement('li');
      li.appendChild(b);
      $('list').appendChild(li);
    }
  }
}

init().catch((e) => {
  $('found').textContent = `Something went wrong: ${e.message}`;
});
