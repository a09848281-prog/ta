let visionModule=null, tesseractModule=null, ortModule=null;
const BASE = import.meta.env.BASE_URL || '/ta/';
const $ = (id) => document.getElementById(id);
const video = $('video');
const state = {
  hand: null, timer: null, lastFrame: -1, lastTimestamp: 0, previous: new Map(), pendingFlicks:new Map(),
  lastTapTime: -1, lastTapByFinger: new Map(), lastTip: null, audioContext: null, audioSource: null,
  analyser: null, audioData: null, audioSpectrum: null, previousSpectrum: null, audioBase: 0.006, audioFluxBase: 0.004, audioPeak: 0, audioOnsets: [], lastAudioOnsetTime: -1, visualCanvas: null, visualContext: null, ocrChangeScore: 0, lastOcrText: '',
  depth: null, depthMap: null, yolo: null, ocr: null, temporalWeights: null,
  temporalKeys: null, enabled: {hand:false,screen:false,depth:false,ocr:false,audio:false,temporal:true,language:true},
  lastDepthTime: 0, lastDepthVideoTime: -1, lastYoloTime: 0, processing: false, running:false, scanRunning:false, videoFrameCallbackId:null, cancelScan:null, ocrBusy:false, lastOcrVideoTime:-1, modelsReady:false, framesScanned:0, analysisComplete:false, analysisError:null
};
const statusNames = ['layer1','layer2','layer3','layer4','layer5','layer6','layer7'];
function status(id, text, kind='idle') {
  const el = $(id);
  if (!el) return;
  el.textContent = text;
  el.className = 'pill ' + (kind === 'ok' ? 'good' : kind === 'warn' ? 'warn' : '');
}
function progress(text) { $('autoProgress').textContent = text; const simple=$('simpleProgress'); if(simple) simple.textContent=text; }
function getBridge() {
  if (!window.TypingVisionBridge) throw new Error('アプリ本体の初期化が終わっていません。ページを再読み込みしてください。');
  return window.TypingVisionBridge;
}
function localPath(path) { return BASE + path.replace(/^\//,''); }
function chooseDelegate() { return 'CPU'; } // iPad SafariはWebGPU非対応の場合があるため安全側に倒す

async function initHand() {
  if (state.hand) return state.hand;
  visionModule ||= await import('@mediapipe/tasks-vision');
  const {FilesetResolver,HandLandmarker}=visionModule;
  progress('MediaPipe WASMと手ランドマークモデルを読み込み中…');
  const vision = await FilesetResolver.forVisionTasks(localPath('vendor/mediapipe/wasm'));
  const options = {
    baseOptions: { modelAssetPath: localPath('models/hand_landmarker.task'), delegate: chooseDelegate() },
    runningMode: 'VIDEO', numHands: 2, minHandDetectionConfidence: 0.48,
    minHandPresenceConfidence: 0.42, minTrackingConfidence: 0.45
  };
  try {
    state.hand = await HandLandmarker.createFromOptions(vision, options);
  } catch (cpuError) {
    options.baseOptions.delegate = 'GPU';
    try { state.hand = await HandLandmarker.createFromOptions(vision, options); }
    catch (gpuError) { throw new Error('手モデルを初期化できません: ' + cpuError.message); }
  }
  status('layer2','MediaPipe Full · 2手追跡準備済み','ok');
  return state.hand;
}
function fingertipIds() {
  const device = $('device').value || '';
  return device.startsWith('ipad') ? [4,8,12,16,20] : [4];
}
function emitTap(tip, features, id) {
  const t = video.currentTime || 0;
  if (!getBridge().isInsideKeyboard(tip.x,tip.y)) return;
  const previousTap = state.lastTapByFinger.get(id) ?? -Infinity;
  if (t - previousTap < 0.11) return;
  state.lastTapByFinger.set(id,t);
  state.lastTapTime = t;
  state.lastTip = {x:tip.x,y:tip.y,z:tip.z};
  window.dispatchEvent(new CustomEvent('tv:detected-tap', {
    detail: {x:tip.x,y:tip.y,time:t,source:'MediaPipe',features:{...features,fingerKey:id}}
  }));
  const taps=getBridge().getTaps();
  state.pendingFlicks.set(id,{index:taps.length-1,time:t,origin:{x:tip.x,y:tip.y},bestMagnitude:0});
  $('autoTapCount').textContent = String(Number($('autoTapCount').textContent || 0) + 1);
}
function sampleVisualPatch(tip) {
  if(!video.videoWidth||!video.videoHeight)return null;
  if(!state.visualCanvas){
    state.visualCanvas=document.createElement('canvas');
    state.visualCanvas.width=10;state.visualCanvas.height=10;
    state.visualContext=state.visualCanvas.getContext('2d',{willReadFrequently:true});
  }
  const ctx=state.visualContext,sw=24,sh=24;
  const x=Math.max(0,Math.min(video.videoWidth-sw,tip.x*video.videoWidth-sw/2));
  const y=Math.max(0,Math.min(video.videoHeight-sh,tip.y*video.videoHeight-sh/2));
  try{
    ctx.drawImage(video,x,y,sw,sh,0,0,10,10);
    const d=ctx.getImageData(0,0,10,10).data;
    let sum=0;for(let i=0;i<100;i++)sum+=.299*d[i*4]+.587*d[i*4+1]+.114*d[i*4+2];
    return sum/100;
  }catch{return null;}
}

function sampleHands(result, timestampMs) {
  const ids = fingertipIds();
  const active = new Set();
  const hands = result.landmarks || [];
  let depthReference=0;
  if(state.depthMap){
    const quad=getBridge().getCorners?.()||[];
    const refs=quad.map(p=>depthAt(p.x,p.y)).filter(Number.isFinite).sort((a,b)=>a-b);
    if(refs.length)depthReference=refs[Math.floor(refs.length/2)];
    else depthReference=depthAt(.5,.5);
  }
  hands.forEach((landmarks, handIndex) => {
    ids.forEach((tipIndex) => {
      const tip = landmarks[tipIndex];
      if (!tip) return;
      const key = handIndex + ':' + tipIndex;
      active.add(key);
      const patch = sampleVisualPatch(tip);
      const pending=state.pendingFlicks.get(key);
      if(pending){
        const elapsed=(video.currentTime||0)-pending.time;
        if(elapsed>.32){state.pendingFlicks.delete(key);}
        else{
          const vector=getBridge().mapVector?.(pending.origin.x,pending.origin.y,tip.x-pending.origin.x,tip.y-pending.origin.y)||{x:tip.x-pending.origin.x,y:tip.y-pending.origin.y};
          const magnitude=Math.hypot(vector.x,vector.y);
          if(magnitude>pending.bestMagnitude+.003 && magnitude>.012){
            pending.bestMagnitude=magnitude;
            getBridge().setTapFeatures(pending.index,{flickDx:vector.x,flickDy:vector.y,flickMagnitude:magnitude,flickResolved:true});
          }
        }
      }
      const prev = state.previous.get(key);
      if (prev) {
        const dt = Math.max(0.001, (timestampMs - prev.t) / 1000);
        const dx = tip.x - prev.x, dy = tip.y - prev.y, dz = tip.z - prev.z;
        const vx = dx / dt, vy = dy / dt, speed = Math.hypot(vx,vy);
        const decel = prev.speed > 0.22 && speed < Math.max(0.055, prev.speed * 0.28);
        const downwardRelease = prev.vy > 0.16 && vy < Math.max(0.035, prev.vy * 0.25);
              const depthValue = depthAt(tip.x,tip.y);
        const depthDelta = state.depthMap ? Math.min(1,Math.abs(depthValue-depthReference)/(Math.abs(depthReference)+1e-4)) : Math.min(1,Math.abs(dz)*30);
        const depthCue = Math.abs(dz) > 0.0035 || depthDelta > 0.12;
        const uiFlashScore = prev.patch!==null && patch!==null ? Math.min(1,Math.abs(patch-prev.patch)/40) : 0;
        const decelRatio = prev.speed > 1e-4 ? Math.max(0,(prev.speed-speed)/prev.speed) : 0;
        const impactScore = Math.min(1, decelRatio*.65 + Math.min(1,depthDelta*1.5)*.20 + state.audioPeak*.15);
        const likelyTap = (decel || downwardRelease) && prev.speed > 0.14 && decelRatio > 0.48 && tip.y > 0.08 && dt < 0.24;
        const features = {
          normX:tip.x, normY:tip.y, flickDx:dx, flickDy:dy,
          speed:Math.min(1,speed/2), depthDelta,
          uiFlashScore:Math.max(uiFlashScore,state.ocrChangeScore*(video.currentTime-state.lastOcrVideoTime<.55?1:0)), audioPeakScore:state.audioPeak,
          fingerId:tipIndex, handId:handIndex, depthCue:depthCue ? 1 : 0, impactScore
        };
        if (likelyTap) emitTap(tip,features,key);
        state.previous.set(key,{x:tip.x,y:tip.y,z:tip.z,t:timestampMs,vx,vy,speed,patch});
      } else {
        state.previous.set(key,{x:tip.x,y:tip.y,z:tip.z,t:timestampMs,vx:0,vy:0,speed:0,patch});
      }
      state.lastTip = {x:tip.x,y:tip.y,z:tip.z};
    });
  });
  for (const key of state.previous.keys()) if (!active.has(key)) state.previous.delete(key);
  $('handCount').textContent = String(hands.length);
}
async function processFrame(mediaTime=null) {
  if (!state.hand || video.readyState < 2 || state.processing || video.paused || video.ended) return;
  const frameTime = Number.isFinite(mediaTime) ? mediaTime : video.currentTime;
  if (frameTime === state.lastFrame) return;
  state.processing = true;
  try {
    const timestamp = Math.max(performance.now(), state.lastTimestamp + 1);
    const result = state.hand.detectForVideo(video,timestamp);
    state.lastTimestamp = timestamp;
    state.lastFrame = frameTime;
    sampleHands(result,timestamp);
    if (state.depth && video.currentTime-state.lastDepthVideoTime > 0.65) {
      state.lastDepthVideoTime = video.currentTime;
      state.lastDepthTime = timestamp;
      inferDepth(video).catch(e=>{status('layer3','Depth推論失敗','warn');console.warn(e);});
    }
  } catch (error) {
    progress('映像解析エラー: ' + error.message);
  } finally {
    state.processing = false;
  }
}
function schedulePlaybackFrames() {
  if(!state.running || video.paused) return;
  if(typeof video.requestVideoFrameCallback==='function') {
    if(state.videoFrameCallbackId!==null)return;
    state.videoFrameCallbackId=video.requestVideoFrameCallback(onVideoFrame);
  } else if(!state.timer) {
    const fps=Math.min(24,(navigator.hardwareConcurrency||4)<=4?12:20);
    state.timer=setInterval(()=>processFrame().catch(()=>{}),Math.round(1000/fps));
  }
}
function onVideoFrame(now,metadata) {
  state.videoFrameCallbackId=null;
  if(!state.running) return;
  processFrame(metadata?.mediaTime).catch(()=>{});
  schedulePlaybackFrames();
}
async function startAuto() {
  if(!getBridge().hasCorners())throw new Error('自動解析の前に、キーボードの4隅を指定してください。');
  await initHand();
  if(!video || !video.src) throw new Error('先に動画ファイルを読み込んでください。');
  stopAuto();
  state.running=true;
  state.lastFrame=-1;
  if(video.paused) await video.play();
  schedulePlaybackFrames();
  progress('自動追跡中 · 録画フレーム同期 · 動画は端末内で処理');
}
function stopAuto() {
  state.running = false;
  if (state.timer) clearInterval(state.timer);
  state.timer = null;
  if (state.videoFrameCallbackId !== null && typeof video.cancelVideoFrameCallback === 'function') {
    video.cancelVideoFrameCallback(state.videoFrameCallbackId);
  }
  state.videoFrameCallbackId = null;
  progress('自動追跡を停止しました。');
}

async function seekToVideoTime(target) {
  const safeTarget=Math.max(0,Math.min(video.duration||target,target));
  if(Math.abs(video.currentTime-safeTarget)<0.0005){
    await new Promise(resolve=>requestAnimationFrame(()=>resolve()));
    return;
  }
  await new Promise((resolve,reject)=>{
    const timeout=setTimeout(()=>{video.removeEventListener('seeked',done);reject(new Error('フレームシークがタイムアウトしました。'));},5000);
    const done=()=>{clearTimeout(timeout);video.removeEventListener('seeked',done);resolve();};
    video.addEventListener('seeked',done,{once:true});
    video.currentTime=safeTarget;
  });
}
async function scanWholeVideo() {
  if(!video.src||!Number.isFinite(video.duration))throw new Error('動画を先にアップロードしてください。');
  if(!state.modelsReady)throw new Error('AIモデルの準備がまだ終わっていません。');
  if(state.scanRunning)return;
  stopAuto();
  state.scanRunning=true;
  state.cancelScan=()=>{state.scanRunning=false;};
  state.analysisComplete=false;
  $('simpleStart').disabled=true;$('videoFile').disabled=true;
  $('simpleVideoStatus').textContent='解析中…';
  const oldRate=video.playbackRate||1;
  video.currentTime=0;
  video.playbackRate=.25;
  // Start playback synchronously from the user gesture so iPad Safari authorizes it.
  const playbackPromise=video.play();
  const audioPromise=startAudio().catch(error=>{status('layer5','音声解析なし','warn');console.warn(error);});
  try{await playbackPromise;}catch(error){state.scanRunning=false;state.cancelScan=null;$('simpleStart').disabled=!video.src;throw error;}
  if(!state.scanRunning){state.cancelScan=null;return;}
  try{await initHand();}catch(error){state.scanRunning=false;state.cancelScan=null;$('simpleStart').disabled=!video.src;throw error;}
  if(!state.scanRunning){state.cancelScan=null;return;}
  state.analysisComplete=false;
  state.analysisError=null;
  state.framesScanned=0;
  state.previous.clear();
  state.pendingFlicks.clear();
  state.lastTapByFinger.clear();
  state.lastFrame=-1;
  state.lastTimestamp=0;
  state.lastDepthVideoTime=-1;
  state.audioOnsets=[];state.lastAudioOnsetTime=-1;state.ocrChangeScore=0;state.lastOcrText='';
  getBridge().clearTaps?.();
  getBridge().resetAutoTaps();

  // Choose a keyboard layout from the detected screen shape, not a manual setting.
  const portrait=video.videoHeight>video.videoWidth*1.08;
  $('simpleStart').disabled=true;
  $('simpleReset').disabled=false;
  $('simpleResultsButton').disabled=true;
  $('simpleResults').hidden=true;
  progress('映像を確認し、キーボード領域を自動推定しています…');

  const defaultQuad=[{x:.06,y:.36},{x:.94,y:.36},{x:.94,y:.96},{x:.06,y:.96}];
  // Try the whole-device outline first. If it is ambiguous, use the lower screen region.
  if(portrait){
    try{await detectDeviceBox();}catch(error){console.warn('端末外形の自動検出をスキップ:',error.message);}
  }
  if(!state.scanRunning)return;
  let detectedRegion=getBridge().hasCorners();
  if(!detectedRegion){
    try{detectQuadrilateral();detectedRegion=getBridge().hasCorners();}
    catch(error){getBridge().setCorners(defaultQuad);detectedRegion=false;}
  }
  if(!detectedRegion)getBridge().setCorners(defaultQuad);
  const autoQuad=getBridge().getCorners?.()||defaultQuad;
  const screenW=Math.hypot((autoQuad[1].x-autoQuad[0].x)*video.videoWidth,(autoQuad[1].y-autoQuad[0].y)*video.videoHeight);
  const screenH=Math.hypot((autoQuad[3].x-autoQuad[0].x)*video.videoWidth,(autoQuad[3].y-autoQuad[0].y)*video.videoHeight);
  const screenAspect=screenW/Math.max(1,screenH);
  const autoDevice=detectedRegion
    ? (screenAspect<.72?'phone-flick':screenAspect>1.22?'ipad-qwerty-landscape':'ipad-qwerty-portrait')
    : (portrait?'phone-flick':'ipad-qwerty-landscape');
  $('device').value=autoDevice;
  $('device').dispatchEvent(new Event('change'));
  if(detectedRegion){
    // The detector finds the whole device screen. The software keyboard usually occupies its lower portion.
    const lerp=(a,b,t)=>({x:a.x+(b.x-a.x)*t,y:a.y+(b.y-a.y)*t});
    const leftTop=lerp(autoQuad[0],autoQuad[3],.53);
    const rightTop=lerp(autoQuad[1],autoQuad[2],.53);
    getBridge().setCorners([leftTop,rightTop,autoQuad[2],autoQuad[3]]);
  }

  // The model assets are already on-device. Create only one heavy ONNX session at a time.
  if(state.yolo){try{state.yolo.release();}catch{}state.yolo=null;}
  if(state.enabled.depth){
    try{await loadDepthModel();}catch(error){status('layer3','深度モデル利用不可','warn');console.warn(error);}
  }
  if(!state.scanRunning){state.cancelScan=null;return;}
  await audioPromise;
  state.previous.clear();
  state.pendingFlicks.clear();
  state.lastTapByFinger.clear();
  const duration=video.duration;
  await seekToVideoTime(0);
  let playbackForScan=true;
  if(video.paused||video.ended){
    try{await video.play();}catch(error){playbackForScan=false;console.warn('playback scan unavailable, using accurate seek fallback',error);}
  }
  state.lastDepthVideoTime=-1;
  state.lastOcrVideoTime=-1;
  progress('解析中です。映像をゆっくり全フレーム走査しています。');

  const updateStatus=()=>{
    const pct=duration>0?Math.min(100,Math.round(video.currentTime/duration*100)):0;
    progress('動画を解析中… '+pct+'% ／ '+state.framesScanned.toLocaleString()+' フレーム ／ '+$('autoTapCount').textContent+' 打鍵候補');
  };

  const processOneFrame=(mediaTime)=>{
    if(!state.hand||!Number.isFinite(mediaTime))return;
    const stamp=Math.max(mediaTime*1000,state.lastTimestamp+0.01);
    const result=state.hand.detectForVideo(video,stamp);
    state.lastTimestamp=stamp;
    state.lastFrame=mediaTime;
    sampleHands(result,stamp);
    state.framesScanned++;
  };

  const pauseForModel=async(fn)=>{
    const wasPlaying=!video.paused;
    if(wasPlaying)video.pause();
    try{await fn();}finally{if(state.scanRunning&&wasPlaying)await video.play().catch(()=>{});}
  };

  try{
    if(typeof video.requestVideoFrameCallback==='function'&&playbackForScan){
      await new Promise((resolve,reject)=>{
        let finished=false;
        const finish=(error=null)=>{
          if(finished)return;
          finished=true;
          video.removeEventListener('ended',onEnded);
          state.cancelScan=null;
          if(error)reject(error);else resolve();
        };
        state.cancelScan=()=>finish();
        const onEnded=()=>finish();
        video.addEventListener('ended',onEnded,{once:true});
        const onFrame=async(now,metadata)=>{
          if(finished)return;
          if(!state.scanRunning){finish();return;}
          try{
            const mediaTime=Number(metadata?.mediaTime??video.currentTime);
            if(mediaTime>state.lastFrame+.0005){
              processOneFrame(mediaTime);
              if(state.depth && mediaTime-state.lastDepthVideoTime>=1.5){
                state.lastDepthVideoTime=mediaTime;
                await pauseForModel(()=>inferDepth(video));
              }
              if(state.ocr && mediaTime-state.lastOcrVideoTime>=4.0){
                state.lastOcrVideoTime=mediaTime;
                await pauseForModel(()=>runOcr());
              }
              if(state.framesScanned%10===0)updateStatus();
            }
            if(mediaTime>=duration-.025||video.ended){finish();return;}
            if(state.scanRunning)state.videoFrameCallbackId=video.requestVideoFrameCallback(onFrame);
            else finish();
          }catch(error){finish(error);}
        };
        state.videoFrameCallbackId=video.requestVideoFrameCallback(onFrame);
        video.play().catch(finish);
      });
    }else{
      // Compatibility fallback: frame stepping is slower but does not require continuous playback.
      video.pause();
      const fps=30,total=Math.max(1,Math.ceil(duration*fps));
      for(let i=0;i<total&&state.scanRunning;i++){
        const t=Math.min(duration,i/fps);
        await seekToVideoTime(t);
        processOneFrame(t);
        if(state.depth&&t-state.lastDepthVideoTime>=1.5){state.lastDepthVideoTime=t;await inferDepth(video).catch(()=>{});}
        if(i%10===0){updateStatus();await new Promise(resolve=>setTimeout(resolve,0));}
      }
    }
    state.analysisComplete=true;
    video.pause();
    progress('解析完了。 '+$('autoTapCount').textContent+' 回の打鍵候補を検出しました。「結果」を押してください。');
    $('simpleVideoStatus').textContent='解析完了';
    getBridge().renderResults();
    $('simpleResultsButton').disabled=false;
    status('layer2','動画解析完了','ok');
  }catch(error){
    state.analysisError=error.message;
    progress('解析を完了できませんでした: '+error.message);
    console.error(error);
  }finally{
    state.scanRunning=false;
    if(state.videoFrameCallbackId!==null&&typeof video.cancelVideoFrameCallback==='function'){
      try{video.cancelVideoFrameCallback(state.videoFrameCallbackId);}catch{}
    }
    state.videoFrameCallbackId=null;
    state.cancelScan=null;
    video.pause();
    video.playbackRate=oldRate;
    stopAudio();
    state.previous.clear();
    state.pendingFlicks.clear();
    state.lastFrame=-1;
    $('simpleStart').disabled=!state.modelsReady||!video.src;
    $('videoFile').disabled=false;
  }
}

function detectQuadrilateral() {
  if (!video.videoWidth) throw new Error('動画を読み込んでください。');
  const w=200,h=Math.max(90,Math.round(200*video.videoHeight/video.videoWidth));
  const c=document.createElement('canvas');c.width=w;c.height=h;
  const g=c.getContext('2d',{willReadFrequently:true});g.drawImage(video,0,0,w,h);
  const a=g.getImageData(0,0,w,h).data, edges=[];
  for(let y=2;y<h-2;y++)for(let x=2;x<w-2;x++){
    const idx=(y*w+x)*4;
    const lum=(i)=>.299*a[i]+.587*a[i+1]+.114*a[i+2];
    const gx=lum(idx+4)-lum(idx-4), gy=lum(idx+w*4)-lum(idx-w*4);
    const mag=Math.abs(gx)+Math.abs(gy);
    if(mag>92 && x>w*.04 && x<w*.96 && y>h*.08 && y<h*.98)edges.push({x,y});
  }
  if(edges.length<40)throw new Error('画面の輪郭を十分に検出できません。4隅を手動指定してください。');
  const extrema=[
    edges.reduce((a,p)=>p.x+p.y<a.x+a.y?p:a),
    edges.reduce((a,p)=>p.x-p.y>a.x-a.y?p:a),
    edges.reduce((a,p)=>p.x+p.y>a.x+a.y?p:a),
    edges.reduce((a,p)=>p.x-p.y<a.x-a.y?p:a)
  ];
  const quad=extrema.map(p=>({x:p.x/w,y:p.y/h}));
  const area=Math.abs(quad.reduce((s,p,i)=>s+p.x*quad[(i+1)%4].y-quad[(i+1)%4].x*p.y,0))/2;
  if(area<0.08)throw new Error('画面らしい四角形を検出できませんでした。照明を調整するか手動指定してください。');
  getBridge().setCorners(quad);
  status('layer1','輪郭候補を検出 · 要確認','warn');
  progress('輪郭候補を映像に重ねました。キー領域に合うよう4隅を確認してください。');
}

async function getOrt() {
  ortModule ||= await import('onnxruntime-web/wasm');
  ortModule.env.wasm.numThreads = 1;
  state.ort=ortModule;
  return ortModule;
}
function imageTensor(source,size,mean=[.485,.456,.406],std=[.229,.224,.225]) {
  const c=document.createElement('canvas');c.width=size;c.height=size;
  const g=c.getContext('2d',{willReadFrequently:true});g.drawImage(source,0,0,size,size);
  const im=g.getImageData(0,0,size,size).data, data=new Float32Array(3*size*size);
  for(let i=0;i<size*size;i++){
    data[i]=(im[i*4]/255-mean[0])/std[0];
    data[size*size+i]=(im[i*4+1]/255-mean[1])/std[1];
    data[2*size*size+i]=(im[i*4+2]/255-mean[2])/std[2];
  }
  return new state.ort.Tensor('float32',data,[1,3,size,size]);
}
async function loadCompressedModel(path) {
  if (!('DecompressionStream' in window)) {
    throw new Error('このブラウザはgzipモデル展開に対応していません。Safariを更新するか、.onnxファイルをカスタムモデルとして読み込んでください。');
  }
  const response = await fetch(path, { credentials: 'same-origin' });
  if (!response.ok) throw new Error('モデル取得に失敗しました: HTTP ' + response.status);
  const compressed = await response.arrayBuffer();
  const stream = new Blob([compressed]).stream().pipeThrough(new DecompressionStream('gzip'));
  return new Uint8Array(await new Response(stream).arrayBuffer());
}

function staticDimension(value,fallback){const n=Number(value);return Number.isFinite(n)&&n>0?n:fallback;}
async function loadDepthModel(file=null) {
  if(state.depth)return state.depth;
  progress('Depth Anything V2 Smallを展開・ロード中（メモリに注意）…');
  const runtime=await getOrt();
  const modelData=file?new Uint8Array(await file.arrayBuffer()):await loadCompressedModel(localPath('models/depth-anything-v2-small-quantized.onnx.gz'));
  state.depth=await runtime.InferenceSession.create(modelData,{executionProviders:['wasm'],graphOptimizationLevel:'all'});
  status('layer3','Depth Anything V2 Small · 読込済み','ok');
  return state.depth;
}
async function inferDepth(source) {
  if(!state.depth)return null;
  const runtime=await getOrt(),name=state.depth.inputNames[0],meta=state.depth.inputMetadata?.[name];
  const dims=meta?.dimensions||[1,3,518,518];
  const size=staticDimension(dims[dims.length-1],518);
  const input=imageTensor(source,size);
  const out=await state.depth.run({[name]:input});
  const key=state.depth.outputNames[0],tensor=out[key];
  state.depthMap={data:tensor.data,dims:tensor.dims,time:video.currentTime};
  return state.depthMap;
}
function depthAt(x,y) {
  if(!state.depthMap)return 0;
  const dims=state.depthMap.dims, h=dims[dims.length-2],w=dims[dims.length-1];
  if(!w||!h)return 0;
  const xx=Math.max(0,Math.min(w-1,Math.round(x*(w-1)))),yy=Math.max(0,Math.min(h-1,Math.round(y*(h-1))));
  return Number(state.depthMap.data[yy*w+xx])||0;
}

function imageTensorRect(source,width,height,mean=[0,0,0],std=[1,1,1]) {
  const c=document.createElement('canvas');c.width=width;c.height=height;
  const g=c.getContext('2d',{willReadFrequently:true});g.drawImage(source,0,0,width,height);
  const im=g.getImageData(0,0,width,height).data, area=width*height, data=new Float32Array(3*area);
  for(let i=0;i<area;i++){
    data[i]=(im[i*4]/255-mean[0])/std[0];
    data[area+i]=(im[i*4+1]/255-mean[1])/std[1];
    data[2*area+i]=(im[i*4+2]/255-mean[2])/std[2];
  }
  return new state.ort.Tensor('float32',data,[1,3,height,width]);
}

async function loadYolo() {
  if(state.yolo)return state.yolo;
  progress('YOLOv8n-seg ONNXを読み込み中…');
  const modelData=await loadCompressedModel(localPath('models/yolov8n-seg.onnx.gz'));
  const runtime=await getOrt();
  state.yolo=await runtime.InferenceSession.create(modelData,{executionProviders:['wasm'],graphOptimizationLevel:'all'});
  status('layer1','YOLOv8n-seg · 読込済み','ok');
  return state.yolo;
}
async function detectDeviceBox() {
  if(!video.videoWidth)throw new Error('動画を先に読み込んでください。');
  const session=await loadYolo(),name=session.inputNames[0],dims=session.inputMetadata?.[name]?.dimensions||[1,3,480,640],height=staticDimension(dims.at(-2),640),width=staticDimension(dims.at(-1),640);
  const tensor=imageTensorRect(video,width,height,[0,0,0],[1,1,1]);
  const out=await session.run({[name]:tensor}),pred=out[session.outputNames[0]];
  const shape=pred.dims,channelsFirst=shape.length===3 && shape[1]<shape[2];
  const channels=channelsFirst?shape[1]:shape[2],anchors=channelsFirst?shape[2]:shape[1];
  const at=(c,a)=>channelsFirst?pred.data[c*anchors+a]:pred.data[a*channels+c];
  let best=null;
  // COCO class 67 = cell phone. Confidence is class probability in YOLOv8 raw output.
  for(let a=0;a<anchors;a++){
    const score=at(4+67,a);
    if(score<0.18)continue;
    const cx=at(0,a),cy=at(1,a),bw=at(2,a),bh=at(3,a);
    if(!best||score>best.score)best={score,cx,cy,bw,bh};
  }
  if(!best)throw new Error('YOLOはCOCOのcell phoneクラスを見つけませんでした。iPadや斜め映像では手動4隅指定を使ってください。');
  const x0=Math.max(0,(best.cx-best.bw/2)/width),y0=Math.max(0,(best.cy-best.bh/2)/height);
  const x1=Math.min(1,(best.cx+best.bw/2)/width),y1=Math.min(1,(best.cy+best.bh/2)/height);
  getBridge().setCorners([{x:x0,y:y0},{x:x1,y:y0},{x:x1,y:y1},{x:x0,y:y1}]);
  status('layer1','端末候補検出 '+(best.score*100).toFixed(0)+'% · 要キー領域調整','warn');
  progress('端末外形を検出しました。端末外形とキーボード領域は異なるため、枠の微調整をしてください。');
}

async function loadOcr() {
  if(state.ocr)return state.ocr;
  progress('Tesseract eng+jpnのWASMと辞書を読み込み中…');
  tesseractModule ||= await import('tesseract.js');
  state.ocr=await tesseractModule.createWorker('eng+jpn',1,{
    workerPath:localPath('vendor/tesseract/worker.min.js'),
    langPath:localPath('lang'),
    corePath:localPath('vendor/tesseract/'),
    gzip:false,
    logger:m=>{if(m.status)progress('OCR: '+m.status+' '+Math.round((m.progress||0)*100)+'%');}
  });
  status('layer4','Tesseract · eng+jpn読込済み','ok');
  return state.ocr;
}
async function runOcr() {
  if(!video.videoWidth)throw new Error('動画を先に読み込んでください。');
  const worker=await loadOcr();
  const c=document.createElement('canvas'),maxW=1280,scale=Math.min(1,maxW/video.videoWidth);
  c.width=Math.round(video.videoWidth*scale);c.height=Math.round(video.videoHeight*scale);
  c.getContext('2d').drawImage(video,0,0,c.width,c.height);
  const quad=getBridge().getCorners?.()||[];
  if(quad.length===4){
    const xs=quad.map(p=>p.x*video.videoWidth),ys=quad.map(p=>p.y*video.videoHeight);
    const x=Math.max(0,Math.min(...xs)),y=Math.max(0,Math.min(...ys));
    const w=Math.max(1,Math.min(video.videoWidth-x,Math.max(...xs)-x));
    const h=Math.max(1,Math.min(video.videoHeight-y,Math.max(...ys)-y));
    c.width=Math.max(1,Math.round(w*scale));c.height=Math.max(1,Math.round(h*scale));
    c.getContext('2d').drawImage(video,x,y,w,h,0,0,c.width,c.height);
  }
  const result=await worker.recognize(c);
  const text=(result.data.text||'').trim();
  const previous=state.lastOcrText||'';
  state.ocrChangeScore=previous&&text?Math.min(1,levenshtein(previous,text)/Math.max(previous.length,text.length,1)):0;
  state.lastOcrText=text;state.lastOcrVideoTime=video.currentTime;
  $('ocrOutput').textContent=text||'文字を検出できませんでした。';
  status('layer4','OCR完了','ok');
  return text;
}

async function startAudio() {
  if(state.analyser){await state.audioContext?.resume?.();return;}
  if(!video.src)throw new Error('動画を先に読み込んでください。');
  const Ctx=window.AudioContext||window.webkitAudioContext;
  if(!Ctx)throw new Error('Web Audio APIが利用できません。');
  if(!state.audioContext)state.audioContext=new Ctx();
  // Keep one MediaElementAudioSourceNode for the lifetime of this video element.
  if(!state.audioSource)state.audioSource=state.audioContext.createMediaElementSource(video);
  state.analyser=state.audioContext.createAnalyser();
  state.analyser.fftSize=2048;
  state.analyser.smoothingTimeConstant=0;
  state.audioData=new Float32Array(state.analyser.fftSize);
  state.audioSpectrum=new Float32Array(state.analyser.frequencyBinCount);
  state.previousSpectrum=new Float32Array(state.analyser.frequencyBinCount);
  state.audioSource.connect(state.analyser);
  state.analyser.connect(state.audioContext.destination);
  await state.audioContext.resume();
  status('layer5','RMS + spectral flux · 解析中','ok');
  const tick=()=>{
    if(!state.analyser)return;
    state.analyser.getFloatTimeDomainData(state.audioData);
    state.analyser.getFloatFrequencyData(state.audioSpectrum);
    let sq=0;for(const v of state.audioData)sq+=v*v;
    const rms=Math.sqrt(sq/state.audioData.length);
    let flux=0;
    for(let i=0;i<state.audioSpectrum.length;i++){
      const db=state.audioSpectrum[i];
      const mag=Number.isFinite(db)?Math.pow(10,db/20):0;
      const previous=state.previousSpectrum[i];
      if(mag>previous)flux+=mag-previous;
      state.previousSpectrum[i]=mag;
    }
    flux/=Math.max(1,state.audioSpectrum.length);
    const rmsThreshold=Math.max(.009,state.audioBase*2.5);
    const fluxThreshold=Math.max(.0018,state.audioFluxBase*2.8);
    const rmsScore=Math.min(1,rms/(rmsThreshold*2));
    const fluxScore=Math.min(1,flux/(fluxThreshold*2));
    state.audioPeak=Math.max(rmsScore,fluxScore);
    const t=video.currentTime||0;
    if(rms<rmsThreshold*1.5)state.audioBase=state.audioBase*.985+rms*.015;
    if(flux<fluxThreshold*1.5)state.audioFluxBase=state.audioFluxBase*.985+flux*.015;
    if(rms>rmsThreshold && flux>fluxThreshold && t-state.lastAudioOnsetTime>.09){
      state.lastAudioOnsetTime=t;
      const onset={time:t,score:Math.min(1,.45*rmsScore+.55*fluxScore)};
      state.audioOnsets.push(onset);
      state.audioOnsets=state.audioOnsets.filter(x=>t-x.time<1.2);
      window.dispatchEvent(new CustomEvent('tv:audio-peak',{detail:onset}));
    }
    requestAnimationFrame(tick);
  };
  requestAnimationFrame(tick);
}
function stopAudio() {
  if(state.analyser){
    try{state.audioSource?.disconnect?.();state.analyser.disconnect();}catch{}
  }
  state.analyser=null;state.audioData=null;state.audioSpectrum=null;state.previousSpectrum=null;
  state.audioContext?.suspend?.().catch(()=>{});
  status('layer5','音響解析停止','idle');
}

function romajiToKana(input) {
  const map = {
    kya:'きゃ',kyu:'きゅ',kyo:'きょ',sha:'しゃ',shu:'しゅ',sho:'しょ',cha:'ちゃ',chu:'ちゅ',cho:'ちょ',
    nya:'にゃ',nyu:'にゅ',nyo:'にょ',hya:'ひゃ',hyu:'ひゅ',hyo:'ひょ',mya:'みゃ',myu:'みゅ',myo:'みょ',
    rya:'りゃ',ryu:'りゅ',ryo:'りょ',gya:'ぎゃ',gyu:'ぎゅ',gyo:'ぎょ',ja:'じゃ',ju:'じゅ',jo:'じょ',
    bya:'びゃ',byu:'びゅ',byo:'びょ',pya:'ぴゃ',pyu:'ぴゅ',pyo:'ぴょ',
    shi:'し',chi:'ち',tsu:'つ',fu:'ふ',ji:'じ',si:'し',ti:'ち',tu:'つ',hu:'ふ',zi:'じ',
    ka:'か',ki:'き',ku:'く',ke:'け',ko:'こ',sa:'さ',su:'す',se:'せ',so:'そ',ta:'た',te:'て',to:'と',
    na:'な',ni:'に',nu:'ぬ',ne:'ね',no:'の',ha:'は',hi:'ひ',he:'へ',ho:'ほ',ma:'ま',mi:'み',mu:'む',me:'め',mo:'も',
    ya:'や',yu:'ゆ',yo:'よ',ra:'ら',ri:'り',ru:'る',re:'れ',ro:'ろ',wa:'わ',wo:'を',ga:'が',gi:'ぎ',gu:'ぐ',ge:'げ',go:'ご',
    za:'ざ',zu:'ず',ze:'ぜ',zo:'ぞ',da:'だ',de:'で',do:'ど',ba:'ば',bi:'び',bu:'ぶ',be:'べ',bo:'ぼ',
    pa:'ぱ',pi:'ぴ',pu:'ぷ',pe:'ぺ',po:'ぽ',a:'あ',i:'い',u:'う',e:'え',o:'お',
    nn:'ん',n:'ん','-':'ー'
  };
  const keys=Object.keys(map).sort((a,b)=>b.length-a.length);
  let out='',i=0,s=String(input||'').toLowerCase();
  while(i<s.length){
    if(i+1<s.length && s[i]===s[i+1] && !'aiueon'.includes(s[i])){out+='っ';i++;continue;}
    if(s[i]==='n' && i+1<s.length && !'aiueoyn'.includes(s[i+1])){out+='ん';i++;continue;}
    const key=keys.find(k=>s.startsWith(k,i));
    if(key){out+=map[key];i+=key.length;}else{i++;}
  }
  return out;
}
function levenshtein(a,b) {
  const row=Array.from({length:b.length+1},(_,i)=>i);
  for(let i=1;i<=a.length;i++){let prev=row[0];row[0]=i;for(let j=1;j<=b.length;j++){const old=row[j];row[j]=Math.min(row[j]+1,row[j-1]+1,prev+(a[i-1]===b[j-1]?0:1));prev=old;}}
  return row[b.length];
}
function ngramScore(input,word) {
  if(!input||!word)return 0;
  let score=word.startsWith(input)?8:word.includes(input)?4:0;
  for(let n=1;n<=3;n++){
    const grams=new Set();
    for(let i=Math.max(0,input.length-12);i+n<=input.length;i++)grams.add(input.slice(i,i+n));
    for(let i=0;i+n<=word.length;i++)if(grams.has(word.slice(i,i+n)))score+=n*.22;
  }
  score-=levenshtein(input.slice(-Math.min(input.length,10)),word.slice(0,Math.min(input.length,10)))*.18;
  return score;
}
function languageSuggestions() {
  const bridge=getBridge(),taps=bridge.getTaps();
  const input=taps.map(t=>t.groundTruth||t.candidates?.[0]?.char||'').join('').toLowerCase();
  if(!state.enabled.language){$('ngramOutput').textContent='文脈候補はOFFです。設定をONにしてください。';return;}
  if(!input){$('ngramOutput').textContent='入力候補がありません。打鍵候補または正解ラベルを記録してください。';return;}
  const isJapanese=$('language').value==='ja';
  if(isJapanese){
    const kana=/[ぁ-んァ-ヶ]/.test(input)?input:romajiToKana(input);
    const words=['こんにちは','ありがとう','おはよう','こんばんは','すみません','お願いします','おねがい','にほんご','えいご','きょう','あした','きのう','でんわ','すまほ','きーぼーど','しゃしん','どうが','かめら','せってい','じょうほう','じかん','てすと','たいぴんぐ','あいぱっど','あいふぉん','がめん','もじ','入力','文字','映像','画面'];
    const scored=words.map(word=>({word,score:ngramScore(kana,word)})).sort((a,b)=>b.score-a.score).slice(0,6);
    $('ngramOutput').textContent='ローマ字: '+input+' → かな: '+(kana||'（変換途中）')+'\n候補: '+scored.map(x=>x.word).join(' · ')+'\n※内蔵ローカル語彙による補助候補です。';
  } else {
    const words=['the','that','this','there','their','hello','help','world','phone','keyboard','typing','test','time','good','great','thanks','thank','you','your','what','when','where','which','with','from','have','will','would','could','please','apple','ipad','iphone','camera','video','computer','screen','key','quick','brown','fox','jump','over','about','after','again','because','before','between','make','work','want','need','like','see','look','how','are','is','was','to','of','in','on','and','for','not','can','do','my','we','it','as','at','be'];
    const scored=words.map(word=>({word,score:ngramScore(input,word)})).sort((a,b)=>b.score-a.score).slice(0,6);
    $('ngramOutput').textContent='入力: '+input+'\n候補: '+scored.map(x=>x.word).join(' · ')+'\n※内蔵ローカル語彙による補助候補です。';
  }
}
function vectorFor(tap) {
  const p=tap.correctedCoord||tap.rawCoord||{x:.5,y:.5};
  const f=tap.features||{};
  return [p.x,p.y,Number(f.flickDx)||0,Number(f.flickDy)||0,Number(f.depthDelta)||0,Number(f.uiFlashScore)||0,Number(f.audioPeakScore)||0,Number(f.impactScore)||0,Number(f.speed)||0,(Number(f.fingerId)||0)/20,(Number(f.handId)||0),$('language').value==='ja'?1:0,1];
}
function softmax(v) {
  const mx=Math.max(...v),e=v.map(x=>Math.exp(x-mx)),s=e.reduce((a,b)=>a+b,0)||1;
  return e.map(x=>x/s);
}
function trainTemporal() {
  const bridge=getBridge(),taps=bridge.getTaps(),keys=bridge.getCurrentKeys();
  const samples=taps.filter(t=>t.groundTruth&&keys.some(k=>k.c===t.groundTruth));
  if(samples.length<3)throw new Error('時系列補正には正解ラベルが3件以上必要です。');
  const C=keys.length,D=13,previous=bridge.getTemporalState?.(),weights=(previous?.weights&&previous.weights[0]?.length===D&&JSON.stringify(previous.keys)===JSON.stringify(keys.map(k=>k.c)))?previous.weights.map(row=>row.slice()):Array.from({length:C},()=>Array(D).fill(0));
  let history=[];
  for(let epoch=0;epoch<40;epoch++){
    let loss=0,correct=0;
    for(const t of samples){
      const x=vectorFor(t),y=keys.findIndex(k=>k.c===t.groundTruth),p=softmax(weights.map(row=>row.reduce((s,w,i)=>s+w*x[i],0)));
      loss-=Math.log(Math.max(1e-8,p[y]));if(p.indexOf(Math.max(...p))===y)correct++;
      for(let c=0;c<C;c++){const err=p[c]-(c===y?1:0);for(let j=0;j<D;j++)weights[c][j]-=.045*(err*x[j]+(j===D-1?0:.001*weights[c][j]));}
    }
    history.push({loss:loss/samples.length,accuracy:correct/samples.length});
  }
  state.temporalWeights=weights;state.temporalKeys=keys.map(k=>k.c);bridge.setTemporalState({weights,keys:state.temporalKeys});
  const temporalOutput=taps.map(t=>softmax(weights.map(row=>row.reduce((s,w,j)=>s+w*vectorFor(t)[j],0))));
  bridge.setTemporalBatch(temporalOutput);
  $('temporalStatus').textContent='学習済み · '+samples.length+'ラベル · 40 epoch';
  $('temporalOutput').textContent='最終Loss '+history.at(-1).loss.toFixed(3)+' / Accuracy '+(history.at(-1).accuracy*100).toFixed(1)+'%';
  status('layer6','個人データで学習済み','ok');
  drawTemporal(history);
}
function drawTemporal(history) {
  const c=$('temporalChart'),g=c.getContext('2d'),w=c.width,h=c.height;
  g.clearRect(0,0,w,h);g.fillStyle='#0b1523';g.fillRect(0,0,w,h);
  if(!history.length)return;
  const max=Math.max(...history.map(x=>x.loss),.01);
  const draw=(key,color,maxV)=>{g.strokeStyle=color;g.lineWidth=3;g.beginPath();history.forEach((v,i)=>{const x=20+(w-40)*i/Math.max(1,history.length-1),y=h-20-(h-40)*v[key]/maxV;if(i===0)g.moveTo(x,y);else g.lineTo(x,y);});g.stroke();};
  draw('loss','#38bdf8',max);draw('accuracy','#34d399',1);
}
async function initializeAll() {
  await initHand();
  status('layer7','ローカル辞書 / N-gram準備済み','ok');
  status('layer5','Web Audio準備済み','warn');
  status('layer1','YOLO / 輪郭検出を必要時ロード','warn');
  status('layer3','Depthモデルを必要時ロード','warn');
  status('layer4','OCR辞書を必要時ロード','warn');
  status('layer6','ラベル蓄積待ち','warn');
  progress('基本モデルを準備しました。自動解析ボタンで動画内の指先軌跡を追跡します。');
}

const MODEL_ASSETS=[
  'models/hand_landmarker.task',
  'models/yolov8n-seg.onnx.gz',
  'models/depth-anything-v2-small-quantized.onnx.gz',
  'lang/eng.traineddata','lang/jpn.traineddata',
  'vendor/mediapipe/wasm/vision_wasm_internal.js',
  'vendor/mediapipe/wasm/vision_wasm_internal.wasm',
  'vendor/tesseract/worker.min.js',
  'vendor/tesseract/tesseract-core-simd-lstm.wasm.js',
  'vendor/tesseract/tesseract-core-simd-lstm.wasm'
];
async function registerLocalCache() {
  const total=MODEL_ASSETS.length;
  try{
    if('serviceWorker' in navigator){
      await navigator.serviceWorker.register(localPath('sw.js'),{scope:BASE});
      await navigator.serviceWorker.ready;
    }
    const cache=('caches' in window)?await caches.open('tv-static-v2'):null;
    for(let i=0;i<MODEL_ASSETS.length;i++){
      const path=MODEL_ASSETS[i],url=localPath(path);
      let cached=cache?await cache.match(url):null;
      if(!cached){
        progress('AIモデルをダウンロード中… '+(i+1)+' / '+total+'\n'+path);
        const response=await fetch(url,{credentials:'same-origin'});
        if(!response.ok)throw new Error(path+' の読み込みに失敗しました（HTTP '+response.status+'）');
        if(cache){try{await cache.put(url,response.clone());}catch(cacheError){console.warn('model cache write skipped:',path,cacheError);}}
      }
      progress('AIモデルを準備中… '+(i+1)+' / '+total);
    }
    // Load all engine code once so the first Start press does not wait for JS chunks.
    visionModule ||= await import('@mediapipe/tasks-vision');
    tesseractModule ||= await import('tesseract.js');
    await getOrt();
    progress('手指追跡モデルを初期化しています…');
    await initHand();
    progress('日本語・英語OCRモデルを初期化しています…');
    await loadOcr();
    state.enabled.hand=true;
    state.enabled.depth=true;
    state.enabled.ocr=true;
    state.enabled.audio=true;
    state.modelsReady=true;
    $('simpleVideoStatus').textContent='AIモデル準備完了';
    progress('準備完了。動画をアップロードして「スタート」を押してください。');
    $('simpleStart').disabled=!video.src;
    status('layer7','全モデルのデータを準備済み','ok');
  }catch(error){
    state.modelsReady=false;
    progress('モデル準備エラー: '+error.message+'。ページを再読み込みして再試行してください。');
    $('simpleVideoStatus').textContent='モデル準備エラー';
    console.error(error);
  }
}

function bind() {
  $('simpleStart').addEventListener('click',()=>{
    if(!state.modelsReady){progress('AIモデルを準備しています。完了までお待ちください。');return;}
    scanWholeVideo().catch(error=>{state.scanRunning=false;state.cancelScan=null;stopAudio();$('simpleStart').disabled=!video.src;progress('解析エラー: '+error.message);});
  });
  $('simpleReset').addEventListener('click',()=>{
    state.scanRunning=false;state.cancelScan?.();stopAuto();$('videoFile').disabled=false;
    stopAudio();
    if(state.depth){try{state.depth.release();}catch{}state.depth=null;state.depthMap=null;}
    if(state.yolo){try{state.yolo.release();}catch{}state.yolo=null;}
    state.previous.clear();state.pendingFlicks.clear();state.lastTapByFinger.clear();
    getBridge().resetProject();
    progress(state.modelsReady?'リセットしました。新しい動画をアップロードしてください。':'AIモデルを準備しています。');
    $('simpleVideoStatus').textContent=state.modelsReady?'準備完了':'準備中…';
  });
  $('simpleResultsButton').addEventListener('click',()=>{
    if(!state.analysisComplete)return;
    getBridge().renderResults();
    $('simpleResults').hidden=false;
    $('simpleResults').scrollIntoView({behavior:'smooth',block:'start'});
  });
  window.addEventListener('tv:video-ready',()=>{
    $('simpleStart').disabled=!state.modelsReady;
    $('simpleReset').disabled=false;
    $('simpleFileName').textContent=$('videoFile').files?.[0]?.name||'動画を選択済み';
  });
  window.addEventListener('tv:video-changed',()=>{
    if(state.scanRunning){state.scanRunning=false;state.cancelScan?.();stopAuto();stopAudio();}
    state.analysisComplete=false;state.analysisError=null;
    state.previous.clear();state.pendingFlicks.clear();state.lastTapByFinger.clear();
    $('simpleResults').hidden=true;$('simpleResults').innerHTML='';
    $('simpleResultsButton').disabled=true;$('simpleStart').disabled=!state.modelsReady;
    $('simpleReset').disabled=false;
    $('simpleFileName').textContent=$('videoFile').files?.[0]?.name||'動画を読み込み中…';
  });
  $('initAi').addEventListener('click',()=>initializeAll().catch(e=>{progress(e.message);status('layer2','初期化失敗','warn');}));
  $('toggleHand').addEventListener('change',e=>{
    state.enabled.hand=e.target.checked;
    if(state.enabled.hand){initHand().catch(err=>{e.target.checked=false;state.enabled.hand=false;progress(err.message);});}
    else{stopAuto();state.hand?.close?.();state.hand=null;state.previous.clear();state.lastTapByFinger.clear();status('layer2','手追跡停止','idle');}
  });
  $('toggleYolo').addEventListener('change',e=>{
    state.enabled.screen=e.target.checked;
    if(state.enabled.screen)loadYolo().catch(err=>{e.target.checked=false;state.enabled.screen=false;progress(err.message);});
    else{state.yolo?.release?.();state.yolo=null;status('layer1','YOLO未ロード','idle');}
  });
  $('toggleDepth').addEventListener('change',e=>{
    state.enabled.depth=e.target.checked;
    if(state.enabled.depth)loadDepthModel().catch(err=>{e.target.checked=false;state.enabled.depth=false;progress(err.message);});
    else{state.depth?.release?.();state.depth=null;state.depthMap=null;status('layer3','Depth未ロード','idle');}
  });
  $('toggleOcr').addEventListener('change',e=>{
    state.enabled.ocr=e.target.checked;
    if(state.enabled.ocr)loadOcr().catch(err=>{e.target.checked=false;state.enabled.ocr=false;progress(err.message);});
    else{state.ocr?.terminate?.().catch(()=>{});state.ocr=null;status('layer4','OCR未ロード','idle');}
  });
  $('toggleAudio').addEventListener('change',e=>{
    state.enabled.audio=e.target.checked;
    if(state.enabled.audio)startAudio().catch(err=>{e.target.checked=false;state.enabled.audio=false;progress(err.message);});
    else stopAudio();
  });
  $('toggleTemporal').addEventListener('change',e=>{
    state.enabled.temporal=e.target.checked;
    getBridge().setTemporalEnabled(state.enabled.temporal);
  });
  $('toggleLanguage').addEventListener('change',e=>{
    state.enabled.language=e.target.checked;
    status('layer7',state.enabled.language?'ローカル候補ON':'文脈候補OFF',state.enabled.language?'ok':'idle');
    if(state.enabled.language)languageSuggestions();
  });
  window.addEventListener('tv:profile-toggles',event=>{
    for(const [key,id] of Object.entries({hand:'toggleHand',yolo:'toggleYolo',depth:'toggleDepth',ocr:'toggleOcr',audio:'toggleAudio',temporal:'toggleTemporal',language:'toggleLanguage'})){
      if(typeof event.detail?.[key]==='boolean'){
        const control=$(id);
        if(control && control.checked!==event.detail[key]){
          control.checked=event.detail[key];
          control.dispatchEvent(new Event('change'));
        }
      }
    }
  });
  $('startAi').addEventListener('click',()=>{state.enabled.hand=true;$('toggleHand').checked=true;startAuto().catch(e=>progress(e.message));});
  $('stopAi').addEventListener('click',stopAuto);
  $('scanVideo').addEventListener('click',()=>{state.scanRunning=true;scanWholeVideo().catch(e=>{state.scanRunning=false;progress('全動画走査エラー: '+e.message);});});
  $('cancelScan').addEventListener('click',()=>{state.scanRunning=false;progress('走査停止を要求しました。現在のフレーム処理後に停止します。')});
  $('autoQuad').addEventListener('click',()=>{try{detectQuadrilateral();}catch(e){progress(e.message);}});
  $('loadYolo').addEventListener('click',()=>{state.enabled.screen=true;$('toggleYolo').checked=true;detectDeviceBox().catch(e=>{progress(e.message);status('layer1','YOLO失敗 · 手動補正可能','warn');});});
  $('loadDepth').addEventListener('click',()=>{state.enabled.depth=true;$('toggleDepth').checked=true;loadDepthModel().then(()=>inferDepth(video)).then(()=>progress('深度推定を実行しました。')).catch(e=>{progress('Depth: '+e.message);status('layer3','Depth読込失敗','warn');});});
  $('runOcr').addEventListener('click',()=>{state.enabled.ocr=true;$('toggleOcr').checked=true;runOcr().catch(e=>{progress('OCR: '+e.message);status('layer4','OCR失敗','warn');});});
  $('startAudio').addEventListener('click',()=>{state.enabled.audio=true;$('toggleAudio').checked=true;startAudio().catch(e=>progress(e.message));});
  $('stopAudio').addEventListener('click',()=>{state.enabled.audio=false;$('toggleAudio').checked=false;stopAudio();});
  $('trainTemporal').addEventListener('click',()=>{try{trainTemporal();}catch(e){progress(e.message);}});
  $('ngramRun').addEventListener('click',languageSuggestions);
  $('clearModelCache').addEventListener('click',async()=>{
    try{
      if('serviceWorker' in navigator){
        const registration=await navigator.serviceWorker.getRegistration(BASE);
        registration?.active?.postMessage({type:'CLEAR_TYPING_VISION_CACHE'});
      }
      if('caches' in window){
        const keys=await caches.keys();
        await Promise.all(keys.filter(k=>k.startsWith('tv-static-')).map(k=>caches.delete(k)));
      }
      $('modelCacheStatus').textContent='モデル / WASMキャッシュを削除しました';
    }catch(error){$('modelCacheStatus').textContent='削除失敗: '+error.message;}
  });
  $('customDepth').addEventListener('change',e=>{const f=e.target.files?.[0];if(f){state.depth?.release?.();state.depth=null;loadDepthModel(f).then(()=>{state.enabled.depth=true;$('toggleDepth').checked=true;return inferDepth(video);}).catch(err=>progress(err.message));}});
  $('customYolo').addEventListener('change',e=>{
    const f=e.target.files?.[0];if(!f)return;
    const url=URL.createObjectURL(f);
    getOrt().InferenceSession.create(url,{executionProviders:['wasm']}).then(s=>{state.yolo=s;state.enabled.screen=true;$('toggleYolo').checked=true;status('layer1','カスタムONNXモデル読込済み','ok');progress('カスタムモデルを読み込みました。モデル出力はYOLOv8形式を想定します。');}).catch(err=>progress('ONNX: '+err.message));
  });
  video.addEventListener('pause',()=>{ if(state.timer){clearInterval(state.timer);state.timer=null;} state.videoFrameCallbackId=null; });
  window.addEventListener('tv:video-changed',()=>{
    stopAuto();
    state.previous.clear();
    state.lastTapByFinger.clear();
    state.lastTapTime=-1;
    state.lastTip=null;
    state.lastFrame=-1;
    state.lastTimestamp=0;
    state.lastDepthVideoTime=-1;
    getBridge().resetAutoTaps();
  });
  video.addEventListener('play',()=>{ if(state.running) schedulePlaybackFrames(); });
  video.addEventListener('ended',stopAuto);
  window.addEventListener('tv:audio-peak',e=>{
    state.audioPeak=e.detail.score;
    const taps=getBridge().getTaps();
    let best=-1,bestDelta=.18;
    taps.forEach((tap,i)=>{const d=Math.abs(tap.time-e.detail.time);if(d<bestDelta){best=i;bestDelta=d;}});
    if(best>=0)getBridge().setTapFeatures(best,{audioPeakScore:e.detail.score});
  });
  window.addEventListener('tv:detected-tap',e=>{
    const snapshot=getBridge().getTaps(),n=snapshot.length,index=n-1;
    if(index>=0){
      const t=Number(e.detail.time??video.currentTime);
      const nearest=state.audioOnsets.filter(x=>Math.abs(x.time-t)<=.18).sort((a,b)=>Math.abs(a.time-t)-Math.abs(b.time-t))[0];
      getBridge().setTapFeatures(index,{...(e.detail.features||{}),audioPeakScore:nearest?.score??state.audioPeak});
    }
  });
  window.addEventListener('tv:labels-updated',()=>{status('layer6','修正ラベルを検出 · 学習可能','warn');languageSuggestions();});
}
document.addEventListener('DOMContentLoaded',()=>{bind();registerLocalCache();});
