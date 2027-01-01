// SPDX-License-Identifier: AGPL-3.0-or-later
// With Playwright and Chromium installed: node --test tools/test-tv-companion.cjs
// Optional CHROMIUM_PATH selects a local Chromium. CODA_WEB_SHOTS saves rendering proofs.
/* global window, document, innerHeight, DataTransfer, ClipboardEvent */
'use strict';
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require('playwright');

const assets = path.resolve(__dirname, '../app/src/main/assets/tv-companion');
const shots = process.env.CODA_WEB_SHOTS;
const tvName = '客厅电视';
const session = { deviceId: 'test-browser', tvName, secretKey: Buffer.alloc(32, 1).toString('base64') };
const policy = "default-src 'self'; connect-src 'self' ws: wss:; img-src 'self' https: http: data:; style-src 'self' 'unsafe-inline'; script-src 'self'";
const songs = [
  ['海湾来信', '漫岛'], ['初夏放映室', '南方来客'], ['穿过清晨', '林星'],
  ['月光航线', '山野电台'], ['海岸公路', '夏屿'], ['雨夜列车', '白日梦'],
].map(([title, artist], index) => ({ id: 't' + index, title, artist, artwork: '/art/' + index }));
const lyrics = ['海湾来信', '风吹过白色的窗', '听潮汐一遍遍唱', '每盏灯都变成星光', '清晨留下你的信', '藏进微蓝的波浪', '寄到那座南方的城']
  .map((text, i) => ({ text, timeMs: 57000 + i * 5000 }));
const state = {
  tvName, lyrics, playerExpanded: true,
  playback: { track: songs[0], playing: true, positionMs: 72000, durationMs: 228000, volume: .36 },
  queue: songs.map((s, i) => ({...s, current: !i, durationMs: (228 + 8 * i) * 1000})),
  settings: { showLyricsTranslation: true, appearance: 'System', wifiQuality: 'lossless' },
};
const library = {
  history: songs, counts: { history: 62, favorites: 125, downloads: 9, hasLocal: true },
  playlistGroups: [{ providerLabel: '本地', items: songs.map((s, i) => ({...s, subtitle: s.artist, trackCount: i + 13})) }]
};
let browser;
before(async () => {
  if (shots) fs.mkdirSync(shots, {recursive: true});
  browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH});
});
after(async () => browser?.close());

async function fixture(t, width = 900, height = 506, options = {}) {
  const page = await browser.newPage({ viewport: {width, height}, locale: 'zh-CN', ...options });
  const requests = [], errors = [];
  page.setDefaultTimeout(20000);
  page.on('pageerror', e => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  // Advance the TV clock explicitly even on slow build hosts.
  await page.clock.install({time: new Date(2026, 0, 1)});
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 1));
  await page.addInitScript(() => {
    window.EventSource = class extends EventTarget {
      constructor() { super(); window.feed = this; }
      close() { window.feed = null; }
    };
  });
  const sleeve = fs.readFileSync(path.join(assets, 'index.html'), 'utf8').match(/<symbol id="sleeve"[^>]*>([\s\S]*?)<\/symbol>/)[1];
  await page.route('**/*', async route => {
    const req = route.request();
    const {pathname, origin} = new URL(req.url());
    if (origin !== 'https://coda.test') return route.abort();
    const file = pathname === '/' ? 'index.html' : pathname.slice(1);
    if (['index.html', 'app.js', 'crypto.js', 'player.js', 'queue.js', 'library.js', 'settings.js', 'pointer.js', 'style.css'].includes(file)) {
      return route.fulfill({path: path.join(assets, file), headers: {'Content-Security-Policy': policy}});
    }
    if (pathname.startsWith('/art/')) {
      const art = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512"><g style="filter:hue-rotate(' +
        Number(pathname.slice(5)) * 65 + 'deg)">' + sleeve + '</g></svg>';
      return route.fulfill({contentType: 'image/svg+xml', body: art});
    }
    const body = req.postDataJSON();
    requests.push({pathname, body});
    if (pathname === '/api/pair') return body.pin === '123456' ? route.fulfill({json: session}) :
      route.fulfill({status: 403, json: {error: '配对码错误'}});
    if (pathname === '/api/catalog/library') return route.fulfill({json: library});
    if (pathname === '/api/catalog/search') return route.fulfill({json: {songs, albums: songs}});
    if (pathname === '/api/catalog/collection') return route.fulfill({json: {title: body.title, tracks: songs}});
    return route.fulfill({json: {}});
  });
  const emit = (data = state, type = 'state') => page.evaluate(([type, data]) =>
    window.feed.dispatchEvent(new MessageEvent(type, {data: JSON.stringify(data)})), [type, data]);
  const shot = async name => {
    if (!shots) return;
    await page.evaluate(async () => {
      const visible = Array.from(document.images).filter(img => {
        const rect = img.getBoundingClientRect();
        return rect.width && rect.top < innerHeight && rect.bottom > 0 && img.src;
      });
      await Promise.all(visible.map(img => img.decode().catch(() => {})));
    });
    await page.screenshot({path: path.join(shots, name + '.png'), animations: 'disabled'});
  };
  const click = selector => page.locator(selector).first().click();
  const paired = async (data = state) => {
    await page.fill('#pair-pin-input', '123456');
    await click('#btn-pair-submit');
    await page.waitForFunction(() => !!window.feed);
    await emit(data);
    await page.waitForSelector('#history-section .list-row', {state: 'attached'});
    if (data.playback.track?.artwork) await page.waitForSelector('#mini-art:not([hidden])');
    await page.clock.fastForward(3250);
    await page.mouse.move(10, 10);
  };
  const action = async (selector, expected) => {
    const response = page.waitForResponse(r => r.url().includes('/api/') && r.request().method() === 'POST');
    await click(selector);
    const actual = (await response).request().postDataJSON();
    for (const [key, value] of Object.entries(expected)) assert.deepEqual(actual[key], value, key);
  };
  await page.goto('https://coda.test/');
  await page.waitForSelector('#pair-dialog[open]');
  return {page, emit, requests, shot, paired, click, action};
}

