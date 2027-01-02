(() => {
  const text = document.body?.innerText || '';
  const result = {url: location.href, items: [], author: '', gate:0, end: false,
    rendered: !!text.trim(),login:/登录|Log in|Sign in/i.test(text),anchors:document.links.length,
    cards:document.querySelectorAll('[data-e2e="user-post-list"] li,.photo-card,.video-card,.note-item,.feeds-row .feed-item,main article a[href]').length};
  const challenge = Array.from(document.querySelectorAll('input[type=password],iframe[src*="captcha"]')).some(el => {
    const r=el.getBoundingClientRect();
    return r.width>1 && r.height>1 && r.bottom>0 && r.right>0 && r.top<innerHeight && r.left<innerWidth &&
      getComputedStyle(el).visibility==='visible' && (!el.checkVisibility || el.checkVisibility({opacityProperty:true}));
  });
  window.__materialPostScrollTarget=null;
  if (challenge || /人机验证|请完成.{0,6}验证|请拖动滑块|访问过于频繁|请先登录|登录后继续|登录后(?:即可)?查看(?!更多)|验证后继续|验证码登录|所在地区暂不支持|页面不存在|该用户设置了隐私|This account is private|Log in to continue|登录后才能|too many requests|captcha|login_required/i.test(document.title+' '+text)) {
    result.gate=1;
    return result;
  }
  const info = document.querySelector('[data-e2e="user-info"] h1,.user-nickname,.user-name,.user-info-name,header h2,header h1,.profile-user-name');
  result.author = info?.innerText?.trim().slice(0,100) || '';
  const count = str => (str || '').match(/\d[\d,.]*[万亿wWkKmM]?/)?.[0] || '';
  result.followers = count(document.querySelector('[data-e2e="user-info-fans"],.fans-count,.follower-count')?.innerText);
  const dy = /(^|\.)(ies)?douyin\.com$/.test(location.hostname);
  const ks = /(^|\.)kuaishou\.com$/.test(location.hostname);
  const ig = /(^|\.)instagram\.com$/.test(location.hostname);
  const posts = ig ? document.querySelector('main,[role="main"]') : document.querySelector('[data-e2e="user-post-list"],.feeds-tab-container,.user-post-list,.user-work-list,.profile-feed,.user-note-list,main article');
  const list = posts || document.querySelector('main') || document.body;
  if (!list) return result;
  const unique = new Set();
  // The Kuaishou mobile profile renders divs, not links. Pair the public feed with
  // rendered cards. The numeric photoId loses precision in JS; use the share ID.
  if (location.hostname === 'c.kuaishou.com' && /^\/fw\/user\/[\w-]+\/?$/.test(location.pathname)) {
    const owner = location.pathname.split('/')[3];
    const cards = Array.from(document.querySelectorAll('.feeds-row .feed-item'));
    const heading = document.querySelector('.feed-header')?.innerText || '';
    const countMatch = heading.match(/作品\s*([0-9]+)\s*$/);
    if (countMatch) result.reported = Number(countMatch[1]);
    const coverKey = raw => typeof raw === 'string' && /^https?:\/\//.test(raw) ? raw.split(/[?#]/)[0] : '';
    const rendered = cards.map(card => {
      if (!card.getClientRects().length || getComputedStyle(card).visibility !== 'visible' ||
          card.closest('aside,nav,footer,[class*="recommend"],[class*="related"]')) return null;
      const img = card.querySelector('img');
      return {cover: coverKey(img?.currentSrc) || coverKey(img?.src), likes: card.querySelector('.like')?.innerText?.trim()};
    });
    for (const group of Object.values(window.INIT_STATE || {})) {
      const feed = group?.feeds;
      if (!Array.isArray(feed) || !feed.length) continue;
      const byCover = new Map();
      for (const item of feed) {
        for (const urls of [item?.coverUrls, item?.webpCoverUrls]) {
          if (!Array.isArray(urls)) continue;
          for (const entry of urls) {
            const key = coverKey(entry?.url);
            if (key && byCover.get(key) !== item) byCover.set(key, byCover.has(key) ? null : item);
          }
        }
      }
      // Lazy rendering can leave only part of the feed on screen, in a different order.
      const aligned = feed.length === cards.length && rendered.every((card, i) =>
        !card?.cover || byCover.get(card.cover) === feed[i]);
      for (const [i, card] of rendered.entries()) {
        if (!card) continue;
        const item = card.cover ? byCover.get(card.cover) : aligned && card.likes &&
          card.likes === String(feed[i]?.likeCount) ? feed[i] : null;
        if (item?.userEid !== owner) continue;
        const ids = new URLSearchParams(item.share_info).getAll('photoId');
        if (ids.length !== 1 || !/^[\w-]{5,80}$/.test(ids[0])) continue;
        const path = '/fw/photo/' + ids[0];
        if (unique.has(path)) continue;
        unique.add(path);
        result.author ||= String(item.userName || '').slice(0,100);
        result.items.push({link:'https://v.m.chenzhongtech.com'+path,
          title:String(item.caption || '').slice(0,350), likes:String(item.likeCount ?? ''),
          views:String(item.viewCount ?? '')});
      }
    }
  }
  // The mobile share page can render a public work card without an anchor.
  // Only associate a published item if both its owner and a rendered caption agree.
  if (dy && !posts && text.includes('作品')) {
    const owner = location.pathname.split('/').filter(Boolean).pop();
    const visible = text.replace(/\s+/g,'');
    let remaining=10000;
    const visit = (obj,depth) => {
      if (!obj || typeof obj !== 'object' || depth>12 || --remaining<0) return;
      const id=String(obj.aweme_id || obj.awemeId || '');
      if (/^\d{10,24}$/.test(id)) {
        const who=obj.author || {};
        const cap=String(obj.desc || '').trim();
        if ((who.sec_uid || who.secUid) !== owner || (!obj.video && !obj.images?.length) ||
            cap.length<5 || !visible.includes(cap.replace(/\s+/g,'').slice(0,18))) return;
        const path=(obj.images?.length ? '/note/' : '/video/')+id;
        if (unique.has(path)) return;
        unique.add(path);
        result.author=who.nickname || result.author;
        result.items.push({link:'https://www.douyin.com'+path,title:cap.slice(0,350),cover:obj.images?.[0]?.url_list?.[0] || obj.video?.cover?.url_list?.[0],
          likes:String(obj.statistics?.digg_count ?? ''),views:String(obj.statistics?.play_count || '')});
        return;
      }
      for(const key of Object.keys(obj)) {
        if (remaining<0) break;
        if(!/related|recommend|favorite|likeList/i.test(key)) visit(obj[key],depth+1);
      }
    };
    visit(window._ROUTER_DATA?.loaderData,0);
  }
  for (const a of list.querySelectorAll('a[href]')) {
    if(!a.getClientRects().length || getComputedStyle(a).visibility!=='visible' ||
       a.closest('aside,nav,footer,[class*="recommend"],[class*="related"]')) continue;
    if(dy && !posts && !a.closest('[class*="aweme"],[class*="post-list"]'))continue;
    if(ks && !posts && !a.closest('.photo-card,.profile-view .photo-tab,.profile-view .video-card') && !a.querySelector('.photo-card'))continue;
    const modal=dy&&a.pathname.replace(/\/$/,'')===location.pathname.replace(/\/$/,'') &&
      /^\d{10,24}$/.test(new URL(a.href).searchParams.get('modal_id')||'');
    const path = modal ? '/video/'+new URL(a.href).searchParams.get('modal_id') : a.pathname || '';
    if(!/\/(video|note|slides|short-video|fw\/long-video|photo|explore|discovery\/item|reels?|p|tv)\/[^/]+\/?$/.test(path) &&
       !/^\/user\/profile\/[^/]+\/[a-f0-9]{16,32}\/?$/i.test(path)) continue;
    if(unique.has(path)) continue;
    const card = a.closest('li,section.note-item,.photo-card,.video-card,.feed-card,.work-card') || a;
    const owner = card.querySelector('a[href*="/profile/"],a[href*="/user/"]');
    if(owner && owner!==a && owner.pathname.replace(/\/$/,'')!==location.pathname.replace(/\/$/,''))continue;
    if(card.querySelector('.live-tag'))continue;
    if(ig&&card.closest('article')&&card.closest('article').querySelector('header a[href]')&&
      card.closest('article').querySelector('header a[href]').pathname.replace(/\/$/,'')!==location.pathname.replace(/\/$/,''))continue;
    const lines = (card.innerText || '').split(/\n+/).map(s=>s.trim()).filter(s=>s && s!=='置顶');
    const firstLike = dy && /^\d+(\.\d+)?[万亿]?$/.test(lines[0]) ? lines.shift() : '';
    const cap = card.querySelector('.caption,.title,[data-e2e="user-post-desc"],.desc')?.innerText ||
      (dy && lines.join(' ')) ||
      card.querySelector('img[alt]')?.alt || a.getAttribute('aria-label') || a.innerText || '';
    const metric = selector => count(card.querySelector(selector)?.innerText);
    const views = metric('.play-count,.view-count,[data-e2e="video-play-count"]') ||
      (card.innerText || '').match(/([\d.,]+[万亿wWkKmM]?)\s*(?:次播放|播放量|views\b)/i)?.[1];
    const likes = metric('.like-count,.like-wrapper .count,[data-e2e="like-count"],.like-num') || firstLike;
    unique.add(path);
    const image=a.querySelector('img') || card.querySelector('img');
    const cover=image?.currentSrc || image?.src || '';
    result.items.push({link:a.href,title:cap.slice(0,350),views,likes,
      cover:cover.startsWith('https://') && cover.length<=4096 ? cover : ''});
  }
  if (/想看更多视频，快去登录|打开抖音看更多内容|登录后查看更多/.test(text))result.gate=2;
  const parents=[];
  const first=list.querySelector('a[href*="/video/"],a[href*="modal_id="],a[href*="/note/"],a[href*="/short-video/"],.feeds-row .feed-item');
  for(let el=first?.parentElement;el && el!==list;el=el.parentElement) if(el.clientHeight>100)parents.push(el);
  for(let el=list;el;el=el.parentElement) parents.push(el);
  const target = [...parents,...list.querySelectorAll('[class*="scroll"]')].find(el=>el.scrollHeight>el.clientHeight+30&&/auto|scroll/.test(getComputedStyle(el).overflowY)) || document.scrollingElement;
  result.end = !!target && target.scrollTop+target.clientHeight>=target.scrollHeight-10 &&
    /^(没有更多(?:作品|视频|内容|了)|已到底[了啦]?|已经到底|No more (?:posts|videos))[~。！!]*$/im.test(text);
  result.scroll=Math.round(target?.scrollTop || 0);
  result.height=target?.scrollHeight || 0;
  // Android decides whether this batch has room before advancing the page.
  if(target && !result.end && !result.gate && result.items.length){
    window.__materialPostScrollTarget=target;
    window.__materialPostPage=location.href;
  }
  return result;
})()
