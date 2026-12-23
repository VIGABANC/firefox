const style=document.createElement('style');
style.textContent='ins.adsbygoogle,iframe[id^="google_ads_"],[data-ad-slot],[id^="div-gpt-ad"]{display:none!important}';
document.documentElement.append(style);

// Restricted to the top document. Never send credentials, headers or page text.
const skip='aside,nav,footer,header,[data-ad],[data-ad-slot],[data-sponsored],[data-preroll],[aria-label="Advertisement" i],[role="complementary"]';
const promo=/(^|[\s._/-])(ad|ads|advert|advertisement|adslot|sponsored|promo|preroll|pre-roll|teaser|trailer-preview|banner|recommendations?|related|tracking|pixel)([\s._/-]|$)/i;
function eligible(el){
 if(el.closest(skip)||el.mediaKeys||el.srcObject||el.loop&&el.muted)return false;
 for(let p=el;p;p=p.parentElement){
  if(promo.test(p.id+' '+p.className)||p.hidden||p.getAttribute('aria-hidden')==='true')return false;
  let st=getComputedStyle(p);
  if(st.display==='none'||st.visibility==='hidden'||Number(st.opacity)===0)return false;
 }
 const r=el.getBoundingClientRect();
 if(r.width<90||r.height<16)return false;
 return Boolean(el.closest('main,article,[role=main]'))||
 (!document.querySelector('main,article,[role=main]')&&el.controls&&document.querySelectorAll('video,audio').length===1);
}
function collect(){
 let items=[],seen=new Set();
 for(let el of document.querySelectorAll('video,audio')){
  if(items.length>=30)break;
  if(!eligible(el))continue;
  let formats=[];
  const sources=el.src?[el]:[...el.querySelectorAll('source[src]')];
  if(!sources.length && el.currentSrc)sources.push(el);
  for(let source of sources){
   let url;
   try{url=new URL(source.src||el.currentSrc,location.href)}catch{continue}
   if(url.protocol!=='https:'||url.origin!==location.origin||url.username||url.password||
    url.href.length>2048||promo.test(url.pathname)||seen.has(url.href)||
    !/\.(mp4|m4a|mp3|webm|m3u8|mpd)$/i.test(url.pathname))continue;
   let label=(source.getAttribute('label')||source.dataset.quality||url.pathname.split('.').pop()).slice(0,30);
   formats.push({url:url.href,label});seen.add(url.href);if(formats.length===8)break;
  }
  if(formats.length)items.push({title:(el.title||el.getAttribute('aria-label')||formats[0].url.split('?')[0].split('/').pop()||'Media').slice(0,80),formats});
 }
 while(JSON.stringify(items).length>14000)items.pop();
 return items;
}
let previous='',busy=false,timer;
async function scan(){
 if(busy||document.hidden)return;
 busy=true;
 try{
  const page=location.href;
  const token=await browser.runtime.sendNativeMessage('media',{page,hello:true});
  if(!token||page!==location.href)return;
  let items=collect(),stamp=JSON.stringify([page,token,items]);
  if(stamp===previous)return;
  await browser.runtime.sendNativeMessage('media',{page,token,items});
  previous=stamp;
 }catch{}finally{busy=false}
}
function schedule(){clearTimeout(timer);timer=setTimeout(scan,250)}
new MutationObserver(schedule).observe(document.documentElement,{subtree:true,childList:true,attributes:true,attributeFilter:['src','hidden','class','data-ad','data-preroll']});
for(const key of ['play','loadedmetadata','pageshow','visibilitychange','popstate','emptied'])document.addEventListener(key,schedule,true);
setInterval(scan,2500);schedule();