test('pairing, dedicated remote, persistent PlayerBar, drawer, Now Playing sheet and live input', async t => {
  const {page, emit, requests, shot, paired, click, action} = await fixture(t);
  await page.evaluate(() => {
    const clipboardData = new DataTransfer();
    clipboardData.setData('text/plain', '111-111');
    document.querySelector('#pair-pin-input').dispatchEvent(new ClipboardEvent('paste', { clipboardData, cancelable: true }));
  });
  assert.equal(await page.textContent('#digits'), '111111');
  await click('#btn-pair-submit');
  await page.waitForSelector('#pair-error');
  await paired();
  assert.equal(requests[1].body.pin, '123456');
  assert.equal(await page.textContent('#np-time-cur'), '1:12');
  assert.equal(await page.textContent('#np-time-total'), '−2:36');
  assert.equal(await page.textContent('.lyric-line.active'), lyrics[3].text);
  assert.ok(await page.isVisible('#tv-touchpad'));
  assert.ok(await page.isVisible('#player-bar'));
  assert.ok(!await page.isVisible('#side-drawer'));
  assert.ok(!await page.isVisible('#now-playing-sheet'));
  const bounds = () => Promise.all(['#tv-touchpad', '#mini-play', '#mini-open', '#remote-vol-up'].map(s => page.locator(s).boundingBox()));
  const visible = await bounds();
  assert.ok(visible.every(Boolean));
  await shot('web-small-landscape');
  await page.clock.fastForward(6000);
  await emit();
  assert.deepEqual(await bounds(), visible);
  assert.equal(requests.length, 3);
  await action('[data-direction=up]', {key: 'up'});

  // Open slide-over Lyrics Drawer and verify live tick highlight & seek.
  await click('#btn-drawer-lyrics');
  assert.ok(await page.isVisible('#side-drawer'));
  assert.ok(await page.isVisible('#lyrics-list'));
  await emit({positionMs: 77000, playing: true}, 'tick');
  assert.equal(await page.textContent('.lyric-line.active'), lyrics[4].text);
  await action('.lyric-line.active', {action: 'seek', positionMs: 77000, expectedTrackId: 't0'});

  // Switch Drawer to Queue, preserve focus across state snapshots, and jump to track 2.
  await click('#tab-drawer-queue');
  assert.ok(await page.isVisible('#queue-list'));
  await page.evaluate(() => document.querySelector('.queue-list .list-main').focus());
  await emit();
  assert.equal(await page.evaluate(() => document.activeElement.className), 'list-main');
  await action('.queue-list .list-row:nth-child(2) .list-main', {action: 'queue_play', slotId: songs[1].id});
  await click('#btn-drawer-close');
  assert.ok(!await page.isVisible('#side-drawer'));

  // Open Full-Screen Now Playing Sheet and exercise playback controls + pure lyrics mode.
  await click('#mini-open');
  assert.ok(await page.isVisible('#now-playing-sheet'));
  assert.ok(!await page.isVisible('#np-cover-empty'));
  assert.ok(await page.isVisible('#np-progress'));
  assert.ok(await page.isVisible('#btn-play'));
  await action('#np-toggle', {action: 'toggle'});
  await action('#btn-play', {action: 'toggle'});
  await emit({...state, playback: {...state.playback, playing: false}});
  await page.clock.fastForward(5000);
  assert.ok(await page.isVisible('#btn-play'));
  await emit();

  // Switch to lyrics inside Now Playing and toggle Pure Full-Screen Lyrics.
  await click('#np-btn-lyrics');
  await click('#btn-focus');
  assert.ok(!await page.isVisible('.np-cover-wrap'));
  assert.ok(await page.isVisible('#btn-focus'));
  await click('#btn-focus');
  await page.waitForSelector('#now-playing-sheet:not(.focus-lyrics)');

  // Comments & favorite inside Now Playing close the sheet cleanly and return to remote.
  await click('#btn-more');
  await action('#btn-tv-comments', {action: 'open_comments'});
  assert.ok(!await page.isVisible('#now-playing-sheet'));
  assert.ok(await page.isVisible('#tv-touchpad'));
  await click('#mini-open');
  await action('#btn-favorite', {action: 'open_favorite'});
  assert.ok(!await page.isVisible('#now-playing-sheet'));
  assert.ok(await page.isVisible('#tv-touchpad'));
  await action('[data-direction=right]', {key: 'right'});

  // Opt-in TV keyboard input never steals focus.
  await emit({active: true, id: 'search', label: '搜索', value: '海'}, 'input_focus');
  assert.equal(await page.inputValue('#live-input-field'), '海');
  await emit({active: false}, 'input_focus');
  assert.ok(!await page.isVisible('#keyboard-dialog'));
});

test('3-workspace navigation, persistent PlayerBar, desktop Drawer, Now Playing split, library and Manage tabs', async t => {
  const {page, click, shot, paired, action} = await fixture(t, 1366, 900);
  await shot('web-pair');
  await paired();
  assert.ok(await page.isVisible('#sidebar'));
  assert.ok(await page.isVisible('#tv-touchpad'));
  assert.ok(await page.isVisible('#player-bar'));
  assert.ok(await page.isVisible('#bar-volume'));
  assert.ok(!await page.isVisible('#side-drawer'));
  assert.ok(!await page.isVisible('#now-playing-sheet'));
  await shot('web-remote-light');

  // Verify both Remote console shortcut guide and PlayerBar overflow open TV options dialog cleanly.
  await click('#btn-key-guide');
  assert.ok(await page.isVisible('#options-dialog[open]'));
  await click('[data-close=options-dialog]');
  await click('#bar-more');
  assert.ok(await page.isVisible('#options-dialog[open]'));
  await click('[data-close=options-dialog]');

  // Toggle desktop slide-over Queue & Lyrics Drawer beside the dedicated Remote Console.
  await click('#btn-drawer-queue');
  assert.ok(await page.isVisible('#side-drawer'));
  assert.ok(await page.isVisible('#queue-list'));
  assert.ok(await page.isVisible('#tv-touchpad'));
  await shot('web-drawer-queue');
  await click('#tab-drawer-lyrics');
  assert.ok(await page.isVisible('#lyrics-list'));
  await shot('web-drawer-lyrics');
  await page.keyboard.press('ArrowLeft');
  assert.ok(await page.isVisible('#queue-list'));

  // Expand to full-screen Coda / Apple Music 2-column Now Playing Sheet.
  await click('#btn-drawer-expand');
  assert.ok(await page.isVisible('#now-playing-sheet'));
  assert.ok(await page.isVisible('#np-cover'));
  assert.ok(await page.isVisible('#queue-list'));
  await click('#np-btn-lyrics');
  assert.ok(await page.isVisible('#lyrics-list'));
  await shot('web-now-playing');
  await page.keyboard.press('Escape');
  assert.ok(!await page.isVisible('#now-playing-sheet'));
  await click('#btn-drawer-close');
  assert.ok(!await page.isVisible('#side-drawer'));

  // Workspace 2: Music Library & Search Casting (PlayerBar stays persistent).
  await click('#sidebar [data-tab=discover]');
  await page.waitForSelector('.entry-card');
  assert.ok(await page.isVisible('#player-bar'));
  await shot('web-library');
  await page.fill('#catalog-search-input', '海');
  await click('#btn-catalog-search');
  await page.waitForSelector('#search-songs-list .list-main');
  await action('#search-songs-list [aria-label="下一首播放"]', {mode: 'next', tracks: [songs[0]]});
  await click('#tab-search-albums');
  await click('#search-albums-list .entry-open');
  await page.waitForSelector('#collection-tracks-list .list-main');
  await action('#btn-collection-play-all', {mode: 'play', tracks: songs});
  await click('#btn-clear-search');
  assert.ok(!await page.isVisible('#collection-detail-card'));
  await action('#mini-next', {action: 'next'});

  // The Settings root pushes devices and plugins, retaining the shared player.
  await click('#sidebar [data-tab=manage]');
  assert.ok(await page.isVisible('#panel-settings'));
  await shot('web-manage-settings');
  for (const sub of ['devices', 'plugins']) {
    await click('[data-pref=' + sub + ']');
    assert.ok(await page.isVisible('#panel-' + sub));
    await shot('web-manage-' + sub);
    await click('#pref-back');
    await page.waitForSelector('#pref-home');
  }

  // Open Now Playing from persistent PlayerBar, then jump via TV Output button to Devices subtab.
  await click('#mini-open');
  assert.ok(await page.isVisible('#np-volume'));
  await click('#btn-output');
  assert.ok(!await page.isVisible('#now-playing-sheet'));
  assert.ok(await page.isVisible('#panel-devices'));
  await click('#btn-devices-re-pair');
  await click('#btn-pair-disconnect');
  assert.ok(await page.isVisible('#pair-dialog[open]'));
  assert.ok(!await page.isVisible('#mini-open'));
});

