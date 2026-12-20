// Watches each tab's network requests for video streams (HLS playlists, DASH manifests, video files)
// and caption files, and remembers them, with the headers the site sent, so the popup can hand one to the TV.
// Kept in storage.session: the service worker can be stopped at any time.

const KEEP_HEADERS = ['referer', 'origin', 'cookie', 'user-agent', 'authorization'];
const MAX_PER_TAB = 30;
// Caption files; the first ones seen are kept (an HLS stream's own captions come as many small .vtt
// pieces, which would push them out, and the TV reads those from the playlist anyway).
const MAX_SUBS_PER_TAB = 20;
// Playlists some sites disguise (no .m3u8, served as text or a web page): plain-text answers to the
// player's requests, which the popup checks. Their pieces look the same, so the first few are kept.
const MAYBE_TYPE = /^(text\/plain|text\/html|application\/octet-stream|binary\/octet-stream)?$/;
const NOT_PLAYLIST = /\.(js|css|png|jpe?g|gif|svg|webp|ico|woff2?)$/;
const pending = new Map(); // requestId -> headers, until the response says what it is

function kindOf(url, contentType) {
  const path = url.split(/[?#]/)[0].toLowerCase();
  const type = (contentType || '').toLowerCase();
  // The preview pictures shown over the seek bar come as a .vtt too.
  if (/thumb|sprite|storyboard/.test(path)) return null;
  if (/\.(vtt|webvtt|srt|ttml|dfxp)$/.test(path) || type.includes('text/vtt') || type.includes('ttml')) return 'subs';
  if (type.includes('mpegurl') || path.endsWith('.m3u8')) return 'hls';
  if (type.includes('dash+xml') || path.endsWith('.mpd')) return 'dash';
  // Not pieces of a stream (.ts, .m4s, ...): only whole files.
  if (/\.(ts|m4s|m4a|aac)$/.test(path) || type.includes('mp2t') || type.includes('segment')) return null;
  if (type.startsWith('video/') || /\.(mp4|webm|mov|m4v|mkv)$/.test(path)) return 'file';
  return null;
}

chrome.webRequest.onSendHeaders.addListener((d) => {
  if (d.tabId < 0) return;
  const headers = {};
  for (const h of d.requestHeaders || []) {
    if (KEEP_HEADERS.includes(h.name.toLowerCase())) headers[h.name] = h.value;
  }
  pending.set(d.requestId, headers);
}, { urls: ['<all_urls>'] }, ['requestHeaders', 'extraHeaders']);

chrome.webRequest.onHeadersReceived.addListener((d) => {
  const headers = pending.get(d.requestId) || {};
  pending.delete(d.requestId);
  if (d.tabId < 0 || d.statusCode >= 400) return;
  const type = (d.responseHeaders || []).find((h) => h.name.toLowerCase() === 'content-type');
  const kind = kindOf(d.url, type && type.value);
  if (kind === 'subs') remember(`${d.tabId}:subs`, { url: d.url, headers, at: Date.now(), last: Date.now() }, MAX_SUBS_PER_TAB);
  else if (kind) remember(String(d.tabId), { url: d.url, kind, headers, at: Date.now() });
  else if (d.type === 'xmlhttprequest' && d.statusCode === 200 && MAYBE_TYPE.test(((type && type.value) || '').split(';')[0].trim().toLowerCase())
      && !NOT_PLAYLIST.test(d.url.split(/[?#]/)[0].toLowerCase())) {
    remember(`${d.tabId}:maybe`, { url: d.url, headers, frameId: d.frameId, at: Date.now() }, 60);
  }
}, { urls: ['<all_urls>'] }, ['responseHeaders']);

chrome.webRequest.onErrorOccurred.addListener((d) => pending.delete(d.requestId), { urls: ['<all_urls>'] });

// A new page in the tab starts a fresh list.
chrome.webRequest.onBeforeRequest.addListener((d) => {
  if (d.type === 'main_frame' && d.tabId >= 0) chrome.storage.session.remove(keys(d.tabId));
}, { urls: ['<all_urls>'], types: ['main_frame'] });

chrome.tabs.onRemoved.addListener((tabId) => chrome.storage.session.remove(keys(tabId)));

const keys = (tabId) => [String(tabId), `${tabId}:subs`, `${tabId}:maybe`];

let queue = Promise.resolve();
/**
 * Adds to the tab's list: the latest MAX_PER_TAB, or with keepFirst, only the first that many. One seen
 * again keeps its place and first time; its other fields (a caption file's `last` fetch) are the new ones.
 */
function remember(key, stream, keepFirst) {
  // Serialized, so bursts of requests don't overwrite each other.
  queue = queue.then(async () => {
    const list = (await chrome.storage.session.get(key))[key] || [];
    const i = list.findIndex((s) => s.url === stream.url);
    if (i >= 0) list[i] = { ...stream, at: list[i].at };
    else if (keepFirst && list.length >= keepFirst) return;
    else list.push(stream);
    await chrome.storage.session.set({ [key]: list.slice(-MAX_PER_TAB) });
  });
}
