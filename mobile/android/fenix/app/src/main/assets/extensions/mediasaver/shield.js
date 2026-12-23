const blocked = /(^|\.)(doubleclick\.net|googlesyndication\.com|googleadservices\.com|adnxs\.com|adsrvr\.org|amazon-adsystem\.com|taboola\.com|outbrain\.com|adservice\.google\.com|imasdk\.googleapis\.com)$/i;
browser.webRequest.onBeforeRequest.addListener(r => {
 if (r.type !== 'main_frame' && blocked.test(new URL(r.url).hostname)) return {cancel:true};
}, {urls:['<all_urls>']}, ['blocking']);
