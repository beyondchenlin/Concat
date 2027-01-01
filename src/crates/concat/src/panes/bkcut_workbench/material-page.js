// SPDX-License-Identifier: AGPL-3.0-or-later
// Snapshot for a user-requested download or toolbar action. No network hooks, cookies, storage or message bridge.
((action,expectedPage) => {
  const page = location.href;
  if (expectedPage && expectedPage !== page) return {page,changed:true};
  const text = (document.body?.innerText || '').slice(0, 1200);
  // Some sites keep a hidden login form mounted even on public author pages.
  const visible = el => {
    const r = el.getBoundingClientRect();
    return r.width>1 && r.height>1 && r.bottom>0 && r.right>0 && r.top<innerHeight && r.left<innerWidth &&
      getComputedStyle(el).visibility === 'visible' && (!el.checkVisibility || el.checkVisibility({opacityProperty:true}));
  };
  const challenge = Array.from(document.querySelectorAll('iframe[src*="captcha"]')).some(visible);
  const password = Array.from(document.querySelectorAll('input[type=password]')).some(visible);
  const profileScan = action === 3 || action === 4;
  const limited = profileScan && /想看更多视频，快去登录|打开抖音看更多内容|登录后查看更多/.test(text);
  if (challenge || password ||
      /人机验证|请完成验证|访问过于频繁|验证后继续|登录后才能|请先登录|This account is private|captcha|login_required|too many requests/i.test(document.title+' '+text))
    return {page, gate:true, anchors:document.links.length, cards:document.querySelectorAll('[data-e2e="user-post-list"] li').length,
      state: challenge ? 'visible-dialog' : (/验证|captcha/i.test(document.title+' '+text) ? 'verification' : 'access')};
  if (profileScan) {
    if (/请完成.{0,6}验证|请拖动滑块|登录后继续|登录后(?:即可)?查看(?!更多)|该用户设置了隐私|Log in to continue/i.test(text))
      return {page,gate:true,state:'access'};
    const feed=document.querySelector('[data-e2e="user-post-list"],.feeds-tab-container,.user-post-list,.user-work-list,.profile-feed,.user-note-list');
    const items = feed ? Array.from(feed.querySelectorAll('a[href]')) : Array.from(document.querySelectorAll('main a[href],article a[href],[role=main] a[href]'));
    const links = (items.length || feed ? items : Array.from(document.links)).filter(a=>{
      if(/(^|\.)douyin\.com$/.test(location.hostname) && !feed && !a.closest('[class*="aweme"],[class*="post-list"]'))return false;
      if(a.closest('aside,nav,footer,[class*="recommend"],[class*="related"]'))return false;
      const card=a.closest('li,section.note-item,.photo-card,.video-card,.feed-card,.work-card');
      const owner=card?.querySelector('a[href*="/profile/"],a[href*="/user/"]');
      return !card?.querySelector('.live-tag') && (!owner || owner===a || owner.pathname.replace(/\/$/,'')===location.pathname.replace(/\/$/,''));
    });
    const dy = /(^|\.)douyin\.com$/.test(location.hostname);
    const cardLink = a => {
      if (dy && a.pathname.replace(/\/$/,'')===location.pathname.replace(/\/$/,'')) {
        const id=new URL(a.href).searchParams.get("modal_id");
        if (/^\d{10,24}$/.test(id||"")) return location.origin+"/video/"+id;
      }
      return a.href;
    };
    let box = links.find(a => /\/(video|note|slides|short-video|explore|discovery\/item|p|reels?)\//.test(cardLink(a)))?.parentElement || feed;
    while (box && !(box.clientHeight>100 && box.scrollHeight>box.clientHeight+4 && /scroll|auto/.test(getComputedStyle(box).overflowY))) box=box.parentElement;
    box ||= document.scrollingElement || document.documentElement;
    const end = box.scrollTop+box.clientHeight >= box.scrollHeight-8 &&
      /没有更多|没有更多作品|已经到底|已到底|到底了|no more (posts|videos|results)/i.test((box.innerText||'').slice(-450));
    if(action===4) {
      if(dy && !feed && !links.some(a=>a.closest('[class*="aweme"],[class*="post-list"]'))) return {page,advanced:false};
      if(limited) return {page,limited,advanced:false};
      const before=box.scrollTop;
      if(!end) box.scrollBy(0,Math.max(180,box.clientHeight*.82));
      return {page,end,advanced:box.scrollTop>before};
    }
    return {page,end,limited,feed:!!feed,cards:feed?.querySelectorAll('li').length||0,anchors:links.length,top:box.scrollTop,height:box.scrollHeight,
      state: /登录后|先登录/.test(text) ? 'login-hint' : /暂无作品|暂无内容|暂无视频/.test(text) ? 'no-posts' : /出错|失败|异常/.test(text)?'error':text.trim()?'rendered':'empty',items:links.slice(-3000).filter(a => a.href.length<4096 && a.getClientRects().length)
        .map(a => [cardLink(a),(a.title||a.innerText||a.querySelector('img')?.alt||'').slice(0,180)])};
  }
  let html = '';
  for (const tag of document.querySelectorAll('title,link[rel=canonical],meta[property^="og:"],script:not([src])')) {
    if (tag.tagName==='SCRIPT' && !/^(?:\s*[\[{])|ROUTER_DATA|INIT_STATE|INITIAL_STATE|__SETUP_SERVER_STATE__|APOLLO_STATE|_sharedData/.test(tag.textContent.slice(0,160)) && tag.id!=='RENDER_DATA') continue;
    if (tag.textContent.length>5000000) continue;
    if (html.length+tag.outerHTML.length>6000000) return null;
    html+=tag.outerHTML;
  }
  if (action === 1) return {page,html};
  const player = (() => {
  const playing = Array.from(document.querySelectorAll('video')).filter(v => {
    const box = v.getBoundingClientRect(), style = getComputedStyle(v);
    return !v.paused && !v.ended && v.readyState >= 2 && box.width > 80 && box.height > 80 &&
      box.bottom > 0 && box.right > 0 && box.left < innerWidth && box.top < innerHeight &&
      style.visibility === 'visible' && style.display !== 'none' && Number(style.opacity) > 0;
  });
  if (playing.length !== 1) return null;
  const v = playing[0], source = v.currentSrc;
  if (!(source.startsWith('https://') || source.startsWith('blob:')) || source.length > 16000 || v.mediaKeys || v.srcObject) return null;
  const owners = new Set();
  for (let node = v; node && node !== document.body; node = node.parentElement) {
    if (node !== v && node.querySelectorAll('video').length !== 1) break;
    for (const key of ['awemeId','photoId','noteId','shortcode']) {
      if (node.dataset[key]) owners.add(node.dataset[key]);
    }
    if (node.matches('article,section,li,[role=listitem]')) break;
  }
  if (owners.size > 1) return null;
  const urls = new Set(Array.from(document.querySelectorAll(
    'meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]'
  ), tag => tag.content).filter(Boolean));
  return {
    page: location.href, source, owner: Array.from(owners)[0] || '',
    canonical: document.querySelector('link[rel="canonical"]')?.href ||
      document.querySelector('meta[property="og:url"]')?.content || '',
    declared: urls.size === 1 ? Array.from(urls)[0] : '',
    width: v.videoWidth, height: v.videoHeight
  };
})();
  return player ? {...player,html} : null;
})