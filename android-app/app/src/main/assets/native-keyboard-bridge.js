// native-keyboard-bridge.js - JS bridge of the native keyboard (NativeKeyboard.kt).
//
// Loaded by NativeKeyboard from assets (it prefers native-keyboard-bridge.min.js,
// generated from this file by web-sandbox/minify.js / dev.ps1, like patch.js) and
// injected at document-start ONLY on ffta2.dev. Independent from patch.js.
// Edit THIS file, never the .min.js (it is regenerated on every build).
//
// Decisions already taken on the JS side (so Kotlin does not repeat them):
//  - ANY focus that is not preceded by a real user touch (<1s) -> does NOT open the
//    keyboard (page autofocus, scripts calling focus() after the first tap, etc.).
//  - typable fields get inputmode="none" BEFORE they are focused, so Chromium never
//    asks Android to show its own IME (no flash of the system keyboard).
//  - hidden inputs -> ignored, EXCEPT if focus comes from a real tap (hidden
//    capturers of the emulator).
//  - when the user closes it, window.__nkClosedAt is set: if the page re-focuses
//    the field programmatically right after (chats that "recapture" focus after
//    sending), it is ignored to avoid bouncing.
//  - click on an ALREADY focused field reopens the keyboard (focusin does not
//    repeat if the field never lost focus).
//  - supports shadow DOM (composedPath + deepActive) and iframes.
//  - info() sends the field title (placeholder / aria-label / name) and the type
//    (number/tel -> ?123 layer).
//
// Exposes: window.__nkSet(v), window.__nkEnter(dirty), window.__nkCommit(dirty), window.__nkForce().
// Needs window.NativeKeyboardBridge (addJavascriptInterface); without it, it does nothing.
(function(){
 if(window.__nkBridge)return;window.__nkBridge=true;
 var B=window.NativeKeyboardBridge;if(!B)return;
 var TYPABLE={text:1,search:1,password:1,email:1,url:1,tel:1,nickname:1,number:1,textarea:1};
 var touched=false,lastTouch=0,TAP_MS=1000;
 function stamp(){touched=true;lastTouch=Date.now()}
 ['touchstart','touchend','pointerdown','pointerup','mousedown'].forEach(function(t){document.addEventListener(t,stamp,true)});
 function recent(){return Date.now()-lastTouch<TAP_MS}
 function ok(el){
  try{
   if(!el||!el.tagName||el.disabled||el.readOnly)return false;
   if(el.isContentEditable===true)return true;
   var tg=el.tagName;
   if(tg!=='INPUT'&&tg!=='TEXTAREA')return false;
   var t=tg==='TEXTAREA'?'textarea':(el.getAttribute('type')||'text').toLowerCase();
   return !!TYPABLE[t];
  }catch(x){return false}
 }
 function mute(el){
  try{if(el&&el.setAttribute&&el.getAttribute('inputmode')!=='none'&&ok(el))el.setAttribute('inputmode','none')}catch(x){}
 }
 function muteTree(n){
  try{
   if(!n||n.nodeType!==1)return;
   mute(n);
   if(n.querySelectorAll){var l=n.querySelectorAll('input,textarea,[contenteditable]');for(var i=0;i<l.length;i++)mute(l[i])}
  }catch(x){}
 }
 try{
  var of=HTMLElement.prototype.focus;
  HTMLElement.prototype.focus=function(){mute(this);return of.apply(this,arguments)};
 }catch(x){}
 try{
  new MutationObserver(function(ms){
   for(var i=0;i<ms.length;i++){var a=ms[i].addedNodes;for(var j=0;j<a.length;j++)muteTree(a[j])}
  }).observe(document,{childList:true,subtree:true});
 }catch(x){}
 function label(el){
  try{
   var l=el.getAttribute('placeholder')||el.getAttribute('aria-label')||el.getAttribute('name')||'';
   if(!l&&el.tagName==='TEXTAREA')l='Text';
   if(!l)l='Type here';
   return l.length>48?l.slice(0,48)+'\u2026':l;
  }catch(x){return 'Type here'}
 }
 function info(el){
  var t=el.tagName==='TEXTAREA'?'textarea':(el.getAttribute('type')||'text');
  var r=el.getBoundingClientRect();
  return JSON.stringify({
   host:location.host,
   value:(el.isContentEditable===true)?(el.textContent||''):String(el.value==null?'':el.value),
   label:label(el),
   type:t.toLowerCase(),
   multiline:el.tagName==='TEXTAREA',
   password:t==='password',
   maxLength:el.maxLength>0?el.maxLength:-1,
   placeholder:el.getAttribute('placeholder')||'',
   visible:r.width>0&&r.height>0
  });
 }
 function realTarget(e){
  try{if(e.composedPath&&e.composedPath().length)return e.composedPath()[0]}catch(x){}
  return e.target;
 }
 function deepActive(){
  var el=document.activeElement,hops=0;
  while(el&&el.shadowRoot&&el.shadowRoot.activeElement&&hops<5){el=el.shadowRoot.activeElement;hops++}
  if(el&&el.tagName==='IFRAME'){try{var d=el.contentDocument;if(d&&d.activeElement)el=d.activeElement}catch(x){}}
  return el;
 }
 document.addEventListener('focusin',function(e){
  var el=realTarget(e);if(!ok(el))return;
  mute(el);
  var now=Date.now(),closed=window.__nkClosedAt||0;
  if(closed&&now-closed<900&&lastTouch<=closed)return;
  window.__nkClosedAt=0;
  if(!recent())return;
  try{B.onFocus(info(el))}catch(x){}
 },true);
 document.addEventListener('click',function(e){
  if(window.__nkOpen)return;
  if(e.isTrusted===false||!recent())return;
  var el=realTarget(e);if(!ok(el))return;
  if(el!==deepActive())return;
  try{B.onFocus(info(el))}catch(x){}
 },true);
 document.addEventListener('focusout',function(){
  setTimeout(function(){
   var a=deepActive();
   if(a&&a!==document.body&&a!==document.documentElement&&ok(a))return;
   try{B.onBlur()}catch(x){}
  },130)
 },true);
 window.__nkSet=function(v){
  var el=deepActive();if(!el||!el.tagName)return;
  try{
   if(el.isContentEditable===true){el.textContent=v;el.dispatchEvent(new Event('input',{bubbles:true}));return}
   var proto=(el.tagName==='TEXTAREA')?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
   var d=Object.getOwnPropertyDescriptor(proto,'value');
   if(d&&d.set)d.set.call(el,v);else el.value=v;
   el.dispatchEvent(new Event('input',{bubbles:true}));
  }catch(x){}
 };
 window.__nkEnter=function(dirty){
  var el=deepActive();if(!el||!el.tagName)return;
  try{
   var ev=new KeyboardEvent('keydown',{bubbles:true,cancelable:true,composed:true,key:'Enter',code:'Enter'});
   try{
    Object.defineProperty(ev,'keyCode',{get:function(){return 13}});
    Object.defineProperty(ev,'which',{get:function(){return 13}})
   }catch(x){}
   el.dispatchEvent(ev);
   if(dirty){try{el.dispatchEvent(new Event('change',{bubbles:true}))}catch(x){}}
   if(!ev.defaultPrevented){
    var form=null;
    try{form=el.closest?el.closest('form'):null}catch(x){}
    if(form){
     var sent=false;
     try{form.requestSubmit();sent=true}catch(x){}
     if(!sent){try{form.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))}catch(x){}}
    }
   }
   var up=new KeyboardEvent('keyup',{bubbles:true,composed:true,key:'Enter',code:'Enter'});
   try{
    Object.defineProperty(up,'keyCode',{get:function(){return 13}});
    Object.defineProperty(up,'which',{get:function(){return 13}})
   }catch(x){}
   el.dispatchEvent(up);
  }catch(x){}
 };
 window.__nkCommit=function(dirty){
  var el=deepActive();if(!el||!el.tagName)return;
  if(dirty){try{el.dispatchEvent(new Event('change',{bubbles:true}))}catch(x){}}
 };
 window.__nkForce=function(){
  var a=deepActive();
  if(a&&ok(a)){mute(a);try{B.onFocus(info(a))}catch(x){}}
 };
 try{muteTree(document.documentElement)}catch(x){}
 try{B.onReady(location.host)}catch(x){}
})();
