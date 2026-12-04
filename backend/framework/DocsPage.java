package framework;

/**
 * /docs 在线接口文档页：访问 /apis 读取接口清单后动态渲染，
 * 支持搜索、参数表、返回说明、请求示例与在线调试。纯内嵌 HTML/CSS/JS，离线可用。
 */
public final class DocsPage {

    private DocsPage() {
    }

    public static String html() {
        return """
<!DOCTYPE html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>π 在线接口文档</title>
<style>
*{margin:0;padding:0;box-sizing:border-box}
:root{--page:#f6f8fb;--paper:#fff;--text:#1d2939;--muted:#667085;--line:#e4e7ec;--primary:#3b5ccc;--selected:#eef2ff;--success:#127a5b;--success-bg:#eaf7f1;--warning:#9a6700;--warning-bg:#fff7e0;--error:#b42318;--error-bg:#feeceb}
body{font-family:"Microsoft YaHei","PingFang SC",Arial,sans-serif;background:var(--page);color:var(--text)}
.layout{display:flex;min-height:100vh}
.side{width:280px;background:var(--paper);color:var(--text);border-right:1px solid var(--line);flex-shrink:0;display:flex;flex-direction:column}
.brand{padding:18px 16px;font-size:17px;color:var(--text);font-weight:600;border-bottom:1px solid var(--line)}
.brand small{display:block;font-size:12px;color:var(--muted);font-weight:400;margin-top:4px}
.search{margin:10px 12px;padding:8px 10px;border:1px solid var(--line);border-radius:6px;background:var(--paper);color:var(--text);font-size:13px;outline:none}
.search::placeholder{color:var(--muted);opacity:1}
.search:focus{border-color:var(--primary);box-shadow:0 0 0 2px var(--selected)}
.menu{flex:1;overflow-y:auto;padding:0 8px 20px}
.group{margin-top:12px}
.group-title{font-size:12px;color:var(--muted);padding:4px 8px}
.gt{display:flex;align-items:center;width:100%;text-align:left;padding:6px 8px;border:0;border-radius:6px;background:none;color:var(--text);font-size:12.5px;font-weight:600;cursor:pointer;margin:2px 0}
.gt:hover{background:var(--page)}
.gt .gc{margin-left:auto;font-size:11px;color:var(--muted);font-weight:400}
.mi{display:block;width:100%;text-align:left;padding:7px 10px;border:0;border-radius:6px;background:none;color:var(--text);font-size:13px;cursor:pointer;margin:2px 0}
.mi:hover{background:var(--page)}
.mi.on{background:var(--selected);color:var(--primary)}
.mi .sv{display:block;font-family:Consolas,monospace;font-size:12.5px}
.mi .tt{display:block;font-size:11px;color:var(--muted);margin-top:2px}
.mi.on .tt{color:var(--primary)}
.main{flex:1;padding:28px 34px 60px;max-width:980px}
h2.sv{font-family:Consolas,monospace;font-size:22px;color:var(--text);word-break:break-all}
.sub{color:var(--muted);font-size:13px;margin:6px 0 18px;line-height:1.6}
.card{background:var(--paper);border:1px solid var(--line);border-radius:8px;padding:18px 22px;margin-bottom:18px}
.card h3{font-size:14px;margin-bottom:10px;color:var(--text)}
table{width:100%;border-collapse:collapse;font-size:13px}
th,td{border:1px solid var(--line);padding:7px 10px;text-align:left;vertical-align:top}
th{background:var(--page);font-weight:600}
td code,.url code{font-family:Consolas,monospace;background:var(--page);padding:1px 5px;border-radius:4px;font-size:12.5px}
.req{color:var(--error);font-weight:700}
.opt{color:var(--success)}
.url{background:var(--page);border:1px solid var(--line);border-radius:6px;padding:10px 12px;font-size:13px;word-break:break-all;line-height:1.7}
.url a,.wslink{color:var(--primary)}
.row{display:flex;gap:14px;margin:10px 0;align-items:center;flex-wrap:wrap}
.row label{font-size:13px;width:230px;flex-shrink:0}
.row input{flex:1;min-width:200px;padding:7px 10px;border:1px solid var(--line);border-radius:6px;background:var(--paper);color:var(--text);font-size:13px;outline:none}
.row input:focus{border-color:var(--primary);box-shadow:0 0 0 2px var(--selected)}
button.btn{background:var(--primary);color:var(--paper);border:0;border-radius:6px;padding:8px 22px;font-size:14px;cursor:pointer}
button.btn:hover{background:#304fb7}
pre.resp{background:#202b3d;color:#e4e7ec;border-radius:8px;padding:14px;font-size:13px;font-family:Consolas,monospace;overflow:auto;max-height:420px;white-space:pre-wrap;word-break:break-all;margin-top:12px}
.lang-tabs{display:inline-flex;gap:4px;margin-left:8px;vertical-align:middle}
.lang-tab{font-size:12px;border:1px solid var(--line);background:var(--paper);color:var(--muted);border-radius:5px;padding:3px 10px;cursor:pointer}
.lang-tab:hover{border-color:var(--primary);color:var(--primary)}
.lang-tab.on{background:var(--selected);color:var(--primary);border-color:var(--selected)}
pre.code{background:var(--page);border:1px solid var(--line);border-radius:8px;padding:14px;font-size:13px;font-family:Consolas,monospace;overflow:auto;white-space:pre-wrap;word-break:break-all;color:var(--text);margin-top:10px}
.empty{padding:40px;color:var(--muted)}
.copy{font-size:12px;border:1px solid var(--line);background:var(--paper);color:var(--muted);border-radius:5px;padding:3px 10px;cursor:pointer;margin-left:8px}
.copy:hover{background:var(--page);color:var(--text)}
.badge{display:inline-block;padding:3px 8px;border-radius:5px;font-size:12px;font-weight:500;vertical-align:middle}
.badge-success{color:var(--success);background:var(--success-bg)}
.badge-warning{color:var(--warning);background:var(--warning-bg)}
.badge-error{color:var(--error);background:var(--error-bg)}
@media (max-width:820px){.layout{flex-direction:column}.side{width:100%}.menu{max-height:240px}}
</style>
</head>
<body>
<div class="layout">
<aside class="side">
  <div class="brand">π 在线接口文档<small>自动生成 · 支持在线调试</small></div>
  <input id="kw" class="search" placeholder="搜索接口，如 Site / Demo">
  <input id="tk" class="search" placeholder="token（调试需登录的接口时填写）">
  <nav id="menu" class="menu"></nav>
</aside>
<main id="main" class="main"><p class="empty">加载中...</p></main>
</div>
<script>
var APIS=[],CUR='',WSP=null,FOLD={};
try{FOLD=JSON.parse(localStorage.getItem('pi_docs_fold')||'{}')||{}}catch(e){FOLD={}}
function saveFold(){try{localStorage.setItem('pi_docs_fold',JSON.stringify(FOLD))}catch(e){}}
function esc(s){var d=document.createElement('div');d.textContent=(s==null?'':String(s));return d.innerHTML.replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function allMethods(){var arr=[];APIS.forEach(function(c){c.methods.forEach(function(m){arr.push(m)})});return arr}
function byService(sv){var f=null;allMethods().forEach(function(m){if(m.service===sv)f=m});return f}

function init(){
  var saved=localStorage.getItem('pi_docs_token');
  if(saved)document.getElementById('tk').value=saved;
  Promise.all([
    fetch('/apis').then(function(r){return r.json()}),
    fetch('/wsproto').then(function(r){return r.json()}).catch(function(){return null})
  ]).then(function(rs){
    APIS=rs[0].data||[];
    WSP=rs[1]&&rs[1].data?rs[1].data:null;
    draw();
    if(WSP){CUR='ws:_overview';draw();renderWs('_overview')}
    else{
      var ms=allMethods();
      if(ms.length){select(ms[0].service)}
      else{document.getElementById('main').innerHTML='<p class="empty">api 目录下还没有接口类</p>'}
    }
  }).catch(function(){
    document.getElementById('main').innerHTML='<p class="empty">接口清单加载失败，请确认服务正常</p>';
  });
}

function draw(){
  var kw=document.getElementById('kw').value.trim().toLowerCase(),h='';
  // 统一收集成分组：WS 协议组默认展开，API 各组默认折叠；FOLD 记录手动展开/折叠状态
  var groups=[];
  if(WSP){
    var ws=[{sv:'ws:_overview',l:'WS Overview',t:'执行器接入总览',x:'hello / run / status 流程与规则'}];
    WSP.messages.forEach(function(m){ws.push({sv:'ws:'+m.action,l:m.action,t:m.title,x:m.desc})});
    groups.push({key:'__ws',title:'执行器 WS 协议',items:ws});
  }
  APIS.forEach(function(c){
    groups.push({key:c.class,title:c.class+(c.title&&c.title!==c.class?' · '+c.title:''),
      items:c.methods.map(function(m){return {sv:m.service,l:m.service,t:m.title,x:m.desc||''}})});
  });
  var any=false;
  groups.forEach(function(g){
    var hit=g.items.filter(function(x){
      if(!kw)return true;
      return (x.sv+' '+x.t+' '+x.x).toLowerCase().indexOf(kw)>=0;
    });
    if(!hit.length)return;
    any=true;
    var open=kw?true:(FOLD[g.key]===true);
    h+='<div class="group"><button class="gt" data-g="'+esc(g.key)+'">'
      +'<span>'+(open?'▾':'▸')+' '+esc(g.title)+'</span><span class="gc">'+hit.length+'</span></button>';
    if(open){
      hit.forEach(function(x){
        h+='<button class="mi'+(x.sv===CUR?' on':'')+'" data-sv="'+x.sv+'">'
          +'<span class="sv">'+esc(x.l)+'</span><span class="tt">'+esc(x.t)+'</span></button>';
      });
    }
    h+='</div>';
  });
  document.getElementById('menu').innerHTML=h||'<p class="empty" style="padding:12px">无匹配接口</p>';
}

/** 选中菜单项时自动展开它所在的分组（否则高亮项被折叠看不见） */
function expandGroupOf(sv){
  if(sv.indexOf('ws:')===0){FOLD.__ws=true;saveFold();return}
  APIS.forEach(function(c){
    c.methods.forEach(function(m){if(m.service===sv){FOLD[c.class]=true}});
  });
  saveFold();
}

function select(sv){
  expandGroupOf(sv);
  CUR=sv;draw();
  if(sv.indexOf('ws:')===0){renderWs(sv.slice(3));return}
  var m=byService(sv);if(!m)return;
  var h='';
  h+='<h2 class="sv">'+esc(m.service)+badge(m)+'</h2>';
  h+='<p class="sub">'+esc(m.title)+(m.desc?' — '+esc(m.desc):'')+'</p>';

  h+='<div class="card"><h3>请求参数</h3>';
  if(!m.params.length){h+='<p class="empty" style="padding:4px 0">无参数</p>'}
  else{
    h+='<table><tr><th>参数名</th><th>类型</th><th>必填</th><th>默认值</th><th>范围</th><th>说明</th></tr>';
    m.params.forEach(function(p){
      var scope='-';
      if(p.range&&p.range.length){scope=p.range.join(' / ')}
      else if(p.min!=null||p.max!=null){scope=(p.min!=null?p.min:'-')+' ~ '+(p.max!=null?p.max:'-')}
      h+='<tr><td><code>'+esc(p.name)+'</code></td><td>'+esc(p.type)+'</td>'
        +'<td>'+(p.require?'<span class="req">必填</span>':'<span class="opt">可选</span>')+'</td>'
        +'<td>'+(p.def!==''&&p.def!=null?esc(p.def):'-')+'</td>'
        +'<td>'+esc(scope)+'</td><td>'+esc(p.desc||'')+'</td></tr>';
    });
    h+='</table>';
  }
  h+='</div>';

  h+='<div class="card"><h3>返回说明（data 字段）</h3>';
  var rows=(m.returnNote||'').split(';').map(function(x){return x.trim()}).filter(Boolean);
  if(!rows.length){h+='<p class="empty" style="padding:4px 0">见下方在线调试的返回示例</p>'}
  else{
    h+='<table><tr><th style="width:200px">字段</th><th>说明</th></tr>';
    rows.forEach(function(r2){
      var i2=r2.indexOf(' ');
      h+='<tr><td><code>'+(i2>0?esc(r2.slice(0,i2)):esc(r2))+'</code></td><td>'+(i2>0?esc(r2.slice(i2+1)):'')+'</td></tr>';
    });
    h+='</table>';
  }
  h+='</div>';

  h+='<div class="card"><h3>请求示例（POST 表单） <button class="copy" onclick="copyExample(this)">复制 curl</button></h3>'
    +'<pre class="code" id="exurl">'+esc(genCode(m,'curl'))+'</pre></div>';

  h+='<div class="card"><h3>调用代码<span class="lang-tabs" id="langTabs">'
    +'<button class="lang-tab" data-lang="fetch" onclick="setLang(this)">fetch</button>'
    +'<button class="lang-tab" data-lang="axios" onclick="setLang(this)">axios</button>'
    +'<button class="lang-tab" data-lang="curl" onclick="setLang(this)">curl</button>'
    +'<button class="lang-tab" data-lang="python" onclick="setLang(this)">Python</button>'
    +'<button class="lang-tab" data-lang="md" onclick="setLang(this)">文档</button>'
    +'</span><button class="copy" style="margin-left:12px" onclick="copyCode(this)">一键复制</button></h3>'
    +'<pre class="code" id="codeBlock"></pre></div>';

  h+='<div class="card"><h3>在线调试</h3>';
  m.params.forEach(function(p){
    h+='<div class="row"><label>'+(p.require?'<span class="req">*</span> ':'')+'<code>'+esc(p.name)+'</code>（'
      +esc(p.type)+(p.def!==''&&p.def!=null?' = '+esc(p.def):'')+'）</label>'
      +'<input id="p_'+p.name+'" value="'+esc(p.def||'')+'" placeholder="'+esc(p.desc||p.type)+'"></div>';
  });
  h+='<div class="row"><button class="btn" onclick="sendTest()">发送请求</button></div>';
  h+='<pre class="resp" id="resp" style="display:none"></pre>';
  h+='</div>';

  document.getElementById('main').innerHTML=h;
  renderCode();
}

// ---------------- 执行器 WS 协议（数据来自 /wsproto，数值实时取自服务端常量） ----------------

function dirBadge(dir){
  return dir==='up'
    ?'<span class="badge badge-warning">&#8593; 设备&#8594;服务端</span>'
    :'<span class="badge badge-success">&#8595; 服务端&#8594;设备</span>';
}
function copyWs(btn){copyText(document.getElementById('wsExample').textContent,btn,'复制')}

function renderWs(id){
  if(!WSP){document.getElementById('main').innerHTML='<p class="empty">WS 协议数据加载失败</p>';return}
  if(id==='_overview'){document.getElementById('main').innerHTML=wsOverview();return}
  var m=null;
  WSP.messages.forEach(function(x){if(x.action===id)m=x});
  if(!m){document.getElementById('main').innerHTML='<p class="empty">未知 WS 消息</p>';return}
  var h='<h2 class="sv">'+esc(m.action)+' '+dirBadge(m.dir)+'</h2>';
  h+='<p class="sub">'+esc(m.title)+(m.desc?' — '+esc(m.desc):'')+'</p>';
  h+='<div class="card"><h3>报文示例 <button class="copy" onclick="copyWs(this)">复制</button></h3>'
    +'<pre class="code" id="wsExample">'+esc(m.example)+'</pre></div>';
  h+='<div class="card"><h3>字段说明</h3><table><tr><th style="width:150px">字段</th><th style="width:80px">类型</th><th style="width:64px">必填</th><th>说明</th></tr>';
  m.fields.forEach(function(f){
    h+='<tr><td><code>'+esc(f.name)+'</code></td><td>'+esc(f.type)+'</td><td>'
      +(f.require?'<span class="req">必填</span>':'<span class="opt">可选</span>')+'</td><td>'+esc(f.desc)+'</td></tr>';
  });
  h+='</table></div>';
  if(m.notes&&m.notes.length){
    h+='<div class="card"><h3>规则与注意</h3><ul style="padding-left:20px;font-size:13px;line-height:1.9">';
    m.notes.forEach(function(n2){h+='<li>'+esc(n2)+'</li>'});
    h+='</ul></div>';
  }
  document.getElementById('main').innerHTML=h;
}

function ulOpen(){return '<ul style="padding-left:20px;font-size:13px;line-height:1.9">'}
function wsOverview(){
  var e=WSP.engine,k=WSP.keepAlive;
  var h='<h2 class="sv">执行器 WS 协议</h2>';
  h+='<p class="sub">执行器（任意语言实现的爬虫程序）通过 WebSocket 长连接接入：连接 <code>ws://'
    +esc(location.hostname)+':'+esc(e.wsPort)+'</code>，全部消息为 UTF-8 JSON 文本帧（二进制帧拒绝）。'
    +'左侧菜单查看每条报文；参考实现 backend/examples/SampleWorker.java。</p>';
  h+='<div class="card"><h3>接入流程</h3><ol style="padding-left:20px;font-size:13px;line-height:2">';
  WSP.flow.forEach(function(s){h+='<li>'+esc(s)+'</li>'});
  h+='</ol></div>';
  h+='<div class="card"><h3>消息总览</h3><table><tr><th style="width:150px">方向</th><th style="width:110px">action</th><th>说明</th></tr>';
  WSP.messages.forEach(function(m){
    h+='<tr><td>'+dirBadge(m.dir)+'</td><td><a class="wslink" data-sv="ws:'+esc(m.action)
      +'" style="cursor:pointer"><code>'+esc(m.action)+'</code></a></td><td>'+esc(m.title+' — '+m.desc)+'</td></tr>';
  });
  h+='</table></div>';
  h+='<div class="card"><h3>保活与断线</h3>'+ulOpen()
    +'<li>无需应用层心跳：服务端每 '+esc(k.sweepSec)+' 秒巡检，空闲超 '+esc(k.pingAfterIdleSec)
    +' 秒发协议级 Ping，超 '+esc(k.dropAfterSilentSec)+' 秒无任何入站帧判定死链断开</li>'
    +'<li>主流 WS 库自动回 Pong；自研客户端必须实现 Ping&#8594;Pong（RFC 6455），否则会被当死链踢掉</li>'
    +'<li>断线后间隔 1~3 秒重连并重新 hello：token 仍有效则直接成功；收到 bye（token 过期/被登出/服务端重启过——会话只存内存）则重新 Auth.Login</li>'
    +'<li>断线期间名下执行中的任务立即判失败；管理页停用设备会立即踢掉现有连接且禁止重连</li>'
    +'</ul></div>';
  h+='<div class="card"><h3>调度规则</h3>'+ulOpen()
    +'<li>服务端每 '+esc(e.tickSeconds)+' 秒一轮，每轮最多派 '+esc(e.dispatchBatch)+' 个到期任务</li>'
    +'<li>管理员在「业务管理 → 绑定设备」授权。派单时检查业务和设备均已启用、设备在线、任务已启用且到期，设备执行中任务数 &lt; '+esc(e.maxPerDevice)+'</li>'
    +'<li>执行器可用 hello.types 声明能处理的业务。只有同时满足绑定和能力声明的业务才会派单，省略或传空数组时按已绑定业务派单。</li>'
    +'<li>多台可用时派给执行中任务最少的设备；没有可用设备则任务排队等下一轮</li>'
    +'<li>任务超时（timeoutSeconds）服务端自动判 fail；执行器中途断线，名下 running 任务立即判 fail</li>'
    +'</ul></div>';
  h+='<div class="card"><h3>限制速查（数值实时取自服务端实现常量）</h3><table><tr><th style="width:220px">项</th><th>值</th></tr>';
  WSP.limits.forEach(function(x){h+='<tr><td>'+esc(x.k)+'</td><td>'+esc(x.v)+'</td></tr>'});
  h+='</table></div>';
  return h;
}

function testUrl(m){
  return location.origin+'/?s='+encodeURIComponent(m.service);
}
function testOptions(m){
  var body=new URLSearchParams();
  m.params.forEach(function(p){
    var el=document.getElementById('p_'+p.name);
    if(el&&el.value!=='')body.set(p.name,el.value);
  });
  var tk=document.getElementById('tk');
  var headers={'Content-Type':'application/x-www-form-urlencoded'};
  if(tk&&tk.value.trim())headers.token=tk.value.trim();
  return {method:'POST',headers:headers,body:body};
}
function badge(m){
  var a=m&&m.access?m.access:{};
  if(a.access==='login')return ' <span class="badge badge-warning">🔒 需登录</span>';
  if(a.access==='groups')return ' <span class="badge badge-error">👥 '+(a.allowGroups||[]).join(' / ')+'</span>';
  if(a.access==='public')return ' <span class="badge badge-success">🌐 公开</span>';
  return '';
}
function sendTest(){
  var m=byService(CUR);if(!m)return;
  var url=testUrl(m),resp=document.getElementById('resp');
  resp.style.display='block';resp.textContent='请求中...';
  fetch(url,testOptions(m)).then(function(r){
    return r.text().then(function(t){return {ok:r.ok,t:t}});
  }).then(function(o){
    var p;
    try{p=JSON.stringify(JSON.parse(o.t),null,2)}catch(e){p=o.t}
    resp.textContent=p;
  }).catch(function(e){
    resp.textContent='请求失败：'+e;
  });
}
var NL=String.fromCharCode(10);
var LANG='fetch';
function sampleVal(p){
  if(p.def!==''&&p.def!=null){
    if(p.type==='int'||p.type==='long'){var n=parseInt(p.def,10);return isNaN(n)?p.def:n}
    if(p.type==='float'){var f=parseFloat(p.def);return isNaN(f)?p.def:f}
    if(p.type==='bool'){return p.def==='1'||p.def==='true'}
    return p.def;
  }
  if(p.type==='int'||p.type==='long') return 1;
  if(p.type==='float') return 1.5;
  if(p.type==='bool') return true;
  if(p.type==='array') return 'a,b';
  if(p.type==='enum') return (p.range&&p.range.length)?p.range[0]:'x';
  return 'hello';
}
function buildKv(m){
  var kv={s:m.service};
  m.params.forEach(function(p){kv[p.name]=sampleVal(p)});
  return kv;
}
function kvQuery(kv){
  var a=[];
  for(var k in kv){a.push(encodeURIComponent(k)+'='+encodeURIComponent(kv[k]))}
  return a.join('&');
}
function genCode(m,lang){
  var kv=buildKv(m);
  var url=location.origin+'/?s='+encodeURIComponent(m.service);
  delete kv.s;
  var form=kvQuery(kv);
  if(lang==='curl'){return 'curl "'+url+'" --data "'+form+'"'}
  if(lang==='fetch'){
    return ['fetch("'+url+'", {method:"POST", headers:{"Content-Type":"application/x-www-form-urlencoded"}, body:'+JSON.stringify(form)+'})',
      '  .then(function(r){return r.json()})',
      '  .then(function(j){',
      '    if(j.ret===200){ console.log(j.data) }',
      '    else{ console.error(j.msg) }',
      '  });'].join(NL);
  }
  if(lang==='axios'){
    return ['// 需先引入 axios',
      'axios.post("'+url+'", new URLSearchParams('+JSON.stringify(kv)+'))',
      '  .then(function(r){ console.log(r.data) })',
      '  .catch(function(e){ console.error(e) });'].join(NL);
  }
  if(lang==='python'){
    var pd=[];
    for(var k in kv){
      var v=kv[k];
      var repr=typeof v==='string'?("'"+v+"'"):(v===true?'True':(v===false?'False':v));
      pd.push("'"+k+"': "+repr);
    }
    return ['import requests',
      '',
      "r = requests.post('"+url+"', data={"+pd.join(', ')+'})',
      'print(r.json())'].join(NL);
  }
  // Markdown 文档
  var md=[];
  md.push('## '+m.service+(m.title&&m.title!==m.service?' '+m.title:''));
  if(m.desc){md.push(m.desc)}
  md.push('');
  md.push('- 请求：POST '+location.origin+'/?s='+encodeURIComponent(m.service));
  md.push('- 返回：`{ "ret": 200, "data": {...}, "msg": "" }`');
  if(m.params.length){
    md.push('');
    md.push('**参数**');
    md.push('');
    md.push('| 参数 | 类型 | 必填 | 默认 | 说明 |');
    md.push('| --- | --- | --- | --- | --- |');
    m.params.forEach(function(p){
      md.push('| '+p.name+' | '+p.type+' | '+(p.require?'是':'否')+' | '+(p.def||'-')+' | '+(p.desc||'')+' |');
    });
  }
  if(m.returnNote){
    md.push('');
    md.push('**返回字段**');
    m.returnNote.split(';').forEach(function(r2){r2=r2.trim();if(r2){md.push('- '+r2)}});
  }
  md.push('');
  md.push('请求示例（参数放在 POST 表单体中）：');
  md.push('```bash');
  md.push('curl "'+url+'" --data "'+form+'"');
  md.push('```');
  return md.join(NL);
}
function renderCode(){
  var m=byService(CUR);if(!m)return;
  var pre=document.getElementById('codeBlock');if(!pre)return;
  pre.textContent=genCode(m,LANG);
  var tabs=document.getElementById('langTabs');if(!tabs)return;
  tabs.querySelectorAll('.lang-tab').forEach(function(b){
    b.className='lang-tab'+(b.getAttribute('data-lang')===LANG?' on':'');
  });
}
function setLang(btn){LANG=btn.getAttribute('data-lang');renderCode()}
function copyText(t,btn,resetLabel){
  var done=function(){btn.textContent='已复制';setTimeout(function(){btn.textContent=resetLabel||'复制'},1500)};
  var fail=function(){btn.textContent='复制失败';setTimeout(function(){btn.textContent=resetLabel||'复制'},1500)};
  var legacy=function(){
    var ta=document.createElement('textarea');ta.value=t;ta.style.position='fixed';ta.style.opacity='0';
    document.body.appendChild(ta);ta.select();
    var ok=false;try{ok=document.execCommand('copy')}catch(e){}
    document.body.removeChild(ta);
    ok?done():fail();
  };
  if(navigator.clipboard&&window.isSecureContext){
    // clipboard API 失败（如页面未聚焦）时降级到 execCommand
    navigator.clipboard.writeText(t).then(done,function(){legacy()});
  }else{
    legacy();
  }
}
function copyCode(btn){copyText(document.getElementById('codeBlock').textContent,btn,'一键复制')}
function copyExample(btn){
  var m=byService(CUR);if(!m)return;
  copyText(genCode(m,'curl'),btn,'复制 curl');
}
document.getElementById('kw').addEventListener('input',draw);
document.getElementById('tk').addEventListener('input',function(){
  localStorage.setItem('pi_docs_token',this.value.trim());
});
document.getElementById('menu').addEventListener('click',function(ev){
  var g=ev.target&&ev.target.closest?ev.target.closest('.gt'):null;
  if(g){
    var k=g.getAttribute('data-g');
    FOLD[k]=!(FOLD[k]===true);
    saveFold();draw();
    return;
  }
  var b=ev.target&&ev.target.closest?ev.target.closest('.mi'):null;
  if(b){select(b.getAttribute('data-sv'))}
});
document.getElementById('main').addEventListener('click',function(ev){
  var b=ev.target&&ev.target.closest?ev.target.closest('.wslink'):null;
  if(b){select(b.getAttribute('data-sv'))}
});
init();
</script>
</body>
</html>
""";
    }
}