test('mobile 3-tab dock, PhoneMiniPlayer, full-screen Now Playing modes, dark/light, rotation and small screens', async t => {
  const {page, paired, requests, shot, click, emit} = await fixture(t, 390, 844, {
    isMobile: true, hasTouch: true, colorScheme: 'dark', reducedMotion: 'reduce'
  });
  await shot('mobile-pair');
  await paired();
  assert.equal(await page.textContent('#remote-tv-name'), tvName);
  assert.ok(await page.isVisible('#remote-tv-name'));
  assert.ok(await page.isVisible('#tv-touchpad'));
  assert.ok(await page.isVisible('#player-bar'));
  assert.ok(await page.isVisible('.mobile-dock'));
  assert.equal(await page.locator('.mobile-dock button').count(), 3);
  await shot('mobile-remote-dark');

  // First tap on persistent PhoneMiniPlayer sends command immediately.
  await page.clock.fastForward(4500);
  const count = requests.length;
  const sent = page.waitForResponse(r => r.url().includes('/api/') && r.request().method() === 'POST');
  await page.tap('#mini-next');
  assert.equal((await sent).request().postDataJSON().action, 'next');
  assert.equal(requests.length, count + 1);

  // Tap PhoneMiniPlayer -> Independent Full-Screen Now Playing Sheet (Cover -> Lyrics -> Queue -> Cover).
  await page.tap('#mini-open');
  assert.ok(await page.isVisible('#now-playing-sheet'));
  assert.equal(await page.getAttribute('#now-playing-sheet', 'data-np-view'), 'cover');
  assert.ok(await page.isVisible('#np-cover'));
  assert.ok(await page.isVisible('#btn-play'));
  await shot('mobile-now-playing-cover');

  await page.tap('#np-btn-lyrics');
  assert.equal(await page.getAttribute('#now-playing-sheet', 'data-np-view'), 'lyrics');
  assert.ok(await page.isVisible('#lyrics-list'));
  assert.ok(await page.isVisible('#np-mini-cover-btn'));
  await shot('mobile-now-playing-lyrics');

  await page.tap('#np-btn-queue');
  assert.equal(await page.getAttribute('#now-playing-sheet', 'data-np-view'), 'queue');
  assert.ok(await page.isVisible('#queue-list'));
  await shot('mobile-now-playing-queue');

  await page.tap('#np-mini-cover-btn');
  assert.equal(await page.getAttribute('#now-playing-sheet', 'data-np-view'), 'cover');
  await page.tap('#btn-np-close');
  assert.ok(!await page.isVisible('#now-playing-sheet'));

  // Viewport geometry & zero-overflow check across phone SE, portrait phone, landscape phone, laptop & desktop.
  for (const [width, height] of [[390, 844], [320, 568], [844, 390], [1280, 720], [1440, 900]]) {
    await page.setViewportSize({width, height});
    await page.waitForFunction(w => window.innerWidth === w, width);
    await page.mouse.move(2, 2);
    await shot('size-' + width);
    const barBox = await page.locator('#player-bar').boundingBox();
    assert.ok(barBox && barBox.x >= 0 && barBox.x + barBox.width <= width + 1 && barBox.y + barBox.height <= height + 1, width + ' #player-bar ' + JSON.stringify(barBox));
    for (const selector of ['#tv-touchpad', '[data-key=back]', '[data-nav=library]', '#remote-vol-up']) {
      const b = await page.locator(selector).boundingBox();
      assert.ok(b && b.x >= 0 && b.y >= 0 && b.x + b.width <= width + 1 && b.y + b.height <= barBox.y + 1, width + ' ' + selector + ' ' + JSON.stringify(b) + ' vs bar.y=' + barBox.y);
    }
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
  }

  // Capture Desktop Dark Drawer & Desktop Dark Now Playing proofs at 1280x720.
  await page.setViewportSize({width: 1280, height: 720});
  await click('#btn-drawer-queue');
  await shot('desktop-dark-drawer');
  await click('#btn-drawer-expand');
  await click('#np-btn-lyrics');
  await shot('desktop-dark-now-playing');
  await click('#btn-np-close');
  await click('#btn-drawer-close');

  // Mobile Library, Manage segmented tabs, and Light Mode mobile remote.
  await page.setViewportSize({width: 390, height: 844});
  await click('#btn-browse');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'catalog-search-input');
  await shot('mobile-library');
  for (const tab of ['discover', 'manage', 'remote']) {
    await click('.mobile-dock [data-tab=' + tab + ']');
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390);
  }
  await click('.mobile-dock [data-tab=manage]');
  await shot('mobile-manage');
  await click('.mobile-dock [data-tab=remote]');

  // Emulate Light Mode on mobile to audit light tactile aluminum/pearl remote.
  await page.emulateMedia({ colorScheme: 'light' });
  await shot('mobile-remote-light');
  await page.emulateMedia({ colorScheme: 'dark' });

  // Empty artwork & empty lyrics inside mobile Now Playing Sheet.
  await click('#mini-open');
  await emit({...state, playback: {...state.playback, track: {...songs[0], artwork: ''}}, lyrics: []});
  assert.ok(await page.isVisible('#np-cover-empty'));
  await click('#np-btn-lyrics');
  assert.ok(await page.isVisible('#lyrics-empty'));
  await shot('mobile-empty-lyrics');
});

