package framework;

/**
 * /admin 权限管理页：登录、用户管理、权限组管理、API 分组、接口授权、在线会话。
 * 纯内嵌 HTML/CSS/JS，离线可用（内嵌 JS 用事件委托，避免文本块反斜杠转义）。
 */
public final class AdminPage {

    private AdminPage() {
    }

    public static String html() {
        return """
<!DOCTYPE html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>π 权限管理</title>
<style>
*{margin:0;padding:0;box-sizing:border-box}
body{font-family:"Microsoft YaHei","PingFang SC",Arial,sans-serif;background:#f5f7fa;color:#2c3e50;font-size:14px}
.top{background:#24292f;color:#fff;padding:14px 26px;display:flex;align-items:center;gap:16px}
.top .brand{font-size:17px;font-weight:600}
.top .who{font-size:13px;color:#8b98a5}
.top .sp{flex:1}
.top button{background:#1663c7;color:#fff;border:0;border-radius:6px;padding:6px 16px;font-size:13px;cursor:pointer}
.tabs{background:#fff;border-bottom:1px solid #e3e8ee;padding:0 26px;display:flex;gap:4px;flex-wrap:wrap}
.tab{border:0;background:none;padding:12px 16px;font-size:14px;cursor:pointer;color:#57606a;border-bottom:2px solid transparent}
.tab.on{color:#1663c7;font-weight:600;border-bottom-color:#1663c7}
main{padding:22px 26px 60px;max-width:1100px}
.card{background:#fff;border-radius:10px;padding:18px 22px;margin-bottom:16px;box-shadow:0 1px 3px rgba(0,0,0,.06)}
.card h3{font-size:14px;margin-bottom:12px;color:#34495e}
table{width:100%;border-collapse:collapse;font-size:13px}
th,td{border:1px solid #e3e8ee;padding:7px 10px;text-align:left;vertical-align:top}
th{background:#f2f6fc;font-weight:600}
td code,.pill{font-family:Consolas,monospace;background:#f2f4f7;padding:1px 5px;border-radius:4px;font-size:12.5px}
input,select{padding:7px 10px;border:1px solid #d5dce4;border-radius:6px;font-size:13px;outline:none;margin:2px 4px 2px 0}
input:focus,select:focus{border-color:#1663c7}
button.btn{background:#1663c7;color:#fff;border:0;border-radius:6px;padding:7px 18px;font-size:13px;cursor:pointer;margin:2px 4px 2px 0}
button.btn:hover{background:#0f51a4}
button.mini{background:#fff;color:#57606a;border:1px solid #c4cfda;border-radius:5px;padding:4px 10px;font-size:12px;cursor:pointer;margin:2px 2px 2px 0}
button.mini:hover{border-color:#1663c7;color:#1663c7}
button.danger{color:#c0392b}
.muted{color:#95a5a6;font-size:12px}
.stat{display:inline-block;background:#fff;border-radius:10px;padding:14px 22px;margin:0 10px 10px 0;box-shadow:0 1px 3px rgba(0,0,0,.06)}
.stat b{display:block;font-size:22px;color:#1663c7}
.stat span{font-size:12px;color:#95a5a6}
.bpub{color:#27ae60}.blogin{color:#e67e22}.bgrp{color:#c0392b}
label.ck{display:inline-block;background:#f2f6fc;border:1px solid #d5dce4;border-radius:6px;padding:5px 10px;margin:3px 6px 3px 0;font-size:13px;cursor:pointer}
label.ck input{margin-right:4px}
#loginView{max-width:360px;margin:90px auto}
#loginView h1{font-size:20px;margin-bottom:6px}
#loginView p{color:#7f8c8d;font-size:13px;margin-bottom:16px}
#loginView input{width:100%;margin:6px 0}
#loginView button{width:100%;margin-top:10px;padding:10px}
.editor{background:#f8fbff;border:1px solid #c9dcff;border-radius:8px;padding:14px 16px;margin:10px 0}
.editor h4{font-size:13px;margin-bottom:8px}
.err{color:#c0392b;font-size:13px;margin-top:8px}
.empty{padding:30px;color:#95a5a6;text-align:center}
</style>
</head>
<body>
<div id="loginView" style="display:none">
  <div class="card">
    <h1>π 权限管理</h1>
    <p>登录 admin 账号管理用户、权限组与接口授权（默认账号 admin / admin123）</p>
    <input id="lu" placeholder="用户名">
    <input id="lp" type="password" placeholder="密码" onkeydown="if(event.key==='Enter')doLogin()">
    <button class="btn" onclick="doLogin()">登 录</button>
    <div class="err" id="lerr"></div>
  </div>
</div>
<div id="appView" style="display:none">
  <div class="top">
    <div class="brand">π 权限管理</div>
    <a href="/docs" style="color:#8b98a5;font-size:13px">接口文档 →</a>
    <div class="sp"></div>
    <div class="who" id="who"></div>
    <button onclick="doLogout()">退出登录</button>
  </div>
  <nav class="tabs" id="tabs"></nav>
  <main id="tabBody"><p class="empty">加载中...</p></main>
</div>
<script>
var TOKEN=localStorage.getItem('pi_admin_token')||'';
var WHO='';
var TAB='overview';
var CACHE={users:[],groups:[],apiGroups:[],rules:null,apis:[],sessions:[]};
var NL=String.fromCharCode(10);

function esc(s){var d=document.createElement('div');d.textContent=(s==null?'':String(s));return d.innerHTML.replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function el(id){return document.getElementById(id)}

function api(svc,params,cb){
  var qs='s='+encodeURIComponent(svc);
  for(var k in params){if(params[k]!==''&&params[k]!=null)qs+='&'+encodeURIComponent(k)+'='+encodeURIComponent(params[k])}
  if(TOKEN)qs+='&token='+encodeURIComponent(TOKEN);
  fetch('/?'+qs).then(function(r){return r.json()}).then(function(j){
    if(j.ret===200){cb(j.data)}
    else if(j.ret===401){forceLogout(j.msg)}
    else{alert(j.msg||('ret='+j.ret))}
  }).catch(function(e){alert('请求失败：'+e)});
}

function doLogin(){
  var u=el('lu').value.trim(),p=el('lp').value;
  if(!u||!p){el('lerr').textContent='请输入用户名和密码';return}
  el('lerr').textContent='';
  fetch('/?s=Auth.Login&username='+encodeURIComponent(u)+'&password='+encodeURIComponent(p))
    .then(function(r){return r.json()}).then(function(j){
    if(j.ret===200){TOKEN=j.data.token;WHO=j.data.username;localStorage.setItem('pi_admin_token',TOKEN);enter()}
    else{el('lerr').textContent=j.msg||'登录失败'}
  }).catch(function(e){el('lerr').textContent='请求失败：'+e});
}
function doLogout(){
  api('Auth.Logout',{},function(){forceLogout('已退出')});
}
function forceLogout(msg){
  TOKEN='';localStorage.removeItem('pi_admin_token');
  el('appView').style.display='none';
  el('loginView').style.display='block';
  if(msg)el('lerr').textContent=msg;
}

function enter(){
  el('loginView').style.display='none';
  el('appView').style.display='block';
  el('who').textContent='当前登录：'+WHO+(WHO==='admin'?'（超级管理员）':'');
  drawTabs();
  loadTab('overview');
}

var TABS=[['overview','概览'],['users','用户'],['groups','权限组'],['apigroups','API 分组'],['rules','接口授权'],['sessions','在线会话']];
function drawTabs(){
  var h='';
  TABS.forEach(function(t){h+='<button class="tab'+(TAB===t[0]?' on':'')+'" data-tab="'+t[0]+'">'+t[1]+'</button>'});
  el('tabs').innerHTML=h;
}
function loadTab(t){
  TAB=t;drawTabs();
  var body=el('tabBody');
  body.innerHTML='<p class="empty">加载中...</p>';
  if(t==='overview'){
    api('Admin.Overview',{},function(d){
      var h='<div class="card"><h3>系统概览</h3>';
      h+='<div class="stat"><b>'+d.users+'</b><span>用户</span></div>';
      h+='<div class="stat"><b>'+d.groups+'</b><span>权限组</span></div>';
      h+='<div class="stat"><b>'+d.apiGroups+'</b><span>API 分组</span></div>';
      h+='<div class="stat"><b>'+d.serviceRules+'</b><span>接口级规则</span></div>';
      h+='<div class="stat"><b>'+d.apiGroupRules+'</b><span>分组级规则</span></div>';
      h+='<div class="stat"><b>'+d.online+'</b><span>在线会话</span></div>';
      h+='<div class="stat"><b>'+d.tokenExpireHours+'h</b><span>token 有效期</span></div>';
      h+='</div>';
      h+='<div class="card"><h3>权限模型说明</h3><p style="line-height:1.9;font-size:13px;color:#57606a">'
        +'接口的生效权限按优先级判定：<b>接口级规则</b>（精确到 类.方法，优先级最高）&gt; '
        +'<b>API 分组规则</b>（按分组批量授权，命中多条取并集）&gt; <b>默认公开</b>。<br>'
        +'访问级别：<span class="bpub">public 公开</span> / <span class="blogin">login 需登录</span> / '
        +'<span class="bgrp">groups 需登录且属于指定权限组</span>；admin 组为超级管理员，永远拥有全部权限。<br>'
        +'调用受控接口时携带 token（Header <code>token</code> / <code>Authorization: Bearer</code> / 参数 <code>token</code>）。</p></div>';
      body.innerHTML=h;
    });
  }
  else if(t==='users'){
    api('Admin.UserList',{},function(us){api('Admin.GroupList',{},function(gs){
      CACHE.users=us;CACHE.groups=gs;
      var h='<div class="card"><h3>新建用户</h3>'
        +'<input id="nu" placeholder="用户名"><input id="np" type="password" placeholder="密码（至少6位）"><select id="ng">';
      gs.forEach(function(g){h+='<option>'+esc(g.name)+'</option>'});
      h+='</select><button class="btn" data-a="user-add">创建</button></div>';
      h+='<div class="card"><h3>用户列表</h3><table><tr><th>用户名</th><th>权限组</th><th>创建时间</th><th>操作</th></tr>';
      us.forEach(function(u){
        var d=u.createdAt?new Date(u.createdAt*1000).toLocaleString():'-';
        h+='<tr><td><code>'+esc(u.username)+'</code>'+(u.username==='admin'?' <span class="muted">内置</span>':'')+'</td>'
          +'<td><select data-a="user-gsel" data-u="'+esc(u.username)+'">';
        gs.forEach(function(g){h+='<option'+(g.name===u.group?' selected':'')+'>'+esc(g.name)+'</option>'});
        h+='</select></td><td class="muted">'+esc(d)+'</td><td>'
          +'<button class="mini" data-a="user-pwd" data-u="'+esc(u.username)+'">重置密码</button>'
          +'<button class="mini danger" data-a="user-del" data-u="'+esc(u.username)+'">删除</button></td></tr>';
      });
      h+='</table><p class="muted" style="margin-top:8px">切换权限组下拉框即改组（立即生效，无需重新登录）</p></div>';
      body.innerHTML=h;
    })});
  }
  else if(t==='groups'){
    api('Admin.GroupList',{},function(gs){api('Admin.UserList',{},function(us){
      CACHE.groups=gs;
      var h='<div class="card"><h3>新建权限组</h3>'
        +'<input id="gn" placeholder="组名，如：爬虫组"><input id="gd" placeholder="说明（可选）" style="width:280px">'
        +'<button class="btn" data-a="group-add">创建</button></div>';
      h+='<div class="card"><h3>权限组列表</h3><table><tr><th>组名</th><th>说明</th><th>用户数</th><th>操作</th></tr>';
      gs.forEach(function(g){
        var n=0;us.forEach(function(u){if(u.group===g.name)n++});
        h+='<tr><td><code>'+esc(g.name)+'</code>'+(g.name==='admin'?' <span class="muted">内置超管</span>':'')+'</td>'
          +'<td>'+esc(g.desc||'')+'</td><td>'+n+'</td><td>'
          +'<button class="mini" data-a="group-desc" data-g="'+esc(g.name)+'">改说明</button>'
          +(g.name!=='admin'?'<button class="mini danger" data-a="group-del" data-g="'+esc(g.name)+'">删除</button>':'')
          +'</td></tr>';
      });
      h+='</table><p class="muted" style="margin-top:8px">组删除前需先移走组内用户；引用该组的授权规则会同步清理</p></div>';
      body.innerHTML=h;
    })});
  }
  else if(t==='apigroups'){
    api('Admin.ApiGroupList',{},function(ags){api('Admin.GroupList',{},function(gs){api('Admin.RuleList',{},function(rs){
      CACHE.apiGroups=ags;CACHE.groups=gs;CACHE.rules=rs;
      var h='<div class="card"><h3>新建 API 分组</h3>'
        +'<input id="an" placeholder="分组名，如：爬虫接口">'
        +'<input id="aa" placeholder="接口列表，逗号分隔，如 Crawler.*,Report.Export" style="width:420px">'
        +'<input id="ad" placeholder="说明（可选）" style="width:200px">'
        +'<button class="btn" data-a="ag-add">创建</button>'
        +'<p class="muted" style="margin-top:6px">成员支持 类.方法 精确匹配与 类.* 整类通配（忽略大小写）</p></div>';
      ags.forEach(function(g){
        var rule=null;
        (rs.apiGroupRules||[]).forEach(function(r){if(r.target===g.name)rule=r});
        h+='<div class="card"><h3>'+esc(g.name)+(g.desc?' <span class="muted">'+esc(g.desc)+'</span>':'')+'</h3>';
        h+='<p style="margin-bottom:8px">成员：<code>'+esc(g.apis.join(', '))+'</code></p>';
        h+='<div class="editor">';
        h+='<h4>分组授权（对组内全部未配置接口级规则的接口生效）：';
        h+='当前 '+badge(rule?rule.access:'public',rule?rule.allowGroups:[]);
        h+=' <button class="mini" data-a="ag-apis" data-g="'+esc(g.name)+'" data-apis="'+esc(g.apis.join(','))+'">编辑成员</button>'
          +'<button class="mini danger" data-a="ag-del" data-g="'+esc(g.name)+'">删除分组</button></h4>';
        h+=accessForm('ag',g.name,rule);
        h+='</div></div>';
      });
      if(!ags.length)h+='<div class="card"><p class="empty">还没有 API 分组</p></div>';
      body.innerHTML=h;
    })})});
  }
  else if(t==='rules'){
    fetch('/apis').then(function(r){return r.json()}).then(function(j){
      api('Admin.RuleList',{},function(rs){api('Admin.GroupList',{},function(gs){
        CACHE.rules=rs;CACHE.groups=gs;
        var byTarget={};
        (rs.serviceRules||[]).forEach(function(r){byTarget[r.target.toLowerCase()]=r});
        var h='<p class="muted" style="margin-bottom:12px">精确配置单个接口的访问权限（优先级最高）。未配置的接口走 API 分组规则或默认公开。'
          +'内置接口（Auth / Admin / Database）的权限由框架固定——admin 账号默认拥有全部权限——配置对它们不生效，故不展示。</p>';
        (j.data||[]).forEach(function(c){
          var ms=c.methods.filter(function(m){return !(m.access&&(''+(m.access.source||'')).indexOf('内置')===0)});
          if(!ms.length)return;
          h+='<div class="card"><h3>'+esc(c.class)+' <span class="muted">'+esc(c.title||'')+'</span></h3>';
          h+='<table><tr><th style="width:240px">接口</th><th>标题</th><th style="width:200px">生效权限</th><th style="width:120px">操作</th></tr>';
          ms.forEach(function(m){
            var r=byTarget[m.service.toLowerCase()];
            h+='<tr><td><code>'+esc(m.service)+'</code></td><td>'+esc(m.title||'')+'</td>'
              +'<td>'+badge(m.access&&m.access.access,m.access&&m.access.allowGroups)
              +'<div class="muted">'+esc(m.access?m.access.source:'')+'</div></td>'
              +'<td><button class="mini" data-a="rule-edit" data-sv="'+esc(m.service)+'">配置</button></td></tr>';
          });
          h+='</table></div>';
        });
        h+='<div class="card" id="ruleEditor" style="display:none"></div>';
        body.innerHTML=h;
      })});
    });
  }
  else if(t==='sessions'){
    api('Admin.SessionList',{},function(ss){
      CACHE.sessions=ss;
      var h='<div class="card"><h3>在线会话（'+ss.length+'）</h3>';
      if(!ss.length){h+='<p class="empty">暂无在线会话</p>'}
      else{
        h+='<table><tr><th>用户</th><th>权限组</th><th>登录时间</th><th>过期时间</th><th>token</th><th>操作</th></tr>';
        ss.forEach(function(s){
          h+='<tr><td><code>'+esc(s.username)+'</code></td><td>'+esc(s.group)+'</td>'
            +'<td class="muted">'+new Date(s.loginAt*1000).toLocaleString()+'</td>'
            +'<td class="muted">'+new Date(s.expireAt*1000).toLocaleString()+'</td>'
            +'<td><code>'+esc(s.token.substring(0,12))+'…</code></td>'
            +'<td><button class="mini danger" data-a="ss-kick" data-t="'+esc(s.token)+'">踢下线</button></td></tr>';
        });
        h+='</table>';
      }
      h+='</div>';
      body.innerHTML=h;
    });
  }
}

function badge(access,groups){
  if(access==='login')return '<span class="blogin">🔒 需登录</span>';
  if(access==='groups')return '<span class="bgrp">👥 '+esc((groups||[]).join(' / '))+'</span>';
  return '<span class="bpub">🌐 公开</span>';
}

function accessForm(kind,name,rule){
  var acc=rule?rule.access:'none';
  var h='<div class="'+(kind==='ag'?'':'editor')+'" id="f_'+kind+'_'+esc(name)+'">'
    +'<label class="ck"><input type="radio" name="'+kind+'_'+esc(name)+'" value="none"'+(acc==='none'?' checked':'')+'>跟随默认（删除规则）</label>'
    +'<label class="ck"><input type="radio" name="'+kind+'_'+esc(name)+'" value="public"'+(acc==='public'?' checked':'')+'>公开</label>'
    +'<label class="ck"><input type="radio" name="'+kind+'_'+esc(name)+'" value="login"'+(acc==='login'?' checked':'')+'>需登录</label>'
    +'<label class="ck"><input type="radio" name="'+kind+'_'+esc(name)+'" value="groups"'+(acc==='groups'?' checked':'')+'>限权限组</label>'
    +'<div style="margin-top:8px" id="gs_'+kind+'_'+esc(name)+'">';
  CACHE.groups.forEach(function(g){
    if(g.name==='admin')return; // admin 组为超级管理员永远放行，不参与「限权限组」授权配置
    var on=rule&&rule.allowGroups&&rule.allowGroups.indexOf(g.name)>=0;
    h+='<label class="ck"><input type="checkbox" data-gname="'+esc(g.name)+'"'+(on?' checked':'')+'>'+esc(g.name)+'</label>';
  });
  h+='</div><button class="btn" data-a="'+kind+'-save" data-g="'+esc(name)+'">保存</button>';
  if(kind==='ag')h+='<span class="muted" style="margin-left:8px">选「跟随默认」即删除该分组的授权规则</span>';
  h+='</div>';
  return h;
}

function saveRule(kind,name){
  var wrap=el('f_'+kind+'_'+name);
  if(!wrap)return;
  var acc=null;
  wrap.querySelectorAll('input[type=radio]').forEach(function(r){if(r.checked)acc=r.value});
  var gs=[];
  if(acc==='groups'){
    wrap.querySelectorAll('input[type=checkbox]').forEach(function(c){if(c.checked)gs.push(c.getAttribute('data-gname'))});
    if(!gs.length){alert('请至少勾选一个权限组');return}
  }
  var svc=kind==='ag'?'Admin.RuleSetApiGroup':'Admin.RuleSetService';
  var p={access:acc,allowGroups:gs.join(',')};
  if(kind==='ag')p.apiGroup=name;else p.service=name;
  if(acc==='none'){
    svc=kind==='ag'?'Admin.RuleDelApiGroup':'Admin.RuleDelService';
    p={};if(kind==='ag')p.apiGroup=name;else p.service=name;
  }
  api(svc,p,function(){loadTab(TAB)});
}

function openRuleEditor(sv){
  var box=el('ruleEditor');
  var r=null;
  (CACHE.rules.serviceRules||[]).forEach(function(x){if(x.target.toLowerCase()===sv.toLowerCase())r=x});
  box.style.display='block';
  var h='<h4>配置接口权限：<code>'+esc(sv)+'</code></h4>';
  h+=accessForm('sv',sv,r);
  box.innerHTML=h;
  box.scrollIntoView({behavior:'smooth'});
}

// ---------------- 事件委托 ----------------
document.body.addEventListener('click',function(ev){
  var b=ev.target.closest?ev.target.closest('button'):null;
  if(!b)return;
  var a=b.getAttribute('data-a');
  if(!a)return;
  var u=b.getAttribute('data-u'),g=b.getAttribute('data-g'),sv=b.getAttribute('data-sv');
  if(a==='user-add'){
    api('Admin.UserAdd',{username:el('nu').value.trim(),password:el('np').value,group:el('ng').value},function(){loadTab('users')});
  }
  else if(a==='user-del'){
    if(confirm('确定删除用户 '+u+' ？其登录将立即失效'))api('Admin.UserDel',{username:u},function(){loadTab('users')});
  }
  else if(a==='user-pwd'){
    var np=prompt('为用户 '+u+' 设置新密码（至少6位，保存后其全部登录下线）：','');
    if(np)api('Admin.UserResetPassword',{username:u,newPassword:np},function(){alert('已重置')});
  }
  else if(a==='group-add'){
    api('Admin.GroupAdd',{name:el('gn').value.trim(),desc:el('gd').value.trim()},function(){loadTab('groups')});
  }
  else if(a==='group-del'){
    if(confirm('确定删除权限组 '+g+' ？'))api('Admin.GroupDel',{name:g},function(){loadTab('groups')});
  }
  else if(a==='group-desc'){
    var d=prompt('新的组说明：','');
    if(d!=null)api('Admin.GroupSetDesc',{name:g,desc:d},function(){loadTab('groups')});
  }
  else if(a==='ag-add'){
    api('Admin.ApiGroupAdd',{name:el('an').value.trim(),apis:el('aa').value.trim(),desc:el('ad').value.trim()},function(){loadTab('apigroups')});
  }
  else if(a==='ag-del'){
    if(confirm('确定删除 API 分组 '+g+' ？其授权规则一并删除'))api('Admin.ApiGroupDel',{name:g},function(){loadTab('apigroups')});
  }
  else if(a==='ag-apis'){
    var ns=prompt('分组成员（逗号分隔，支持 类.* 通配）：',b.getAttribute('data-apis')||'');
    if(ns)api('Admin.ApiGroupSetApis',{name:g,apis:ns},function(){loadTab('apigroups')});
  }
  else if(a==='ag-save'){saveRule('ag',g)}
  else if(a==='sv-save'){saveRule('sv',g)}
  else if(a==='rule-edit'){openRuleEditor(sv)}
  else if(a==='ss-kick'){
    if(confirm('确定踢下线该会话？'))api('Admin.SessionKick',{token:b.getAttribute('data-t')},function(){loadTab('sessions')});
  }
});
document.body.addEventListener('change',function(ev){
  var t=ev.target;
  if(t&&t.getAttribute&&t.getAttribute('data-a')==='user-gsel'){
    api('Admin.UserSetGroup',{username:t.getAttribute('data-u'),group:t.value},function(){loadTab('users')});
  }
});
el('tabs').addEventListener('click',function(ev){
  var b=ev.target.closest?ev.target.closest('.tab'):null;
  if(b)loadTab(b.getAttribute('data-tab'));
});

// ---------------- 启动 ----------------
if(TOKEN){
  fetch('/?s=Auth.Me&token='+encodeURIComponent(TOKEN)).then(function(r){return r.json()}).then(function(j){
    if(j.ret===200){WHO=j.data.username;enter()}
    else{forceLogout(j.ret===401?'登录已过期，请重新登录':'')}
  }).catch(function(){forceLogout('服务不可用')});
}else{
  el('loginView').style.display='block';
}
</script>
</body>
</html>
""";
    }
}
