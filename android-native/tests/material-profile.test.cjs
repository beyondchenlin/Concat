// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {runInNewContext} = require('node:vm');
const script = readFileSync(join(__dirname, '../app/src/main/assets/bkcut-material-profile.js'), 'utf8');
const item = (id, cover, userEid = 'creator') => ({
  userEid, likeCount: 5, share_info: 'photoId=' + id, coverUrls: [{url: 'https://img/' + cover + '?a=1'}]
});
const feed = [item('1234567890123456789', 'a'), item('22222', 'b')];
function probe(visible, feeds = feed, innerText = '作品 2') {
  const cards = visible.map(cover => ({
    getClientRects: () => [{}], closest: () => null,
    querySelector: selector => selector === '.like' ? {innerText:'5'} :
      {currentSrc:cover && 'https://img/' + cover + '?b=2'}
  }));
  const body = {innerText, querySelector: () => null, querySelectorAll: () => []};
  return runInNewContext(script, {
    location: new URL('https://c.kuaishou.com/fw/user/creator'),
    document: {...body, body, links:[], title:'',
      querySelectorAll: selector => selector === '.feeds-row .feed-item' ? cards : []},
    window: {INIT_STATE:{profile:{feeds}}}, URLSearchParams, getComputedStyle: () => ({visibility:'visible'})
  });
}
test('partial feed and reordered cards keep exact share IDs even with equal likes', () => {
  const partial = probe(['b']);
  assert.equal(partial.items.length, 1);
  assert.equal(partial.items[0].link, 'https://v.m.chenzhongtech.com/fw/photo/22222');
  const both = probe(['b', 'a']);
  assert.equal(both.items.length, 2);
  assert.ok(both.items[1].link.endsWith('/1234567890123456789'));
});
test('foreign, ambiguous, and mismatched covers do not associate by likes', () => {
  assert.equal(probe(['b'], [item('11111','b','other')]).items.length, 0);
  assert.equal(probe(['a'], [feed[0], item('99999','a')]).items.length, 0);
  assert.equal(probe(['c','d']).items.length, 0);
  assert.equal(probe(['']).items.length, 0);
  assert.equal(probe(['a','']).items.length, 2);
});
test('login gate blocks extraction', () => {
  const result = probe(['a','b'], feed, '请先登录');
  assert.equal(result.gate, 1);
  assert.equal(result.items.length, 0);
});