test('empty TV, first playback, alternative lyrics and restored browser session', async t => {
  const {page, paired, emit, click, shot} = await fixture(t, 1024, 660);
  await paired({...state, lyrics: [], queue: [], playback: {track: null, playing: false}});
  assert.ok(await page.isVisible('#tv-touchpad'));
  assert.ok(await page.isVisible('#player-bar'));
  await shot('web-empty-tv');
  await emit({...state, lyrics: [{text: '海', timeMs: 500, translation: 'Sea', romanization: 'hǎi'}],
    settings: {showLyricsTranslation: false, showLyricsRomanization: true}});
  assert.ok(await page.isVisible('#tv-touchpad'));
  await click('#btn-drawer-lyrics');
  assert.equal(await page.textContent('.lyric-line.active'), '海hǎi');
  await page.reload();
  await page.waitForFunction(() => !!window.feed);
  await emit();
  assert.ok(await page.isVisible('#tv-touchpad'));
  assert.ok(await page.isVisible('#player-bar'));
  await click('#mini-open');
  await click('#btn-more');
  await page.clock.fastForward(5000);
  assert.ok(await page.isVisible('#btn-play'));
  await click('[data-close=options-dialog]');
  await page.clock.fastForward(4500);
  assert.ok(await page.isVisible('#np-progress'));
});

test('desktop controls stay usable beside long track titles and on an empty TV', async t => {
  const {page, paired, click, action, emit, shot} = await fixture(t, 1280, 720);
  const track = {...songs[0], title: '海湾来信（夏日海岸现场录音特别版 · 漫岛与乐队）'};
  await paired({...state, playback: {...state.playback, track}});

  // Check truncation in persistent PlayerBar.
  const barTitle = await page.locator('#mini-title').boundingBox();
  const barFav = await page.locator('#bar-favorite').boundingBox();
  assert.ok(barTitle.x + barTitle.width <= barFav.x + 1);
  assert.ok(await page.locator('#mini-title').evaluate(node => node.scrollWidth > node.clientWidth));

  // Check truncation inside Full-Screen Now Playing Sheet.
  await click('#mini-open');
  const title = await page.locator('#np-title').boundingBox();
  const fav = await page.locator('#btn-favorite').boundingBox();
  assert.ok(title.x + title.width <= fav.x + 1);
  assert.ok(await page.locator('#np-title').evaluate(node => node.scrollWidth > node.clientWidth));
  await shot('web-long-title');
  await click('#btn-np-close');

  await page.clock.fastForward(30000);
  await click('#btn-drawer-queue');
  for (const id of ['mini-play', 'bar-volume', 'queue-list', 'tv-touchpad']) {
    assert.ok(await page.isVisible('#' + id), id);
  }
  await action('[data-key=back]', {key: 'back'});
  await action('[data-nav=explore]', {action: 'navigate', tab: 'explore'});
  await action('#remote-vol-up', {action: 'volume', delta: 1});
  await action('.queue-list [aria-label="下移"]', {action: 'queue_move', from: 0, to: 1});
  await action('.queue-list [aria-label="移除"]', {action: 'queue_remove', slotId: songs[1].id});
  await emit({...state, queue: [], playback: {track: null, playing: false}});
  await click('.queue-list .record-empty button');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'catalog-search-input');
});

test('a long queue opens at the current occurrence and search keeps absolute move indices', async t => {
  const {page, paired, click, action, shot} = await fixture(t, 1366, 860);
  const all = Array.from({length: 128}, (_, index) => ({
    ...songs[index % songs.length], id: 'slot-' + index, index, current: index === 87,
    title: '曲目 ' + index, durationMs: 180000 + index * 1000,
  }));
  await page.route('**/api/queue?*', route => {
    const params = new URL(route.request().url()).searchParams;
    const offset = Number(params.get('offset'));
    const matches = all.filter(s => s.title.includes(params.get('q')));
    return route.fulfill({json: {queue: matches.slice(offset, offset + 60), size: all.length, total: matches.length}});
  });
  await paired({...state, queue: all.slice(0, 60), queueIndex: 87, queueSize: all.length, queueGeneration: 2, queuePageSize: 60});
  await click('#btn-drawer-queue');
  await page.waitForSelector('#queue-list .current');
  assert.equal(await page.getAttribute('#queue-list .current', 'data-slot'), 'slot-87');
  assert.equal(await page.textContent('#queue-page'), '61–120 / 128');
  assert.ok(await page.evaluate(() => document.querySelector('#queue-list').scrollTop > 0));
  await shot('web-long-queue');
  await click('#queue-prev');
  assert.equal(await page.textContent('#queue-page'), '1–60 / 128');
  await click('#btn-queue-locate');
  await page.waitForSelector('#queue-list .current');
  await click('#queue-next');
  await page.waitForSelector('[data-slot="slot-127"]');
  assert.equal(await page.textContent('#queue-page'), '121–128 / 128');
  await click('#btn-queue-find');
  await page.fill('#queue-query', '曲目 123');
  await page.clock.fastForward(200);
  await page.waitForFunction(() => document.querySelector('#queue-list').children.length === 1);
  await action('#queue-list [aria-label="上移"]', {action: 'queue_move', from: 123, to: 122, slotId: 'slot-123'});
  await action('#queue-list .list-main', {action: 'queue_play', slotId: 'slot-123'});
});

test('queue filtering, explicit clear confirmation and TV shortcuts', async t => {
  const {page, paired, click, action, requests} = await fixture(t, 1280, 848);
  await paired();
  await action('#btn-quick-player', {action: 'close_player'});
  await click('#btn-drawer-queue');
  await click('#btn-queue-find');
  await page.fill('#queue-query', '林星');
  assert.equal(await page.locator('#queue-list .list-row').count(), 1);
  await action('#queue-list .list-main', {action: 'queue_play', slotId: 't2'});
  await click('#btn-queue-done');
  await click('#btn-clear-queue');
  await click('[data-close=queue-confirm]');
  assert.ok(!requests.some(r => r.body?.action === 'queue_clear'));
  await click('#btn-clear-queue');
  await action('#queue-clear-confirm', {action: 'queue_clear'});
  await page.keyboard.press('Control+k');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'catalog-search-input');
});

test('a revoked browser session returns to pairing instead of reconnecting indefinitely', async t => {
  const {page, paired} = await fixture(t, 390, 844);
  await paired();
  await page.route('**/api/state', route => route.fulfill({status: 401, json: {error: '请重新配对'}}));
  await page.evaluate(() => window.feed.onerror({target: window.feed}));
  await page.waitForSelector('#pair-dialog[open]');
  await page.clock.fastForward(30000);
  assert.ok(await page.evaluate(() => !window.feed && document.body.dataset.paired === 'false'));
});

