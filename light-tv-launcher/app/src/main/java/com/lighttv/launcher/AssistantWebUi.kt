package com.lighttv.launcher

import org.json.JSONObject

/** Lightweight, same-origin Safari interface for the Radik assistant. */
object AssistantWebUi {
    fun html(token: String): String {
        val safeToken = JSONObject.quote(token)
        return """
<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
<meta name="theme-color" content="#101820">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-title" content="Асист">
<title>Асист</title>
<style>
:root{color-scheme:dark;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif}
*{box-sizing:border-box}
body{margin:0;background:#101820;color:#f4f8fb;min-height:100vh;padding:env(safe-area-inset-top) 14px env(safe-area-inset-bottom);max-width:680px;margin-inline:auto}
header{padding:18px 4px 12px;display:flex;align-items:center;justify-content:space-between;gap:12px}
.brand{display:flex;align-items:center;gap:11px}
.logo{width:42px;height:42px;border-radius:12px;background:linear-gradient(135deg,#00a6d6,#087f70);display:grid;place-items:center;font-weight:800;font-size:21px}
h1{font-size:19px;margin:0;font-weight:750}
.sub{font-size:11px;color:#9eb3c1;margin-top:3px}
#connection{font-size:11px;color:#8ee0c5}
main{display:flex;flex-direction:column;min-height:calc(100dvh - 92px)}
.intro{background:#172633;border:1px solid #29495c;border-radius:14px;padding:14px;margin:8px 0 12px}
.intro strong{color:#66d7e8}
.intro p{font-size:13px;line-height:1.45;color:#c0d0da;margin:6px 0 0}
#chat{flex:1;display:flex;flex-direction:column;gap:10px;padding:4px 0 14px;overflow:auto}
.msg{max-width:88%;padding:11px 13px;border-radius:14px;font-size:14px;line-height:1.45;white-space:pre-wrap;overflow-wrap:anywhere}
.msg.user{align-self:flex-end;background:#075e88;border-bottom-right-radius:4px}
.msg.assistant{align-self:flex-start;background:#1b2c39;border:1px solid #304b5d;border-bottom-left-radius:4px}
.msg a{color:#70d9ee;text-decoration:underline}
.pending{background:#1b3341;border:1px solid #0a9c9b;border-radius:13px;padding:13px;margin:0 0 12px}
.pending strong{display:block;font-size:14px}
.pending p{font-size:12px;color:#c1d3dc;line-height:1.45}
.actions{display:grid;grid-template-columns:1fr 1fr;gap:8px}
button{border:0;border-radius:9px;min-height:46px;padding:10px 12px;color:white;font-size:14px;font-weight:650;background:#087f70;touch-action:manipulation}
button.secondary{background:#294354}
button:disabled{opacity:.5}
.composer{position:sticky;bottom:0;background:linear-gradient(180deg,rgba(16,24,32,0),#101820 14%);padding:10px 0 calc(12px + env(safe-area-inset-bottom))}
.entry{display:flex;gap:7px;align-items:stretch}
#message{flex:1;min-width:0;min-height:48px;max-height:120px;resize:vertical;border:1px solid #38566a;border-radius:10px;background:#0b141c;color:#fff;padding:12px;font-size:16px;outline:none}
#message:focus{border-color:#19b7c1}
#mic{width:48px;background:#24516a;font-size:20px;padding:0}
#send{min-width:68px}
.tools{display:flex;justify-content:space-between;align-items:center;padding:8px 2px 0;color:#8298a7;font-size:10px}
.tools button{min-height:30px;padding:4px 8px;font-size:10px;background:transparent;color:#9eb3c1;border:1px solid #385064}
#hint{font-size:11px;color:#9eb3c1;min-height:16px;padding:0 3px}
@media(min-width:560px){body{padding-left:22px;padding-right:22px}.msg{font-size:15px}}
@media(min-width:800px){body{max-width:1120px;padding:24px 34px}header{padding:10px 4px 20px}h1{font-size:30px}.sub{font-size:15px}.logo{width:56px;height:56px;font-size:27px}.intro{padding:20px}.intro p{font-size:17px}main{min-height:calc(100dvh - 110px)}.msg{font-size:20px;max-width:82%;padding:15px 19px}.pending{padding:18px}.pending strong{font-size:20px}.pending p{font-size:16px}.composer{padding-top:16px}#message{font-size:22px;min-height:60px}button{font-size:18px;min-height:58px}.tools{font-size:13px}.tools button{font-size:13px;min-height:38px}#hint{font-size:14px}}\n</style>
</head>
<body>
<header>
 <div class="brand"><div class="logo">Р</div><div><h1>Асист</h1><div class="sub">Фильмы · голос · управление телевизором</div></div></div>
 <div id="connection">Проверяю связь…</div>
</header>
<main>
 <section class="intro"><strong>Я на связи.</strong><p>Помогу выбрать фильм, найти информацию и управлять телевизором. Обычные команды выполняю сразу, а включение и выключение ТВ подтверждаю отдельно.</p></section>
 <section id="chat" aria-live="polite"></section>
 <section id="pending" class="pending" hidden>
  <strong id="pending-title">Подтвердить действие</strong>
  <p id="pending-details"></p>
  <div class="actions"><button id="confirm">Выполнить</button><button id="cancel" class="secondary">Отмена</button></div>
 </section>
 <div id="hint"></div>
 <section class="composer">
  <div class="entry"><textarea id="message" rows="1" placeholder="Спроси или скажи, что сделать…" enterkeyhint="send"></textarea><button id="mic" aria-label="Голосовой ввод">🎙</button><button id="send">Отправить</button></div>
  <div class="tools"><span>Можно использовать диктовку iPhone</span><button id="clear">Очистить историю</button></div>
 </section>
</main>
<script>
(function(){
 const token = ${safeToken};
 const chat=document.getElementById('chat');
 const input=document.getElementById('message');
 const hint=document.getElementById('hint');
 const pending=document.getElementById('pending');
 let pendingId=null;
 let busy=false;
 const storageKey='radik_assistant_history_v1';
 let history=[];
 try{history=JSON.parse(localStorage.getItem(storageKey)||'[]');if(!Array.isArray(history))history=[];}catch(e){history=[];}
 function persist(){try{localStorage.setItem(storageKey,JSON.stringify(history.slice(-60)));}catch(e){}}
 function addMessage(role,text,link){
  const node=document.createElement('div');node.className='msg '+role;node.textContent=text;
  if(link){const a=document.createElement('a');a.href=link;a.target='_blank';a.rel='noopener';a.textContent='Открыть результаты поиска';a.style.display='block';a.style.marginTop='8px';node.appendChild(a);}
  chat.appendChild(node);chat.scrollTop=chat.scrollHeight;
  history.push({role:role,text:text,link:link||''});persist();
 }
 function renderHistory(){
  chat.replaceChildren();
  history.slice(-60).forEach(item=>{
   const node=document.createElement('div');node.className='msg '+(item.role==='user'?'user':'assistant');node.textContent=item.text;
   if(item.link){const a=document.createElement('a');a.href=item.link;a.target='_blank';a.rel='noopener';a.textContent='Открыть результаты поиска';a.style.display='block';a.style.marginTop='8px';node.appendChild(a);}
   chat.appendChild(node);
  });
  chat.scrollTop=chat.scrollHeight;
 }
 async function request(path,data){
  const controller=new AbortController();
  const timeout=setTimeout(()=>controller.abort(),8000);
  try{
   const response=await fetch(path+'?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(data),cache:'no-store',signal:controller.signal});
   const result=await response.json();
   if(!response.ok&&!result.message)throw new Error('Ошибка связи с телевизором');
   return result;
  }finally{clearTimeout(timeout);}
 }
 async function sendMessage(){
  const text=input.value.trim();if(!text||busy)return;
  input.value='';addMessage('user',text);busy=true;hint.textContent='Разбираю запрос…';
  try{
   const result=await request('/assistant/prepare',{text:text});
   if(!result.ok){
    addMessage('assistant',result.message||'Пока не удалось понять запрос. Попробуй сказать иначе.');
    hint.textContent='';
   }else if(result.executed){
    pendingId=null;pending.hidden=true;
    if(result.searchUrl)addMessage('assistant',result.message||'Вот что удалось найти. Открой результаты поиска.',result.searchUrl);
    else addMessage('assistant',result.message||(result.ok?'Готово.':'Не удалось выполнить команду.'));
    hint.textContent=result.ok?'Готово':'Команда не выполнена';
   }else{
    pendingId=result.id;
    document.getElementById('pending-title').textContent=result.title||'Подтвердить действие';
    document.getElementById('pending-details').textContent=result.details||'Команда будет выполнена на телевизоре.';
    pending.hidden=false;hint.textContent='Подтверди переключение питания телевизора.';
   }
  }catch(e){addMessage('assistant','Не удалось связаться с телевизором. Проверь, что Radik включён и iPhone подключён к той же сети Wi-Fi.');hint.textContent='Нет соединения';}
  finally{busy=false;}
 }
 async function executePending(){
  if(!pendingId||busy)return;
  busy=true;document.getElementById('confirm').disabled=true;hint.textContent='Выполняю…';
  try{
   const result=await request('/assistant/execute',{id:pendingId});
   pendingId=null;pending.hidden=true;
   if(result.searchUrl)addMessage('assistant',result.message||'Вот что удалось найти. Открой результаты поиска.',result.searchUrl);
   else addMessage('assistant',result.message||(result.ok?'Готово.':'Не удалось выполнить команду.'));
   hint.textContent=result.ok?'Готово':'Команда не выполнена';
  }catch(e){addMessage('assistant','Не удалось выполнить действие. Проверь соединение и попробуй ещё раз.');hint.textContent='Ошибка выполнения';}
  finally{busy=false;document.getElementById('confirm').disabled=false;}
 }
 document.getElementById('send').addEventListener('click',sendMessage);
 input.addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.shiftKey){e.preventDefault();sendMessage();}});
 document.getElementById('confirm').addEventListener('click',executePending);
 document.getElementById('cancel').addEventListener('click',()=>{pendingId=null;pending.hidden=true;hint.textContent='Действие отменено';});
 document.getElementById('clear').addEventListener('click',()=>{history=[];persist();chat.replaceChildren();pendingId=null;pending.hidden=true;addMessage('assistant','История очищена. Чем помочь?');});
 document.getElementById('mic').addEventListener('click',()=>{
  if(window.AssistBridge&&window.AssistBridge.startVoiceRecognition){window.AssistBridge.startVoiceRecognition();return;}
  const Recognition=window.SpeechRecognition||window.webkitSpeechRecognition;
  if(!Recognition){hint.textContent='В Safari iPhone используй микрофон диктовки на клавиатуре.';input.focus();return;}
  try{
   const recognition=new Recognition();recognition.lang='ru-RU';recognition.interimResults=false;recognition.maxAlternatives=1;
   recognition.onstart=()=>{hint.textContent='Слушаю…';};
   recognition.onerror=()=>{hint.textContent='Не удалось распознать речь. Можно воспользоваться диктовкой клавиатуры.';};
   recognition.onresult=e=>{input.value=e.results[0][0].transcript;sendMessage();};
   recognition.onend=()=>{if(hint.textContent==='Слушаю…')hint.textContent='';};
   recognition.start();
  }catch(e){hint.textContent='Голосовой ввод недоступен. Используй диктовку клавиатуры.';input.focus();}
 });
 window.assistVoiceResult=function(spoken){if(spoken){input.value=spoken;sendMessage();}};
 window.assistVoiceUnavailable=function(){hint.textContent='Распознавание речи на ТВ недоступно. Используй диктовку iPhone.';};
 renderHistory();
 if(!history.length)addMessage('assistant','Привет! Я Асист. Помогу подобрать фильмы, найти информацию и управлять телевизором. Например: «Посоветуй фантастику», «Найди фильм с Томом Крузом», «Открой YouTube», «Перемотай назад на 30 секунд».');
 let healthTimer=null,healthBusy=false;
 async function checkConnection(){
  if(healthBusy||document.visibilityState==='hidden')return;
  healthBusy=true;
  const controller=new AbortController();
  const timeout=setTimeout(()=>controller.abort(),4500);
  try{
   const response=await fetch('/health?k='+encodeURIComponent(token)+'&t='+Date.now(),{cache:'no-store',signal:controller.signal});
   const state=await response.json();
   if(!response.ok||!state.ok)throw new Error('service unavailable');
   document.getElementById('connection').textContent='Телевизор на связи';
   document.getElementById('connection').style.color='#8ee0c5';
  }catch(e){
   document.getElementById('connection').textContent='Нет связи · переподключение…';
   document.getElementById('connection').style.color='#ffb020';
  }finally{clearTimeout(timeout);healthBusy=false;}
 }
 function startHealthPolling(){if(healthTimer===null){checkConnection();healthTimer=setInterval(checkConnection,5000);}}
 function stopHealthPolling(){if(healthTimer!==null){clearInterval(healthTimer);healthTimer=null;}}
 document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')checkConnection();});
 window.addEventListener('pageshow',startHealthPolling);
 window.addEventListener('pagehide',stopHealthPolling);
 startHealthPolling();
})();
</script>
</body></html>
""".trimIndent()
    }
}
