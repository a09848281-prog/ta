const CACHE_NAME='tv-static-v3';
const ASSET_PATH=/\/(models|vendor|lang|assets)\//;
const CACHEABLE_DESTINATIONS=new Set(['document','script','style','worker','wasm','font']);

self.addEventListener('install',event=>{
  event.waitUntil(self.skipWaiting());
});
self.addEventListener('activate',event=>{
  event.waitUntil((async()=>{
    const keys=await caches.keys();
    await Promise.all(keys.filter(k=>k.startsWith('tv-static-')&&k!==CACHE_NAME).map(k=>caches.delete(k)));
    await self.clients.claim();
  })());
});
self.addEventListener('fetch',event=>{
  const request=event.request;
  if(request.method!=='GET')return;
  const url=new URL(request.url);
  if(url.origin!==self.location.origin)return;
  const localAsset=ASSET_PATH.test(url.pathname);
  if(!localAsset&&!CACHEABLE_DESTINATIONS.has(request.destination))return;
  event.respondWith((async()=>{
    const cache=await caches.open(CACHE_NAME);
    if(localAsset){
      const cached=await cache.match(request);
      if(cached)return cached;
    }
    try{
      const response=await fetch(request);
      if(response.ok){
        try{await cache.put(request,response.clone());}catch(error){/* storage quota: keep response usable */}
      }
      return response;
    }catch(error){
      const cached=await cache.match(request);
      if(cached)return cached;
      throw error;
    }
  })());
});
self.addEventListener('message',event=>{
  if(event.data?.type==='CLEAR_TYPING_VISION_CACHE'){
    event.waitUntil(caches.delete(CACHE_NAME).then(()=>event.source?.postMessage({type:'CACHE_CLEARED'})));
  }
});