test('TV input is opt-in across focus changes, stale edits, snapshots and reconnects', async t => {
  const {page, paired, click, emit, requests, action} = await fixture(t, 1240, 800);
  const input = {id: 'field-A', active: true, label: '在歌单中搜索', value: '海'};
  await paired({...state, input});
  const keyboard = '.page-head [data-action=keyboard]';
  assert.ok(!await page.isVisible('#keyboard-dialog'));
  assert.ok(await page.locator(keyboard).evaluate(b => b.classList.contains('hot')));
  await click(keyboard);
  assert.ok(await page.isVisible('#keyboard-dialog'));
  assert.equal(await page.inputValue('#live-input-field'), '海');
  await page.fill('#live-input-field', '海湾');
  const draft = page.waitForResponse(r => r.url().endsWith('/api/remote/input'));
  await page.clock.fastForward(180);
  await draft;
  await action('#live-input-submit', {text: '海湾', targetId: 'field-A', submit: true});
  await page.waitForSelector('#keyboard-dialog', {state: 'hidden'});
  assert.ok(requests.some(r => r.body?.targetId === 'field-A' && r.body?.submit === false && r.body.text === '海湾'));
  await emit({active: false}, 'input_focus');
  await emit(input, 'input_focus');
  await emit({...state, input});
  assert.ok(!await page.isVisible('#keyboard-dialog'));
  await click(keyboard);
  await page.fill('#live-input-field', '不要发送');
  await emit({...input, id: 'field-B', value: '蓝'}, 'input_focus');
  await page.clock.fastForward(250);
  assert.ok(!await page.isVisible('#keyboard-dialog'));
  assert.ok(!requests.some(r => r.body?.text === '不要发送'));
  await page.evaluate(() => window.feed.onerror({target: window.feed}));
  await page.clock.fastForward(3200);
  await emit({...state, input});
  assert.ok(!await page.isVisible('#keyboard-dialog'));
  await click('#btn-browse');
  await page.fill('#catalog-search-input', '正在点歌');
  await emit({...input, id: 'field-C'}, 'input_focus');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'catalog-search-input');
  assert.equal(await page.inputValue('#catalog-search-input'), '正在点歌');
});

test('library follows pending playlists, allows forced retry and loads later pages', async t => {
  const {page, paired, click, emit, shot} = await fixture(t, 1300, 840);
  const calls = [];
  const group = library.playlistGroups[0];
  await page.route('**/api/catalog/library*', route => {
    const query = new URL(route.request().url()).search;
    calls.push(query);
    const data = {...library, playlistGroups: []};
    if (calls.length === 1) data.playlistsLoading = true;
    else if (calls.length === 2) data.playlistErrors = ['测试平台'];
    else if (query === '?offset=36') data.playlistGroups = [{...group, items: [{...songs[0], title: '后续歌单'}]}];
    else if (calls.length === 3) Object.assign(data, {playlistGroups: [group], nextPlaylistOffset: 36});
    else data.playlistGroups = [{...group, items: [{...songs[1], title: '新账号歌单'}]}];
    return route.fulfill({json: data});
  });
  await paired();
  await click('#sidebar [data-tab=discover]');
  await page.waitForSelector('#btn-library-retry');
  assert.match(await page.textContent('#library-status'), /测试平台/);
  await click('#btn-library-retry');
  await page.waitForSelector('#btn-library-more');
  assert.deepEqual(calls, ['', '', '?refresh=1']);
  await click('#btn-library-more');
  await page.getByText('后续歌单', {exact: true}).waitFor();
  assert.equal(await page.locator('#library-playlists-container .entry-card').count(), songs.length + 1);
  await shot('web-library-more');
  assert.equal(calls[3], '?offset=36');
  await emit({...state, accounts: [{provider: 'demo', userId: 'B', signedIn: true}]});
  await page.getByText('新账号歌单', {exact: true}).waitFor();
  assert.equal(await page.locator('#library-playlists-container .entry-card').count(), 1);
  await emit({...state, accounts: [{provider: 'demo', userId: 'B', signedIn: true}]});
  assert.equal(calls.length, 5);
});

test('a playlist read failure can be retried without leaving the detail', async t => {
  const {page, paired, click} = await fixture(t, 390, 844);
  let count = 0;
  await page.route('**/api/catalog/collection', route => {
    count++;
    return count === 1 ? route.fulfill({status: 502, json: {error: '平台连接失败'}}) :
      route.fulfill({json: {tracks: songs}});
  });
  await paired();
  await click('.mobile-dock [data-tab=discover]');
  await click('#library-playlists-container .entry-open');
  await page.getByText('重新加载曲目').waitFor();
  assert.equal(await page.textContent('#collection-subtitle'), '平台连接失败');
  assert.ok(await page.isDisabled('#btn-collection-play-all'));
  await click('#collection-tracks-list .pill-btn');
  await page.waitForSelector('#collection-tracks-list .list-main');
  assert.equal(await page.locator('#collection-tracks-list .list-main').count(), songs.length);
  assert.ok(await page.isEnabled('#btn-collection-play-all'));
});

