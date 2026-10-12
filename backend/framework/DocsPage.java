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
body{font-family:"Microsoft YaHei","PingFang SC",Arial,sans-serif;background:#f5f7fa;color:#2c3e50}
.layout{display:flex;min-height:100vh}
.side{width:280px;background:#24292f;color:#cfd8dc;flex-shrink:0;display:flex;flex-direction:column}
.brand{padding:18px 16px;font-size:17px;color:#fff;font-weight:600;border-bottom:1px solid #3a414a}
.brand small{display:block;font-size:12px;color:#8b98a5;font-weight:400;margin-top:4px}
.search{margin:10px 12px;padding:8px 10px;border:1px solid #3a414a;border-radius:6px;background:#1b1f24;color:#fff;font-size:13px;outline:none}
.search:focus{border-color:#4f8cff}
.menu{flex:1;overflow-y:auto;padding:0 8px 20px}
.group{margin-top:12px}
.group-title{font-size:12px;color:#8b98a5;padding:4px 8px}
.mi{display:block;width:100%;text-align:left;padding:7px 10px;border:0;border-radius:6px;background:none;color:#cfd8dc;font-size:13px;cursor:pointer;margin:2px 0}
.mi:hover{background:#2f363e}
.mi.on{background:#1663c7;color:#fff}
.mi .sv{display:block;font-family:Consolas,monospace;font-size:12.5px}
.mi .tt{display:block;font-size:11px;opacity:.7;margin-top:2px}
.main{flex:1;padding:28px 34px 60px;max-width:980px}
h2.sv{font-family:Consolas,monospace;font-size:22px;color:#1663c7;word-break:break-all}
.sub{color:#7f8c8d;font-size:13px;margin:6px 0 18px;line-height:1.6}
.card{background:#fff;border-radius:10px;padding:18px 22px;margin-bottom:18px;box-shadow:0 1px 3px rgba(0,0,0,.06)}
.card h3{font-size:14px;margin-bottom:10px;color:#34495e}
table{width:100%;border-collapse:collapse;font-size:13px}
th,td{border:1px solid #e3e8ee;padding:7px 10px;text-align:left;vertical-align:top}
th{background:#f2f6fc;font-weight:600}
td code,.url code{font-family:Consolas,monospace;background:#f2f4f7;padding:1px 5px;border-radius:4px;font-size:12.5px}
.req{color:#e74c3c;font-weight:700}
.opt{color:#27ae60}
.url{background:#f8f9fb;border:1px solid #e3e8ee;border-radius:6px;padding:10px 12px;font-size:13px;word-break:break-all;line-height:1.7}
.url a{color:#1663c7}
.row{display:flex;gap:14px;margin:10px 0;align-items:center;flex-wrap:wrap}
.row label{font-size:13px;width:230px;flex-shrink:0}
.row input{flex:1;min-width:200px;padding:7px 10px;border:1px solid #d5dce4;border-radius:6px;font-size:13px;outline:none}
.row input:focus{border-color:#1663c7}
button.btn{background:#1663c7;color:#fff;border:0;border-radius:6px;padding:8px 22px;font-size:14px;cursor:pointer}
button.btn:hover{background:#0f51a4}
pre.resp{background:#1e242c;color:#a9dc76;border-radius:8px;padding:14px;font-size:13px;font-family:Consolas,monospace;overflow:auto;max-height:420px;white-space:pre-wrap;word-break:break-all;margin-top:12px}
.empty{padding:40px;color:#95a5a6}
.copy{font-size:12px;border:1px solid #b9c4cf;background:#fff;color:#57606a;border-radius:5px;padding:3px 10px;cursor:pointer;margin-left:8px}
@media (max-width:820px){.layout{flex-direction:column}.side{width:100%}.menu{max-height:240px}}
</style>
</head>
<body>
<div class="layout">
<aside class="side">
  <div class="brand">π 在线接口文档<small>自动生成 · 支持在线调试</small></div>
  <input id="kw" class="search" placeholder="搜索接口，如 Site / Demo">
  <nav id="menu" class="menu"></nav>
</aside>
<main id="main" class="main"><p class="empty">加载中...</p></main>
</div>
<script>
var APIS=[],CUR='';
function esc(s){var d=document.createElement('div');d.textContent=(s==null?'':String(s));return d.innerHTML.replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function allMethods(){var arr=[];APIS.forEach(function(c){c.methods.forEach(function(m){arr.push(m)})});return arr}
function byService(sv){var f=null;allMethods().forEach(function(m){if(m.service===sv)f=m});return f}

function init(){
  fetch('/apis').then(function(r){return r.json()}).then(function(j){
    APIS=j.data||[];
    draw();
    var ms=allMethods();
    if(ms.length){select(ms[0].service)}
    else{document.getElementById('main').innerHTML='<p class="empty">api 目录下还没有接口类</p>'}
  }).catch(function(){
    document.getElementById('main').innerHTML='<p class="empty">接口清单加载失败，请确认服务正常</p>';
  });
}

function draw(){
  var kw=document.getElementById('kw').value.trim().toLowerCase(),h='';
  APIS.forEach(function(c){
    var ms=c.methods.filter(function(m){
      if(!kw)return true;
      return (m.service+' '+m.title+' '+m.desc).toLowerCase().indexOf(kw)>=0;
    });
    if(!ms.length)return;
    h+='<div class="group"><div class="group-title">'+esc(c.class)+(c.title&&c.title!==c.class?' · '+esc(c.title):'')+'</div>';
    ms.forEach(function(m){
      h+='<button class="mi'+(m.service===CUR?' on':'')+'" data-sv="'+m.service+'">'
        +'<span class="sv">'+esc(m.service)+'</span><span class="tt">'+esc(m.title)+'</span></button>';
    });
    h+='</div>';
  });
  document.getElementById('menu').innerHTML=h||'<p class="empty" style="padding:12px">无匹配接口</p>';
}

function select(sv){
  CUR=sv;draw();
  var m=byService(sv);if(!m)return;
  var h='';
  h+='<h2 class="sv">'+esc(m.service)+'</h2>';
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

  var url=sampleUrl(m);
  h+='<div class="card"><h3>请求示例 <button class="copy" onclick="copyUrl(this)">复制</button></h3>'
    +'<div class="url" id="exurl"><code>GET <a href="'+url+'" target="_blank">'+esc(url)+'</a></code></div></div>';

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
}

function sampleUrl(m){
  var qs='s='+encodeURIComponent(m.service);
  m.params.forEach(function(p){if(p.def)qs+='&'+encodeURIComponent(p.name)+'='+encodeURIComponent(p.def)});
  return location.origin+'/?'+qs;
}
function testUrl(m){
  var qs='s='+encodeURIComponent(m.service);
  m.params.forEach(function(p){
    var el=document.getElementById('p_'+p.name);
    if(el&&el.value!=='')qs+='&'+encodeURIComponent(p.name)+'='+encodeURIComponent(el.value);
  });
  return location.origin+'/?'+qs;
}
function sendTest(){
  var m=byService(CUR);if(!m)return;
  var url=testUrl(m),resp=document.getElementById('resp');
  resp.style.display='block';resp.textContent='请求中...';
  fetch(url).then(function(r){
    return r.text().then(function(t){return {ok:r.ok,t:t}});
  }).then(function(o){
    var p;
    try{p=JSON.stringify(JSON.parse(o.t),null,2)}catch(e){p=o.t}
    resp.textContent=p;
  }).catch(function(e){
    resp.textContent='请求失败：'+e;
  });
  var link=document.getElementById('exurl');
  if(link)link.innerHTML='<code>GET <a href="'+url+'" target="_blank">'+esc(url)+'</a></code>';
}
function copyUrl(btn){
  var t=document.getElementById('exurl').textContent.replace(/^GET\\s*/,'').trim();
  if(navigator.clipboard)navigator.clipboard.writeText(t);
  btn.textContent='已复制';setTimeout(function(){btn.textContent='复制'},1500);
}
document.getElementById('kw').addEventListener('input',draw);
document.getElementById('menu').addEventListener('click',function(ev){
  var b=ev.target&&ev.target.closest?ev.target.closest('.mi'):null;
  if(b){select(b.getAttribute('data-sv'))}
});
init();
</script>
</body>
</html>
""";
    }
}
