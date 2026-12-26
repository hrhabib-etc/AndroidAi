package com.hrhabib.androidai.server

/**
 * Single-file browser playground served at GET / so any device on the
 * same Wi-Fi can chat with the phone's model without installing anything.
 * Written with plain string concatenation in JS (no template literals)
 * to keep it safe inside this Kotlin raw string.
 */
object WebUi {
    val HTML: String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>AndroidAi Gateway</title>
<style>
  * { box-sizing: border-box; }
  body { margin:0; font-family: system-ui, -apple-system, Segoe UI, Roboto, sans-serif; background:#0f1115; color:#f2f4f8; }
  header { padding:18px 20px 6px; }
  h1 { margin:0; font-size:22px; }
  h1 .accent { color:#8b7cff; }
  .sub { color:#9aa3b2; font-size:13px; margin-top:4px; word-break:break-all; }
  #status { font-size:13px; margin-top:6px; color:#3dd68c; }
  #chat { padding:14px 20px; display:flex; flex-direction:column; gap:10px; min-height:40vh; }
  .msg { max-width:82%; padding:10px 14px; border-radius:16px; line-height:1.5; white-space:pre-wrap; word-break:break-word; font-size:15px; }
  .user { align-self:flex-end; background:#6d5bf0; color:#fff; border-bottom-right-radius:4px; }
  .assistant { align-self:flex-start; background:#1a1e26; border:1px solid #262c3a; border-bottom-left-radius:4px; }
  .sys { align-self:center; color:#9aa3b2; font-size:12px; }
  #controls { position:sticky; bottom:0; background:#0f1115; border-top:1px solid #262c3a; padding:12px 20px 16px; }
  .row { display:flex; gap:8px; }
  input[type=text], textarea { background:#1a1e26; color:#f2f4f8; border:1px solid #262c3a; border-radius:12px; padding:11px 12px; font-size:15px; outline:none; }
  input[type=text]:focus, textarea:focus { border-color:#8b7cff; }
  #msg { flex:1; resize:none; font-family:inherit; }
  button { background:#8b7cff; color:#14171d; border:0; border-radius:12px; padding:0 20px; font-size:15px; font-weight:700; cursor:pointer; }
  button:disabled { opacity:.45; cursor:default; }
  #keyrow { display:flex; gap:8px; margin-bottom:10px; align-items:center; }
  #keyrow label { color:#9aa3b2; font-size:13px; white-space:nowrap; }
  #apikey { flex:1; padding:8px 11px; font-size:13px; }
  #endpoint { color:#9aa3b2; font-size:12px; margin-top:8px; word-break:break-all; }
</style>
</head>
<body>
<header>
  <h1>AndroidAi <span class="accent">Gateway</span></h1>
  <div class="sub">On-device model served by the phone &middot; OpenAI-compatible API at <span id="ep-path">/v1/chat/completions</span></div>
  <div id="status">checking phone&hellip;</div>
</header>
<div id="chat"><div class="msg sys">Messages are generated locally on the phone. Nothing leaves your Wi-Fi.</div></div>
<div id="controls">
  <div id="keyrow">
    <label for="apikey">API key (if set on phone)</label>
    <input id="apikey" type="text" placeholder="leave empty if none">
  </div>
  <div class="row">
    <textarea id="msg" rows="2" placeholder="Message the on-device model&hellip;"></textarea>
    <button id="send">Send</button>
  </div>
  <div id="endpoint"></div>
</div>
<script>
(function () {
  var chat = document.getElementById('chat');
  var input = document.getElementById('msg');
  var sendBtn = document.getElementById('send');
  var keyInput = document.getElementById('apikey');
  var statusEl = document.getElementById('status');
  var history = [];
  var modelName = 'androidai-local';
  var busy = false;

  document.getElementById('ep-path').textContent = window.location.origin + '/v1/chat/completions';
  document.getElementById('endpoint').textContent = 'endpoint: ' + window.location.origin + '/v1';
  keyInput.value = localStorage.getItem('androidai_key') || '';
  keyInput.addEventListener('change', function () { localStorage.setItem('androidai_key', keyInput.value.trim()); });

  function authHeaders() {
    var h = { 'Content-Type': 'application/json' };
    var k = keyInput.value.trim();
    if (k) h['Authorization'] = 'Bearer ' + k;
    return h;
  }
  function addMsg(text, cls) {
    var d = document.createElement('div');
    d.className = 'msg ' + cls;
    d.textContent = text;
    chat.appendChild(d);
    window.scrollTo(0, document.body.scrollHeight);
    return d;
  }
  function loadStatus() {
    fetch('/health').then(function (r) { return r.json(); }).then(function (j) {
      if (j.model_loaded) {
        statusEl.textContent = 'model loaded: ' + j.model + '  ·  ' + (j.device ? (j.device.cpu_cores + ' cores') : '');
        statusEl.style.color = '#3dd68c';
      } else {
        statusEl.textContent = 'no model loaded on the phone yet — open AndroidAi and load a GGUF model';
        statusEl.style.color = '#ff5c6c';
      }
    }).catch(function () {
      statusEl.textContent = 'cannot reach gateway';
      statusEl.style.color = '#ff5c6c';
    });
    fetch('/v1/models', { headers: authHeaders() }).then(function (r) { return r.json(); }).then(function (j) {
      if (j.data && j.data[0]) modelName = j.data[0].id;
    }).catch(function () {});
  }

  function send() {
    var text = input.value.trim();
    if (!text || busy) return;
    busy = true;
    sendBtn.disabled = true;
    addMsg(text, 'user');
    history.push({ role: 'user', content: text });
    var bubble = addMsg('', 'assistant');
    input.value = '';
    var acc = '';
    fetch('/v1/chat/completions', {
      method: 'POST',
      headers: authHeaders(),
      body: JSON.stringify({ model: modelName, messages: history, stream: true, temperature: 0.7, max_tokens: 512 })
    }).then(function (resp) {
      if (!resp.ok) {
        return resp.text().then(function (t) { bubble.textContent = 'Error ' + resp.status + ': ' + t; throw new Error('http'); });
      }
      var reader = resp.body.getReader();
      var decoder = new TextDecoder();
      var buf = '';
      function pump() {
        return reader.read().then(function (res) {
          if (res.done) {
            history.push({ role: 'assistant', content: acc });
            return;
          }
          buf += decoder.decode(res.value, { stream: true });
          var parts = buf.split('\n\n');
          buf = parts.pop();
          parts.forEach(function (part) {
            var lines = part.split('\n');
            lines.forEach(function (line) {
              if (line.indexOf('data:') !== 0) return;
              var payload = line.slice(5).trim();
              if (payload === '[DONE]') return;
              try {
                var j = JSON.parse(payload);
                var delta = j.choices && j.choices[0] && j.choices[0].delta;
                if (delta && delta.content) { acc += delta.content; bubble.textContent = acc; }
              } catch (e) {}
            });
          });
          window.scrollTo(0, document.body.scrollHeight);
          return pump();
        });
      }
      return pump();
    }).catch(function () {
      if (!acc) bubble.textContent = 'Request failed. Is the model loaded and the API key correct?';
    }).then(function () {
      busy = false;
      sendBtn.disabled = false;
      input.focus();
    });
  }

  sendBtn.addEventListener('click', send);
  input.addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(); }
  });
  loadStatus();
})();
</script>
</body>
</html>
""".trim()
}