async function wsFixture(t, width = 1280, height = 840, options = {}) {
  const {secure, ...browserOptions} = options;
  const site = secure ? 'https://coda.test' : 'http://coda.test';
  const page = await browser.newPage({ viewport: {width, height}, locale: 'zh-CN', ...browserOptions });
  const requests = [], errors = [];
  page.setDefaultTimeout(20000);
  page.on('pageerror', e => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  await page.clock.install({time: new Date(2026, 0, 1)});
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 1));
  await page.addInitScript(() => {
    window.wsSent = [];
    window.wsInstances = [];
    class MockWebSocket {
      constructor(url) {
        this.url = url;
        this.readyState = 0;
        window.mockWs = this;
        window.wsInstances.push(this);
        queueMicrotask(() => {
          if (this.readyState !== 0) return;
          this.readyState = 1;
          this.onopen?.({target: this});
        });
      }
      send(data) {
        window.wsSent.push(JSON.parse(data));
      }
      close() {
        if (this.readyState === 3) return;
        this.readyState = 3;
        this.onclose?.({target: this});
      }
      receive(msg) {
        this.onmessage?.({target: this, data: JSON.stringify(msg)});
      }
    }
    MockWebSocket.CONNECTING = 0;
    MockWebSocket.OPEN = 1;
    MockWebSocket.CLOSING = 2;
    MockWebSocket.CLOSED = 3;
    window.WebSocket = MockWebSocket;
  });
  const sleeve = fs.readFileSync(path.join(assets, 'index.html'), 'utf8').match(/<symbol id="sleeve"[^>]*>([\s\S]*?)<\/symbol>/)[1];
  await page.route('**/*', async route => {
    const req = route.request();
    const {pathname, origin} = new URL(req.url());
    if (origin !== site) return route.abort();
    const file = pathname === '/' ? 'index.html' : pathname.slice(1);
    if (['index.html', 'app.js', 'crypto.js', 'player.js', 'queue.js', 'library.js', 'settings.js', 'pointer.js', 'style.css'].includes(file)) {
      return route.fulfill({path: path.join(assets, file), headers: {'Content-Security-Policy': policy}});
    }
    if (pathname.startsWith('/art/')) {
      const art = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">' + sleeve + '</svg>';
      return route.fulfill({contentType: 'image/svg+xml', body: art});
    }
    const body = req.postDataJSON();
    requests.push({pathname, body});
    if (pathname === '/api/pair') return route.fulfill({json: session});
    if (pathname === '/api/catalog/library') return route.fulfill({json: library});
    return route.fulfill({json: {}});
  });
  await page.goto(site + '/');
  await page.waitForSelector('#pair-dialog[open]');
  if (secure) {
    await page.fill('#pair-pin-input', '123456');
    await page.locator('#btn-pair-submit').click();
  } else {
    assert.ok(await page.isDisabled('#pair-pin-input'));
    await page.evaluate(() => document.querySelector('#pair-form').requestSubmit());
    assert.ok(!requests.some(r => r.pathname === '/api/pair'));
    // Existing QR-paired HTTP sessions retain touch and directional controls.
    await page.evaluate(data => localStorage.setItem('coda_tv_connect_session_v2', JSON.stringify(data)), session);
    await page.reload();
  }
  await page.waitForFunction(() => window.mockWs && window.mockWs.readyState === 1);
  await page.evaluate((initial) => window.mockWs.receive({type: 'state', data: initial, pointerNonce: 'test-connection'}), state);
  await page.waitForSelector(width < 820 ? '#mobile-conn-status.online' : '#sidebar-conn-status.online');
  return {page, requests};
}

test('WebSocket persistent connection streams state, controls, and live input without HTTP fallback', async t => {
  const {page, requests} = await wsFixture(t);
  const wsInfo = await page.evaluate(() => ({
    url: window.mockWs.url,
    transport: document.body.dataset.transport,
  }));
  assert.equal(wsInfo.transport, 'ws');
  assert.ok(wsInfo.url.startsWith('ws://coda.test/api/ws?d=test-browser&ts=') && wsInfo.url.includes('&sig='));

  // Push live tick over WebSocket and verify lyric/progress update in slide-over drawer.
  await page.locator('#btn-drawer-lyrics').click();
  await page.evaluate(() => window.mockWs.receive({type: 'tick', data: {positionMs: 77000, playing: true}}));
  assert.equal(await page.textContent('.lyric-line.active'), lyrics[4].text);

  // Playback command, directional click, and opt-in live input all go over WebSocket (zero /api/remote/* POSTs).
  const beforeHttp = requests.filter(r => r.pathname.startsWith('/api/remote/')).length;
  await page.locator('#mini-play').click();
  await page.locator('[data-direction=right]').click();
  await page.evaluate(() => window.mockWs.receive({type: 'input_focus', data: {active: true, id: 's1', label: '搜索', value: ''}}));
  assert.ok(!await page.isVisible('#keyboard-dialog'));
  await page.locator('.page-head [data-action=keyboard]').click();
  await page.fill('#live-input-field', '海湾');
  await page.locator('#live-input-submit').click();

  const sent = await page.evaluate(() => window.wsSent);
  assert.ok(sent.some(m => m.type === 'command' && m.action === 'toggle'));
  assert.ok(sent.some(m => m.type === 'key' && m.key === 'right' && m.count === 1));
  assert.ok(sent.some(m => m.type === 'input' && m.text === '海湾' && m.submit === true && m.targetId === 's1'));
  assert.equal(requests.filter(r => r.pathname.startsWith('/api/remote/')).length, beforeHttp);

  // Revocation on WS drop returns cleanly to pairing dialog.
  await page.route('**/api/state', route => route.fulfill({status: 401, json: {error: '已失效'}}));
  await page.evaluate(() => window.mockWs.close());
  await page.waitForSelector('#pair-dialog[open]');
  assert.equal(await page.evaluate(() => document.body.dataset.paired), 'false');
});

test('Apple TV touchpad cumulative displacement, axis locking, velocity flick coasting, touch_tilt and long press', async t => {
  const {page} = await wsFixture(t, 1280, 840, {reducedMotion: 'no-preference'});
  const box = await page.locator('#tv-touchpad').boundingBox();
  const cx = Math.round(box.x + box.width / 2);
  const cy = Math.round(box.y + box.height / 2);

  // Helper to clear captured WS messages.
  const clearSent = () => page.evaluate(() => { window.wsSent.length = 0; });
  const readSent = () => page.evaluate(() => window.wsSent.slice());

  // 1) Cumulative sub-threshold displacement + remainder preservation (3 x 15px = 45px -> 1 step, +36px -> 2nd step).
  await clearSent();
  await page.mouse.move(cx, cy);
  await page.mouse.down();
  await page.clock.fastForward(160);
  await page.mouse.move(cx + 15, cy);
  await page.clock.fastForward(160);
  await page.mouse.move(cx + 30, cy);
  assert.equal((await readSent()).filter(m => m.type === 'key').length, 0);
  await page.clock.fastForward(160);
  await page.mouse.move(cx + 45, cy); // crosses 40px slow threshold with +5px remainder
  let keys = (await readSent()).filter(m => m.type === 'key');
  assert.deepEqual(keys.map(k => [k.key, k.count]), [['right', 1]]);
  // Next 36px move + 5px remainder = 41px -> triggers 2nd step!
  await page.clock.fastForward(160);
  await page.mouse.move(cx + 81, cy);
  keys = (await readSent()).filter(m => m.type === 'key');
  assert.deepEqual(keys.map(k => [k.key, k.count]), [['right', 1], ['right', 1]]);
  await page.mouse.up();

  // Verify touch_tilt active frames were streamed and cleanly zeroed on pointerup.
  const tilts = (await readSent()).filter(m => m.type === 'touch_tilt');
  assert.ok(tilts.some(m => m.active === true && m.nx > 0 && m.nx <= 1));
  assert.deepEqual(tilts[tilts.length - 1], {type: 'touch_tilt', nx: 0, ny: 0, active: false});

  // 2) Axis locking suppresses perpendicular wobble, then deliberate 90-degree turn unlocks orthogonally.
  await clearSent();
  await page.mouse.move(cx - 40, cy);
  await page.mouse.down();
  await page.clock.fastForward(120);
  await page.mouse.move(cx - 10, cy + 12); // locks axis = x
  assert.equal(await page.getAttribute('#tv-touchpad', 'data-axis'), 'x');
  await page.clock.fastForward(120);
  await page.mouse.move(cx + 25, cy - 10); // vertical wobble ignored while locked to x
  await page.clock.fastForward(120);
  await page.mouse.move(cx + 55, cy + 14);
  keys = (await readSent()).filter(m => m.type === 'key');
  assert.ok(keys.length >= 2 && keys.every(k => k.key === 'right'));
  // Intentional orthogonal downward turn (>42px vertical after pause) switches axis to y.
  await page.clock.fastForward(180);
  await page.mouse.move(cx + 55, cy + 70);
  assert.equal(await page.getAttribute('#tv-touchpad', 'data-axis'), 'y');
  keys = (await readSent()).filter(m => m.type === 'key');
  assert.equal(keys[keys.length - 1].key, 'down');
  await page.mouse.up();

  // 3) High-velocity flick triggers velocity-scaled stepping + damped inertial coasting on release.
  await clearSent();
  await page.mouse.move(cx - 60, cy);
  await page.mouse.down();
  await page.clock.fastForward(15);
  await page.mouse.move(cx - 20, cy);
  await page.clock.fastForward(15);
  await page.mouse.move(cx + 35, cy);
  await page.clock.fastForward(15);
  await page.mouse.move(cx + 85, cy);
  const beforeRelease = (await readSent()).filter(m => m.type === 'key').reduce((s, k) => s + k.count, 0);
  assert.ok(beforeRelease >= 4, 'expected velocity-scaled rapid steps: ' + beforeRelease);
  await page.mouse.up();
  await page.clock.fastForward(600);
  const afterCoast = (await readSent()).filter(m => m.type === 'key').reduce((s, k) => s + k.count, 0);
  assert.ok(afterCoast > beforeRelease, 'expected inertial coast steps after fast flick: ' + afterCoast + ' vs ' + beforeRelease);

  // 4) Stationary long-press emits long_center and does not double-fire tap on release.
  await clearSent();
  await page.mouse.move(cx, cy);
  await page.mouse.down();
  await page.clock.fastForward(500);
  await page.mouse.up();
  keys = (await readSent()).filter(m => m.type === 'key');
  assert.deepEqual(keys.map(k => [k.key, k.count]), [['long_center', 1]]);
});

test('paired settings preserve network drafts and send exported logins only in a secure envelope', async t => {
  const {page, click, paired, requests, emit, shot} = await fixture(t, 1240, 840);
  const settings = {...state.settings, tvPureLyricsScale: 'Cinema', 'automix.bars': 8,
    'automix.enabled': true, 'automix.method': 'Smart', 'automix.speed': true, 'automix.curve': 'Power',
    'automix.skip': true, 'automix.halfPercent': 10, 'automix.early': 4, 'automix.preload': 90,
    'automix.online': true, 'automix.confidence': 42, 'automix.fallback': 'Short', 'automix.duration': 5,
    network: {audio: true, fakeIp: false}};
  const accounts = [
    {provider: 'test', label: '音乐平台', nickname: '林夏', signedIn: true, supportsQr: true,
      palette: ['#9b1e40','#fa9586','#b42d4d','#fdaf87']},
    {provider: 'alt', label: '测试平台', signedIn: false, supportsSms: true}
  ];
  await paired({...state, settings, accounts});
  await click('#sidebar [data-tab=manage]');
  await shot('web-grouped-form');
  await click('[data-pref=import]');
  await page.fill('#login-export', 'invalid');
  await click('#login-transfer [type=submit]');
  assert.equal(await page.inputValue('#login-export'), '');
  assert.ok(!requests.some(r => r.pathname.includes('login/import')));
  const text = JSON.stringify({format: 'coda-login', version: 1, accounts: [
    {id: 'demo:7', provider: 'demo', userID: '7', nickname: 'Demo', credentials: {session: 'private-fixture'}}
  ]});
  await page.fill('#login-export', text);
  const sent = page.waitForResponse(r => r.url().endsWith('/api/secure/login/import'));
  await click('#login-transfer [type=submit]');
  const body = (await sent).request().postDataJSON();
  assert.equal(await page.inputValue('#login-export'), '');
  assert.deepEqual(Object.keys(body).sort(), ['ct', 'iv', 'seq']);
  assert.ok(!JSON.stringify(requests).includes('private-fixture'));
  const decoded = await page.evaluate(([s, env]) => window.CodaCrypto.decryptAesGcmText(
    s.secretKey, env.iv, env.ct, s.deviceId + ':' + env.seq + ':login-import'), [session, body]);
  assert.deepEqual(JSON.parse(decoded), {text});
  await click('#pref-back');
  await click('[data-pref=lyrics]');
  assert.equal(await page.inputValue('[data-setting=tvPureLyricsScale]'), 'Cinema');
  await page.goBack();
  await click('[data-pref=network]');
  await click('[data-setting="network.fakeIp"]');
  await emit({...state, settings: {...settings, stayAwake: true}});
  assert.ok(await page.isChecked('[data-setting="network.fakeIp"]'));
  await click('#pref-network button');
  await click('#pref-back');
  await click('[data-pref=mix]');
  await page.selectOption('[data-setting="automix.bars"]', '16');
  assert.ok(!await page.isVisible('[data-setting="automix.duration"]'));
  await page.clock.fastForward(3800);
  await shot('web-tv-mix');
  await page.emulateMedia({colorScheme: 'dark'});
  await shot('web-tv-mix-dark');
  assert.deepEqual(requests.filter(r => r.pathname === '/api/settings').map(r => r.body),
    [{network: {fakeIp: true}}, {'automix.bars': 16}]);
  await page.setViewportSize({width: 375, height: 740});
  await click('#pref-back');
  await page.waitForSelector('#pref-home');
  await emit({...state, settings, accounts});
  await page.evaluate(() => window.scrollTo(0, 0));
  await shot('mobile-settings-dark');
  await page.emulateMedia({colorScheme: 'light'});
  await shot('mobile-settings-light');
  await click('[data-pref=import]');
  assert.ok(await page.isVisible('#login-export'));
  // The first slide-in frame has the largest offset, even on slow hosts.
  assert.ok(await page.locator('#pref-import').evaluate(el => {
    const animation = el.getAnimations().find(a => a.animationName === 'pref-push');
    if (animation) animation.currentTime = 0;
    return document.documentElement.scrollWidth <= innerWidth;
  }));
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await shot('mobile-login-sync');
});

async function pointerShot(page, name) {
  if (!shots) return;
  await page.clock.runFor(300);
  await page.screenshot({path: path.join(shots, name + '.png'), animations: 'disabled'});
}

test('touch pointer moves continuously, signs actions and yields to directional focus', async t => {
  const {page} = await wsFixture(t, 390, 844);
  await page.click('[data-pointer-mode=touch]');
  await page.waitForSelector('#pointer-pad');
  await pointerShot(page, 'remote-touch');
  const box = await page.locator('#pointer-pad').boundingBox();
  const x = box.x + box.width / 2, y = box.y + box.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  await page.mouse.move(x + 24, y - 18, {steps: 6});
  await page.clock.runFor(50);
  await page.mouse.up();
  await page.mouse.click(x, y);
  await page.dispatchEvent('#pointer-pad', 'wheel', {deltaY: 85});
  await page.clock.runFor(50);
  await page.mouse.down();
  await page.clock.runFor(610);
  await page.mouse.up();
  await page.click('#pointer-center');
  const events = await page.evaluate(() => window.wsSent);
  assert.ok(events.every(e => e.type === 'pointer'));
  assert.deepEqual(events.filter(e => e.action !== 'move').map(e => e.action), ['center','click','scroll','hold','center']);
  assert.ok(events.some(e => e.action === 'move' && e.dx > 0 && e.dy < 0));
  assert.ok(events.some(e => e.action === 'scroll' && e.dy > 0));
  const {createHmac} = require('node:crypto');
  for (const [index, e] of events.entries()) {
    assert.equal(e.seq, index + 1);
    const message = 'POINTER\ntest-connection/' + [e.action,e.dx,e.dy,e.smooth].join('/') + '\n' + e.seq;
    assert.equal(e.sig, createHmac('sha256', Buffer.alloc(32,1)).update(message).digest('base64url'));
  }
  await page.click('#pointer-options');
  await page.locator('#pointer-speed').press('ArrowRight');
  assert.equal(await page.inputValue('#pointer-speed'), '105');
  await pointerShot(page, 'remote-tuning');
  await page.click('#pointer-settings .primary-btn');
  await page.keyboard.press('ArrowDown');
  assert.ok(await page.isVisible('#tv-touchpad'));
  assert.deepEqual(await page.evaluate(() => window.wsSent.slice(-2).map(e => e.action || e.key)), ['hide','down']);
  await page.click('[data-pointer-mode=touch]');
  await page.evaluate(() => window.mockWs.receive({type:'pointer_pause',data:{connection:'test-connection'}}));
  assert.ok(await page.isVisible('#tv-touchpad'));
});

test('phone touch gestures send just one click and two fingers scroll without moving the cursor', async t => {
  const {page} = await wsFixture(t, 390, 844, {hasTouch:true, isMobile:true});
  await page.tap('[data-pointer-mode=touch]');
  await page.tap('#pointer-pad');
  const box = await page.locator('#pointer-pad').boundingBox();
  const x = Math.round(box.x + box.width / 2), y = Math.round(box.y + box.height / 2);
  const cdp = await page.context().newCDPSession(page);
  const touch = (type, fingers) => cdp.send('Input.dispatchTouchEvent', {type, touchPoints:fingers});
  const pair = y => [{id:1, x:x-20, y}, {id:2, x:x+20, y}];
  await touch('touchStart', pair(y));
  await touch('touchMove', pair(y-48));
  await touch('touchEnd', []);
  await page.clock.runFor(100);
  const events = await page.evaluate(() => window.wsSent);
  assert.deepEqual(events.filter(e => e.action !== 'scroll').map(e => e.action), ['center', 'click']);
  assert.ok(events.some(e => e.action === 'scroll' && e.dy > 0));
});

test('HTTP air entry opens only the same host over HTTPS without pairing data and allows touch fallback', async t => {
  const {page} = await wsFixture(t, 375, 740);
  await page.evaluate(data => window.mockWs.receive({type:'state',data}), {...state,system:{httpsPort:41891}});
  await page.click('[data-pointer-mode=air]');
  assert.equal(await page.getAttribute('#pointer-https','href'), 'https://coda.test:41891/');
  await pointerShot(page, 'remote-https');
  await page.click('#pointer-fallback');
  assert.ok(await page.isVisible('#pointer-pad'));
  await page.evaluate(() => window.mockWs.close());
  assert.ok(await page.isVisible('#tv-touchpad'));
});

test('WSS air pointer gates motion on permission and calibration, removes drift and stops on page exit', async t => {
  const {page} = await wsFixture(t, 390, 844, {secure:true, colorScheme:'dark'});
  assert.match(await page.evaluate(() => window.mockWs.url), /^wss:\/\/coda\.test\/api\/ws\?/);
  await page.evaluate(() => {
    window.DeviceMotionEvent = {requestPermission: async () => 'granted'};
    window.turn = (alpha, beta, gamma=0) => window.dispatchEvent(Object.assign(new Event('devicemotion'), {
      rotationRate:{alpha,beta,gamma}, accelerationIncludingGravity:{x:0,y:0,z:9.8}
    }));
  });
  await page.click('[data-pointer-mode=air]');
  const actions = () => page.evaluate(() => window.wsSent.map(e => e.action));
  assert.deepEqual(await actions(), []);
  for (let i = 0; i < 9; i++) {
    await page.clock.runFor(80);
    await page.evaluate(() => window.turn(1.5,0));
  }
  await page.evaluate(() => window.turn(1.8,.2));
  await page.clock.runFor(80);
  assert.deepEqual(await actions(), ['center']);
  await pointerShot(page, 'remote-air');
  await page.evaluate(() => window.turn(-22,6));
  await page.clock.runFor(80);
  assert.ok(await page.evaluate(() => window.wsSent.some(e => e.action === 'move' && e.dx > 0 && e.dy < 0)));
  await page.click('#pointer-center');
  await page.evaluate(() => window.turn(-25,12));
  await page.clock.runFor(100);
  assert.deepEqual(await actions(), ['center','move']);
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  await page.evaluate(() => window.turn(-25,10));
  await page.clock.runFor(100);
  assert.deepEqual(await actions(), ['center','move','hide']);
  await page.evaluate(() => { window.DeviceMotionEvent.requestPermission = async () => 'denied'; });
  await page.click('[data-pointer-mode=air]');
  await page.waitForSelector('#pointer-help[open]');
  assert.match(await page.textContent('#pointer-message'), /权限/);
  await page.click('#pointer-fallback');
  await page.evaluate(() => {
    window.DeviceMotionEvent.requestPermission = async () => {
      window.dispatchEvent(new Event('blur'));
      return 'granted';
    };
  });
  await page.click('[data-pointer-mode=air]');
  await page.clock.runFor(3200);
  assert.match(await page.textContent('#pointer-message'), /陀螺仪/);
  assert.ok(await page.isVisible('#tv-touchpad'));
});
