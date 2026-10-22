"""MCP protocol and tool contracts with synthetic exchanges and in-memory fixtures.

The Java harness runs from an empty temporary directory, never starts HttpServer,
never reads production configuration, and shadows Db with a narrowly allowlisted
in-memory credential store that rejects every other SQL statement.
This validates protocol/adapter behavior, not production MySQL or a desktop client.
Run: python -B -X utf8 backend/tests/mcp_protocol.py
"""
from pathlib import Path
import json
import os
import shutil
import subprocess
import tempfile


DB_FIXTURE = r'''
package framework;
import java.util.*;
public final class Db {
 public static int accesses,unexpected;
 public static final Map<String,Map<String,Object>> credentials=new LinkedHashMap<>(),receipts=new LinkedHashMap<>();
 private static AssertionError blocked(){unexpected++;return new AssertionError("SQL outside in-memory MCP credential fixture");}
 public static synchronized boolean enabled(){throw blocked();}
 public static synchronized Map<String,Object> info(){return Map.of("database","mcp-no-database-fixture");}
 public static List<Map<String,Object>> query(String sql,Object... args){
  accesses++;
  if(sql.equals("SELECT id,username,owner_version,name,secret_hash,scopes,created_at,expires_at,revoked_at FROM auth_mcp_credential WHERE id = ?")){
   var row=credentials.get(String.valueOf(args[0]));return row==null?List.of():List.of(new LinkedHashMap<>(row));
  }
  if(sql.equals("SELECT id,username,owner_version,name,created_at,expires_at,revoked_at FROM auth_mcp_credential WHERE username = ? LIMIT 1")||sql.equals("SELECT id FROM auth_mcp_credential WHERE username = ? LIMIT 1")){
   var rows=new ArrayList<Map<String,Object>>();for(var row:credentials.values())if(args[0].equals(row.get("username")))rows.add(new LinkedHashMap<>(row));return rows;
  }
  if(sql.equals("SELECT request_hash,state,result_json FROM auth_mcp_write_receipt WHERE receipt_key = ?")){
   var row=receipts.get(String.valueOf(args[0]));return row==null?List.of():List.of(new LinkedHashMap<>(row));
  }
  throw blocked();
 }
 public static Map<String,Object> execute(String sql,Object... args){
  accesses++;
  if(sql.startsWith("CREATE TABLE IF NOT EXISTS auth_mcp_credential (")&&sql.endsWith(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"))return Map.of("affectedRows",0,"insertId",0);
  if(sql.startsWith("CREATE TABLE IF NOT EXISTS auth_mcp_write_receipt (")&&sql.endsWith(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"))return Map.of("affectedRows",0,"insertId",0);
  if(sql.equals("INSERT INTO auth_mcp_credential (id,username,owner_version,name,secret_hash,scopes,created_at,expires_at,revoked_at) VALUES (?,?,?,?,?,?,?,?,0) ON DUPLICATE KEY UPDATE id=VALUES(id),owner_version=VALUES(owner_version),name=VALUES(name),secret_hash=VALUES(secret_hash),scopes=VALUES(scopes),created_at=VALUES(created_at),expires_at=VALUES(expires_at),revoked_at=0")){
   credentials.values().removeIf(row->args[1].equals(row.get("username")));
   String[] names={"id","username","owner_version","name","secret_hash","scopes","created_at","expires_at"};var row=new LinkedHashMap<String,Object>();for(int i=0;i<names.length;i++)row.put(names[i],args[i]);row.put("revoked_at",0L);credentials.put(String.valueOf(args[0]),row);return Map.of("affectedRows",1,"insertId",0);
  }
  if(sql.equals("UPDATE auth_mcp_credential SET revoked_at = ? WHERE id = ? AND username = ? AND revoked_at = 0")){
   var row=credentials.get(String.valueOf(args[1]));if(row!=null&&args[2].equals(row.get("username"))&&((Number)row.get("revoked_at")).longValue()==0){row.put("revoked_at",args[0]);return Map.of("affectedRows",1,"insertId",0);}return Map.of("affectedRows",0,"insertId",0);
  }
  if(sql.equals("DELETE FROM auth_mcp_write_receipt WHERE state='done' AND expires_at < ?")){
   long now=((Number)args[0]).longValue();receipts.values().removeIf(row->"done".equals(row.get("state"))&&((Number)row.get("expires_at")).longValue()<now);return Map.of("affectedRows",0,"insertId",0);
  }
  if(sql.equals("INSERT INTO auth_mcp_write_receipt (receipt_key,request_hash,username,client_id,tool,state,result_json,created_at,expires_at) VALUES (?,?,?,?,?,'pending','',?,?)")){
   String[] names={"receipt_key","request_hash","username","client_id","tool","created_at","expires_at"};var row=new LinkedHashMap<String,Object>();for(int i=0;i<names.length;i++)row.put(names[i],args[i]);row.put("state","pending");row.put("result_json","");if(receipts.putIfAbsent(String.valueOf(args[0]),row)!=null)throw new AssertionError("duplicate receipt reservation");return Map.of("affectedRows",1,"insertId",0);
  }
  if(sql.equals("UPDATE auth_mcp_write_receipt SET state='done',result_json=? WHERE receipt_key=? AND request_hash=? AND state='pending'")){
   var row=receipts.get(String.valueOf(args[1]));if(row!=null&&args[2].equals(row.get("request_hash"))&&"pending".equals(row.get("state"))){row.put("state","done");row.put("result_json",args[0]);return Map.of("affectedRows",1,"insertId",0);}return Map.of("affectedRows",0,"insertId",0);
  }
  throw blocked();
 }
 public static Object cell(String sql,Object... args){accesses++;if(sql.equals("SELECT COUNT(*) FROM auth_mcp_write_receipt"))return receipts.size();throw blocked();}
 public static synchronized MySql.Result run(String sql,Object... args){throw blocked();}
 public static synchronized Map<String,Object> ping(){throw blocked();}
 public static synchronized void reload(){throw blocked();}
 public static void txBegin(){throw blocked();}
 public static void txCommit(){throw blocked();}
 public static void txRollback(){throw blocked();}
 public static synchronized void close(){}
}
'''


SOURCE = r'''
package framework;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.*;
import java.util.*;

public final class McpProtocolTest {
 static int checks;
 static void check(boolean ok,String text){checks++;if(!ok)throw new AssertionError(text);}
 @SuppressWarnings("unchecked") static Map<String,Object> map(Object value){return value instanceof Map<?,?>?(Map<String,Object>)value:new LinkedHashMap<>();}
 @SuppressWarnings("unchecked") static List<Map<String,Object>> rows(Object value){return value instanceof List<?>?(List<Map<String,Object>>)value:List.of();}
 static long n(Object value){return value instanceof Number number?number.longValue():0;}
 static class Exchange extends HttpExchange {
  final Headers request=new Headers(),response=new Headers();
  final InputStream body;final ByteArrayOutputStream result=new ByteArrayOutputStream();
  String verb="POST";int status;
  Exchange(byte[] body){this(new ByteArrayInputStream(body));}
  Exchange(InputStream body){this.body=body;request.set("Host","localhost:8080");request.set("Content-Type","application/json");request.set("Accept","application/json, text/event-stream");}
  public Headers getRequestHeaders(){return request;}public Headers getResponseHeaders(){return response;}
  public URI getRequestURI(){return URI.create("/mcp");}public String getRequestMethod(){return verb;}
  public HttpContext getHttpContext(){return null;}public void close(){}
  public InputStream getRequestBody(){return body;}public OutputStream getResponseBody(){return result;}
  public void sendResponseHeaders(int code,long length){status=code;}
  public InetSocketAddress getRemoteAddress(){return new InetSocketAddress("127.0.0.1",12345);}
  public InetSocketAddress getLocalAddress(){return new InetSocketAddress("127.0.0.1",8080);}
  public int getResponseCode(){return status;}public String getProtocol(){return "HTTP/1.1";}
  public Object getAttribute(String key){return null;}public void setAttribute(String key,Object value){}
  public void setStreams(InputStream input,OutputStream output){}public HttpPrincipal getPrincipal(){return null;}
  Map<String,Object> json(){return result.size()==0?Map.of():Json.readMap(result.toString(StandardCharsets.UTF_8));}
 }
 static class FixtureServer extends ApiServer {
  String lastService;Map<String,String> lastArgs=Map.of();int invokes,writes,deviceWrites,deviceQueries,artifactDenial=404;String deviceStatus="succeeded";boolean denyArtifact;String draftContent="class TaskClass:\n def run(self): pass\n";long draftRevision=1;
  boolean extraDraft;
  final Map<String,Object> device=new LinkedHashMap<>(Map.of("id",1,"name","fixture-phone","username","runner","online",0,"enabled",1,"lastOnlineAt",1,"taskOk",0,"taskFail",0,"runningNow",0));
  final Map<String,Object> unrelatedDevice=new LinkedHashMap<>(Map.of("id",2,"name","other-phone","username","other-runner","online",0,"enabled",1,"lastOnlineAt",1));
  List<Long> bindingIds=List.of();
  List<Map<String,Object>> logRows=List.of(Map.of("id",41,"line","line one","createdAt",100),Map.of("id",42,"line","error fixture","createdAt",101));
  FixtureServer(){super(0);}
  @Override ApiResult invoke(String service,Map<String,String> raw,String token){
   invokes++;
   lastService=service.toLowerCase(Locale.ROOT);lastArgs=new LinkedHashMap<>(raw);
   AuthManager.Session session=AuthManager.session(token);
   if(session==null)return ApiResult.fail(401,"fixture login required");
   if(lastService.startsWith("devicedebug.")){
    check(!Thread.holdsLock(AuthManager.class)&&!Thread.holdsLock(Db.class),"remote operations never execute under global Auth/DB locks");
    if(lastService.equals("devicedebug.capabilities"))return ApiResult.ok(Map.of("deviceId",1,"controlConnected",true));
    if(lastService.equals("devicedebug.artifact")){if(denyArtifact)return ApiResult.fail(artifactDenial,"fixture artifact denied/expired");return ApiResult.ok(Map.of("mimeType","image/png","data","iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aZgAAAABJRU5ErkJggg=="));}
    if(lastService.equals("devicedebug.operation"))deviceQueries++;
    else if(lastService.equals("devicedebug.acquire")||lastService.equals("devicedebug.release")||raw.getOrDefault("operation","").equals("ui_action"))deviceWrites++;
    return ApiResult.ok(Map.of("operationId","fixture-operation","deviceId",1,"operation",raw.getOrDefault("operation","snapshot"),"status",deviceStatus,"result",Map.of("snapshotId","fixture-snapshot","screenshot",Map.of("artifactId","screenshot")),"error","fixture device rejected"));
   }
   if("13".equals(raw.get("id")))return ApiResult.fail(403,"fixture task belongs to another account");
   if(lastService.equals("task.page")){
    if(Long.parseLong(raw.getOrDefault("parentId","0"))>0)return ApiResult.ok(Map.of("items",List.of(Map.of("id",8,"parentId",7,"status","success","enabled",0),Map.of("id",9,"parentId",7,"status","fail","enabled",1)),"total",2,"page",0,"pageSize",25));
    long id=raw.getOrDefault("q","").matches("[0-9]+")?Long.parseLong(raw.get("q")):7;
    if(id==999)return ApiResult.ok(Map.of("items",List.of(),"total",0,"page",0,"pageSize",1));
    return ApiResult.ok(Map.of("items",List.of(Map.of("id",id,"name","fixture task","status","pending","runCount",1,"submitter",session.username,"enabled",1,"params",Map.of("precise",0.12345678901234568),"paramsJson","{\"precise\":0.12345678901234567890123456789,\"huge\":18446744073709551616}")),"total",1,"page",0,"pageSize",50));
   }
   if(lastService.equals("task.log")){
    long after=Long.parseLong(raw.getOrDefault("afterId","0")),before=Long.parseLong(raw.getOrDefault("beforeId","0"));return ApiResult.ok(logRows.stream().filter(row->n(row.get("id"))>after&&(before==0||n(row.get("id"))<before)).toList());
   }
   if(lastService.equals("task.childrenpage"))return ApiResult.ok(Map.of("items",List.of(),"nextCursor",0,"hasMore",false));
   if(lastService.equals("task.sources"))return ApiResult.ok(Map.of("items",List.of(),"nextCursor",0,"hasMore",false));
   if(lastService.equals("script.draftinfo"))return ApiResult.ok(Map.of("id",Long.parseLong(raw.getOrDefault("id","3")),"scriptId",2,"baseVersion",1,"name","fixture","bizCode","plain","entry","app.py","updatedAt",draftRevision,"files",List.of(Map.of("path","app.py","content",draftContent))));
   if(lastService.equals("script.info"))return ApiResult.ok(Map.of("id",2,"name","fixture","bizCode","plain","version",1,"latestVersion",1,"files",List.of(Map.of("path","app.py","sha256","fixture-sha")),"versions",List.of(1)));
   if(lastService.equals("script.file"))return ApiResult.ok(Map.of("path",raw.getOrDefault("path","app.py"),"content","print('published')","version",1,"sha256","fixture-sha"));
   if(lastService.equals("script.list"))return ApiResult.ok(List.of(Map.of("id",2,"name","fixture","latestVersion",1)));
   if(lastService.equals("script.draftlist")){var drafts=new ArrayList<Map<String,Object>>();drafts.add(Map.of("id",3,"scriptId",2,"name","fixture","baseVersion",1));if(extraDraft)drafts.add(Map.of("id",4,"scriptId",2,"name","extra","baseVersion",1));return ApiResult.ok(drafts);}
   if(lastService.equals("biz.list"))return ApiResult.ok(List.of(Map.of("id",1,"code","plain","name","Plain","enabled",1,"boundDevices",bindings())));
   if(lastService.equals("device.list"))return ApiResult.ok(List.of(device,unrelatedDevice));
   if(lastService.equals("biz.devices"))return ApiResult.ok(bindings());
   if(lastService.equals("task.executorlist"))return ApiResult.ok(List.of());
   writes++;
   if(lastService.equals("task.submit"))return ApiResult.ok(Map.of("id",8,"taskId",8));
   if(lastService.equals("script.draftsave"))return ApiResult.ok(Map.of("id",3));
   if(lastService.equals("script.draftpublish"))return ApiResult.ok(Map.of("id",2));
   return ApiResult.ok(Map.of("ok",true));
  }
  List<Map<String,Object>> bindings(){return bindingIds.stream().map(id->id==1?device:unrelatedDevice).toList();}
 }
 static Map<String,Object> meta(String version){return Map.of("io.modelcontextprotocol/protocolVersion",version,"io.modelcontextprotocol/clientCapabilities",Map.of(),"io.modelcontextprotocol/clientInfo",Map.of("name","isolated-fixture","version","1"));}
 static Exchange modern(String method,Map<String,Object> params,String bearer)throws Exception{
  var p=new LinkedHashMap<String,Object>(params);p.put("_meta",meta("2026-07-28"));
  var request=new LinkedHashMap<String,Object>();request.put("jsonrpc","2.0");request.put("id",1);request.put("method",method);request.put("params",p);
  var exchange=new Exchange(Json.write(request).getBytes(StandardCharsets.UTF_8));
  exchange.request.set("MCP-Protocol-Version","2026-07-28");exchange.request.set("Mcp-Method",method);
  Object name=params.get(method.equals("resources/read")?"uri":"name");if(name!=null)exchange.request.set("Mcp-Name",String.valueOf(name));
  if(bearer!=null)exchange.request.set("Authorization","Bearer "+bearer);
  return exchange;
 }
 static Exchange send(Exchange exchange)throws Exception{McpEndpoint.handle(exchange);return exchange;}
 static void rpcError(Exchange exchange,int http,int code,String description)throws Exception{
  send(exchange);check(exchange.status==http,description+" HTTP: "+exchange.status+" "+exchange.json());
  check(n(map(exchange.json().get("error")).get("code"))==code,description+" error: "+exchange.json());
 }
 static final Map<String,String> secrets=new HashMap<>();
 static final Map<String,Object> contractSchemas=new HashMap<>();
 static final List<Object> contractResults=new ArrayList<>();
 static Map<String,Object> issue(String username){var result=McpAccess.create(username,String.valueOf(McpAccess.info(username).get("credentialId")));secrets.put(username,String.valueOf(result.get("secret")));return result;}
 static McpAccess.Auth authenticate(McpAccess.Auth auth){return McpAccess.authenticate(secrets.get(auth.username()));}
 static Map<String,Object> call(McpRegistry registry,McpAccess.Auth auth,String name,Map<String,Object> args){var result=registry.handle("tools/call",Map.of("name",name,"arguments",args),authenticate(auth));if(contractSchemas.containsKey(name))contractResults.add(Map.of("name",name,"schema",contractSchemas.get(name),"value",result.get("structuredContent")));return result;}
 static Map<String,Object> data(Map<String,Object> result){return map(map(result.get("structuredContent")).get("data"));}
 static Map<String,Object> tool(List<Map<String,Object>> tools,String name){return tools.stream().filter(t->name.equals(t.get("name"))).findFirst().orElseThrow(()->new AssertionError("missing tool "+name));}
 static void expectToolFailure(java.util.function.Supplier<Map<String,Object>> action,String label){try{check(Boolean.TRUE.equals(action.get().get("isError")),label+" accepted");}catch(McpEndpoint.RpcException|ApiException expected){checks++;}}
 static void denied(int code,Runnable action,String label){try{action.run();throw new AssertionError(label+" accepted");}catch(ApiException expected){check(expected.ret==code,label+" returned "+expected.ret);}}
 @SuppressWarnings("unchecked") public static void main(String[] arguments)throws Exception{
  check("mcp-no-database-fixture".equals(Db.info().get("database")),"shadow DB identity");
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"shadow DB origin");
  Field usersField=AuthManager.class.getDeclaredField("users");usersField.setAccessible(true);
  var users=(List<AuthManager.User>)usersField.get(null);
  for(String name:List.of("mcp-admin","mcp-reader")){var user=new AuthManager.User();user.username=name;user.group=name.endsWith("admin")?"admin":"reader";users.add(user);}
  Field sessionsField=AuthManager.class.getDeclaredField("sessions");sessionsField.setAccessible(true);
  var sessions=(Map<String,AuthManager.Session>)sessionsField.get(null);
  for(String name:List.of("mcp-admin","mcp-reader")){var session=new AuthManager.Session();session.username=name;session.token=name+"-internal";session.expireAt=System.currentTimeMillis()/1000+3600;sessions.put(session.token,session);}
  var server=new FixtureServer();Field classesField=ApiServer.class.getDeclaredField("apiClasses");classesField.setAccessible(true);
  var classes=(Map<String,Class<? extends Api>>)classesField.get(server);
  classes.put("Task",api.Task.class);classes.put("Script",api.Script.class);classes.put("Biz",api.Biz.class);classes.put("Device",api.Device.class);classes.put("Admin",api.Admin.class);classes.put("Database",api.Database.class);classes.put("Auth",api.Auth.class);
  McpEndpoint.init(server);
  McpAccess.ensure();McpLedger.ensure();
  int sessionCount=sessions.size();
  var adminCredential=issue("mcp-admin");
  var readerCredential=issue("mcp-reader");
  check(sessions.size()==sessionCount&&AuthManager.session("mcp-admin-internal")!=null,"credential issuance preserves interactive sessions");
  check(!Json.write(McpAccess.list("mcp-admin")).contains(String.valueOf(adminCredential.get("secret"))),"credential listing never exposes raw secret");
  var stored=Db.credentials.get(String.valueOf(adminCredential.get("credentialId")));check(String.valueOf(stored.get("secret_hash")).length()==64&&!stored.containsValue(adminCredential.get("secret")),"credential storage holds hash only");
  denied(409,()->McpAccess.create("mcp-admin","stale-credential-id"),"stale refresh cannot rotate account token");
  check(McpAccess.authenticate(secrets.get("mcp-admin"))!=null,"failed refresh preserves original token");
  denied(401,()->McpAccess.authenticate("fixture-token"),"interactive token cannot authenticate MCP");
  var authProbe=McpAccess.authenticate(secrets.get("mcp-admin"));check(AuthManager.session(authProbe.token())!=null,"dedicated credential delegates existing authorization");
  final boolean[] leaked={false};Thread foreign=new Thread(()->leaked[0]=AuthManager.session(authProbe.token())!=null);foreign.start();foreign.join();check(!leaked[0],"internal delegated token cannot cross thread");
  McpAccess.clearRequest();check(AuthManager.session(authProbe.token())==null,"delegated identity clears after request");
  String previousSecret=secrets.get("mcp-reader"),previousId=String.valueOf(McpAccess.info("mcp-reader").get("credentialId"));var revokeFixture=issue("mcp-reader");String revokeId=String.valueOf(revokeFixture.get("credentialId"));String revokeSecret=String.valueOf(revokeFixture.get("secret"));
  denied(401,()->McpAccess.authenticate(previousSecret),"rotation invalidates old token");check(Db.credentials.values().stream().filter(row->row.get("username").equals("mcp-reader")).count()==1,"one stored token per account");
  denied(409,()->McpAccess.revoke("mcp-admin",revokeId),"one account cannot revoke another credential");check(McpAccess.authenticate(revokeSecret)!=null,"cross-account revoke leaves target token valid");
  denied(409,()->McpAccess.revoke("mcp-reader",previousId),"stale revoke after concurrent rotation");check(McpAccess.authenticate(revokeSecret)!=null,"stale revoke leaves freshly rotated token valid");
  McpAccess.revoke("mcp-reader",revokeId);denied(401,()->McpAccess.authenticate(revokeSecret),"revoked credential");
  var expiryFixture=issue("mcp-reader");Db.credentials.get(String.valueOf(expiryFixture.get("credentialId"))).put("expires_at",1L);denied(401,()->McpAccess.authenticate(String.valueOf(expiryFixture.get("secret"))),"expired credential");
  var ownerFixture=issue("mcp-reader");AuthManager.User readerUser=users.stream().filter(user->user.username.equals("mcp-reader")).findFirst().orElseThrow();String previousHash=readerUser.hash;readerUser.hash="changed-password-fingerprint";denied(401,()->McpAccess.authenticate(String.valueOf(ownerFixture.get("secret"))),"password change invalidates owner fingerprint");readerUser.hash=previousHash;issue("mcp-reader");
  McpAccess.clearRequest();
  var oldRequest=new api.Mcp();oldRequest.token="mcp-reader-internal";oldRequest.session=sessions.get(oldRequest.token);oldRequest.params.put("expectedCredentialId",McpAccess.info("mcp-reader").get("credentialId"));
  AuthManager.Session restoredSession=oldRequest.session;String tokenBefore=secrets.get("mcp-reader");AuthManager.logout(oldRequest.token);denied(401,()->oldRequest.create(),"in-flight interactive request after logout");check(McpAccess.authenticate(tokenBefore)!=null,"rejected stale interactive request cannot rotate account token");sessions.put(restoredSession.token,restoredSession);McpAccess.clearRequest();
  var delegatedRequest=new api.Mcp();var delegatedAuth=McpAccess.authenticate(secrets.get("mcp-reader"));delegatedRequest.token=delegatedAuth.token();delegatedRequest.session=AuthManager.session(delegatedAuth.token());denied(403,()->delegatedRequest.create(),"MCP token cannot mint another token");McpAccess.clearRequest();
  var discovered=send(modern("server/discover",Map.of(),null));
  check(discovered.status==200,"modern discovery");var discovery=map(discovered.json().get("result"));
  check("complete".equals(discovery.get("resultType")),"modern complete discriminator");
  check(String.valueOf(discovery.get("supportedVersions")).contains("2026-07-28"),"advertise actual modern version");
  check(discovered.response.getFirst("Mcp-Session-Id")==null,"modern must not issue session id");
  var unsupported=modern("server/discover",Map.of(),null);unsupported.request.set("MCP-Protocol-Version","2099-01-01");
  rpcError(unsupported,400,-32022,"unsupported version");
  var mismatch=modern("server/discover",Map.of(),null);mismatch.request.set("Mcp-Method","tools/list");rpcError(mismatch,400,-32020,"method/header mismatch");
  var missingHeader=modern("server/discover",Map.of(),null);missingHeader.request.remove("Mcp-Method");rpcError(missingHeader,400,-32020,"missing method header");
  var badOrigin=modern("server/discover",Map.of(),null);badOrigin.request.set("Origin","https://remote.invalid");send(badOrigin);check(badOrigin.status==403,"untrusted Origin rejected");
  var localOrigin=modern("server/discover",Map.of(),null);localOrigin.request.set("Origin","http://localhost:5173");send(localOrigin);check(localOrigin.status==200,"configured local UI origin");
  var wrongType=modern("server/discover",Map.of(),null);wrongType.request.set("Content-Type","text/plain");send(wrongType);check(wrongType.status==415,"wrong content type");
  var get=new Exchange(new byte[0]);get.verb="GET";send(get);check(get.status==405,"GET has no independent SSE endpoint");
  var delete=new Exchange(new byte[0]);delete.verb="DELETE";delete.request.set("MCP-Protocol-Version","2026-07-28");send(delete);check(delete.status==405,"modern DELETE cannot terminate identity");
  var noAuth=send(modern("tools/list",Map.of(),null));check(noAuth.status==401,"tool catalog requires dedicated credential");
  var noSdkAuth=send(modern("tools/call",Map.of("name","script_commands_list","arguments",Map.of()),null));check(noSdkAuth.status==401,"SDK docs require dedicated credential");
  var noSdkResourceAuth=send(modern("resources/read",Map.of("uri","crawler://sdk/commands"),null));check(noSdkResourceAuth.status==401,"SDK resource requires dedicated credential");
  check(noAuth.response.getFirst("WWW-Authenticate")!=null,"401 Bearer challenge");
  var interactiveToken=send(modern("tools/list",Map.of(),"mcp-admin-internal"));check(interactiveToken.status==401,"website token cannot authenticate MCP transport");
  var authorizedCatalog=send(modern("tools/list",Map.of(),secrets.get("mcp-reader")));check(authorizedCatalog.status==200&&!rows(map(authorizedCatalog.json().get("result")).get("tools")).isEmpty(),"real dedicated authentication reaches tool catalog");
  check(!McpAccess.delegated(),"transport always clears delegated identity");
  var nameMismatch=modern("tools/call",Map.of("name","task_list","arguments",Map.of()),secrets.get("mcp-reader"));nameMismatch.request.set("Mcp-Name","task_get");rpcError(nameMismatch,400,-32020,"tool name/header mismatch");
  var unknownMethod=modern("unsupported/method",Map.of(),secrets.get("mcp-reader"));rpcError(unknownMethod,404,-32601,"unknown modern method");
  var options=new Exchange(new byte[0]);options.verb="OPTIONS";options.request.set("Origin","http://localhost:5173");send(options);check(options.status==204&&options.response.getFirst("Access-Control-Allow-Headers").contains("Mcp-Method"),"MCP browser preflight permits actual protocol headers");
  for(String invalid:List.of("{}","[]","{\"id\":1,\"method\":\"ping\"}","{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":\"ping\"}","{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":[]}")){
   var x=new Exchange(invalid.getBytes(StandardCharsets.UTF_8));send(x);check(x.status==400,"invalid envelope rejected: "+invalid);
  }
  for(String invalid:List.of("{\"jsonrpc\":\"2.0\",\"id\":01,\"method\":\"ping\"}","{\"id\":1,\"id\":2}","{\"secret\":\"private-fixture\nvalue\"}","{\"v\":NaN}")){
   var x=new Exchange(invalid.getBytes(StandardCharsets.UTF_8));rpcError(x,400,-32700,"strict JSON");check(!x.result.toString(StandardCharsets.UTF_8).contains("private-fixture"),"parser errors redact input");
  }
  var invalidUtf8=new Exchange(new byte[]{(byte)0xc3,(byte)0x28});rpcError(invalidUtf8,400,-32700,"strict UTF-8");
  var tooLarge=new Exchange(InputStream.nullInputStream());tooLarge.request.set("Content-Length",String.valueOf(10*1024*1024+1));send(tooLarge);check(tooLarge.status==413,"declared oversized ordinary request rejected before reading");
  var initialized=new Exchange(Json.write(Map.of("jsonrpc","2.0","id",1,"method","initialize","params",Map.of("protocolVersion","2025-11-25","capabilities",Map.of(),"clientInfo",Map.of("name","fixture","version","1")))).getBytes(StandardCharsets.UTF_8));
  send(initialized);check(initialized.status==200,"legacy initialize supported");String sid=initialized.response.getFirst("Mcp-Session-Id");check(sid!=null&&!sid.isBlank(),"legacy session issued");
  var notification=new Exchange(Json.write(Map.of("jsonrpc","2.0","method","notifications/initialized")).getBytes(StandardCharsets.UTF_8));notification.request.set("Mcp-Session-Id",sid);notification.request.set("MCP-Protocol-Version","2025-11-25");notification.request.set("Authorization","Bearer "+secrets.get("mcp-reader"));send(notification);check(notification.status==202&&notification.result.size()==0,"valid legacy notification has no response");
  var otherOwner=new Exchange(Json.write(Map.of("jsonrpc","2.0","id",1,"method","tools/list")).getBytes(StandardCharsets.UTF_8));otherOwner.request.set("Mcp-Session-Id",sid);otherOwner.request.set("MCP-Protocol-Version","2025-11-25");otherOwner.request.set("Authorization","Bearer "+secrets.get("mcp-admin"));send(otherOwner);check(otherOwner.status==403,"legacy session bound to authenticated account token");
  Field legacySessions=McpEndpoint.class.getDeclaredField("SESSIONS");legacySessions.setAccessible(true);Object legacySession=((Map<?,?>)legacySessions.get(null)).get(sid);Field expiry=legacySession.getClass().getDeclaredField("expiresAt");expiry.setAccessible(true);expiry.setLong(legacySession,1L);
  var expiredSession=new Exchange(Json.write(Map.of("jsonrpc","2.0","id",1,"method","tools/list")).getBytes(StandardCharsets.UTF_8));expiredSession.request.set("Mcp-Session-Id",sid);expiredSession.request.set("MCP-Protocol-Version","2025-11-25");expiredSession.request.set("Authorization","Bearer "+secrets.get("mcp-reader"));send(expiredSession);check(expiredSession.status==404,"expired legacy session rejected");
  var fakeSid=new Exchange(Json.write(Map.of("jsonrpc","2.0","id",1,"method","tools/list")).getBytes(StandardCharsets.UTF_8));fakeSid.request.set("Mcp-Session-Id","fabricated");fakeSid.request.set("MCP-Protocol-Version","2025-11-25");fakeSid.request.set("Authorization","Bearer "+secrets.get("mcp-reader"));send(fakeSid);check(fakeSid.status==404,"fabricated legacy session rejected");
  for(String version:List.of("2025-06-18","2025-03-26")){
   var init=new Exchange(Json.write(Map.of("jsonrpc","2.0","id",1,"method","initialize","params",Map.of("protocolVersion",version,"capabilities",Map.of(),"clientInfo",Map.of("name","fixture","version","1")))).getBytes(StandardCharsets.UTF_8));send(init);check(init.status==200&&version.equals(map(init.json().get("result")).get("protocolVersion")),"legacy initialization "+version);String legacySid=init.response.getFirst("Mcp-Session-Id");
   var ready=new Exchange(Json.write(Map.of("jsonrpc","2.0","method","notifications/initialized")).getBytes(StandardCharsets.UTF_8));ready.request.set("Mcp-Session-Id",legacySid);ready.request.set("Authorization","Bearer "+secrets.get("mcp-reader"));if(!version.equals("2025-03-26"))ready.request.set("MCP-Protocol-Version",version);send(ready);check(ready.status==202,"legacy ready notification "+version);
   var features=new Exchange(Json.write(Map.of("jsonrpc","2.0","id",2,"method","tools/list")).getBytes(StandardCharsets.UTF_8));features.request.set("Mcp-Session-Id",legacySid);features.request.set("Authorization","Bearer "+secrets.get("mcp-reader"));if(!version.equals("2025-03-26"))features.request.set("MCP-Protocol-Version",version);send(features);check(features.status==200&&!rows(map(features.json().get("result")).get("tools")).isEmpty(),"legacy authenticated catalog "+version);
  }
  var registry=new McpRegistry(server);
  var reader=McpAccess.authenticate(secrets.get("mcp-reader"));
  var admin=McpAccess.authenticate(secrets.get("mcp-admin"));
  var listed=registry.handle("tools/list",Map.of(),admin);var tools=new ArrayList<>(rows(listed.get("tools")));
  while(listed.get("nextCursor") instanceof String cursor){listed=registry.handle("tools/list",Map.of("cursor",cursor),admin);tools.addAll(rows(listed.get("tools")));}
  for(var definition:tools)contractSchemas.put(String.valueOf(definition.get("name")),definition.get("outputSchema"));
  check(tools.size()==54,"explicit bounded tool catalog contains 52 existing tools and two SDK reads");
  for(var t:tools){String name=String.valueOf(t.get("name"));check(!name.startsWith("Auth_")&&!name.startsWith("Admin_")&&!name.startsWith("Database_")&&!name.equals("Task_uploadData")&&!name.equals("Task_pull"),"executor/SQL/credentials absent: "+name);check(t.containsKey("outputSchema")&&t.containsKey("annotations"),"typed output and annotations: "+name);}
  var listSchema=map(tool(tools,"task_list").get("inputSchema"));var pageSize=map(map(listSchema.get("properties")).get("pageSize"));
  check(pageSize.get("default") instanceof Number,"integer schema default has numeric type");check(n(pageSize.get("maximum"))==100,"page-size maximum preserved");
  check(Boolean.FALSE.equals(listSchema.get("additionalProperties")),"unknown arguments disallowed");
  for(String name:List.of("script_commands_list","script_command_get")) {
   var sdkDefinition=tool(tools,name);var annotations=map(sdkDefinition.get("annotations"));
   check(Boolean.TRUE.equals(annotations.get("readOnlyHint"))&&Boolean.FALSE.equals(annotations.get("destructiveHint")),"SDK tools are read-only: "+name);
  }
  var readerCatalog=registry.handle("tools/list",Map.of(),authenticate(reader));var readerTools=rows(readerCatalog.get("tools"));
  check(readerTools.stream().anyMatch(t->"script_commands_list".equals(t.get("name")))&&readerTools.stream().anyMatch(t->"script_command_get".equals(t.get("name"))),"ordinary account discovers SDK reference tools");
  int beforeSdkInvokes=server.invokes,beforeSdkWrites=server.writes,beforeSdkReceipts=Db.receipts.size();
  var sdkPage=data(call(registry,reader,"script_commands_list",Map.of()));
  check(n(sdkPage.get("total"))==72&&n(sdkPage.get("page"))==0&&n(sdkPage.get("pageSize"))==20&&rows(sdkPage.get("items")).size()==20,"SDK default pagination reports all 72 directory entries");
  check(rows(sdkPage.get("groups")).size()==7&&String.valueOf(sdkPage.get("catalogVersion")).matches("[0-9a-f]{64}"),"SDK groups and content fingerprint included");
  var sdkIds=new LinkedHashSet<String>();
  for(int page=0;page<11;page++) {
   var result=data(call(registry,reader,"script_commands_list",Map.of("page",page,"pageSize",7)));
   for(var command:rows(result.get("items")))check(sdkIds.add(String.valueOf(command.get("id"))),"SDK pagination never duplicates "+command.get("id"));
  }
  check(sdkIds.size()==72,"SDK pagination reaches every command once");
  check(rows(data(call(registry,reader,"script_commands_list",Map.of("page",1_000_000,"pageSize",100))).get("items")).isEmpty(),"SDK out-of-range page is an empty page");
  var chinese=data(call(registry,reader,"script_commands_list",Map.of("q","输入","group","ui","kind","method")));
  check(n(chinese.get("total"))>0&&rows(chinese.get("items")).stream().allMatch(row->"ui".equals(row.get("group"))&&"method".equals(row.get("kind"))),"Chinese SDK search combines group and kind filters");
  check(rows(data(call(registry,reader,"script_commands_list",Map.of("q","SELF.UI.TAP"))).get("items")).stream().anyMatch(row->"ui.tap".equals(row.get("id"))),"full Python name search is case insensitive");
  check(rows(data(call(registry,reader,"script_commands_list",Map.of("q","ui tap"))).get("items")).stream().anyMatch(row->"ui.tap".equals(row.get("id"))),"SDK search ANDs whitespace-separated words");
  check(n(data(call(registry,reader,"script_commands_list",Map.of("q","no-such-sdk-command-unique"))).get("total"))==0,"SDK no-match search is empty");
  check(n(data(call(registry,reader,"script_commands_list",Map.of("kind","property"))).get("total"))==14,"SDK property filter");
  var tap=map(data(call(registry,reader,"script_command_get",Map.of("id","ui.tap"))).get("command"));
  var fullTap=map(data(call(registry,reader,"script_command_get",Map.of("id","self.ui.tap"))).get("command"));
  check(Json.write(tap).equals(Json.write(fullTap))&&"self.ui.tap".equals(tap.get("fullName")),"SDK exact ID and full Python name resolve to same documentation");
  check(rows(tap.get("parameters")).stream().anyMatch(parameter->"jitter_px".equals(parameter.get("name"))&&"3".equals(parameter.get("defaultExpression"))&&Boolean.FALSE.equals(parameter.get("required"))),"SDK parameters preserve Python default expression");
  var clickText=map(data(call(registry,reader,"script_command_get",Map.of("id","ui.click_text"))).get("command"));
  check(String.valueOf(clickText.get("signature")).endsWith(", /)")&&rows(clickText.get("parameters")).stream().allMatch(p->"positional_only".equals(p.get("kind"))),"JVM parameters expose positional-only contract");
  var uploadContract=map(data(call(registry,reader,"script_command_get",Map.of("id","tasks.upload"))).get("command"));
  check(rows(uploadContract.get("parameters")).stream().anyMatch(p->"record_key".equals(p.get("name"))&&"keyword_only".equals(p.get("kind"))),"Python upload retains keyword-only contract");
  var openContract=map(data(call(registry,reader,"script_command_get",Map.of("id","app.open"))).get("command"));
  check(map(openContract.get("returnFields")).containsKey("hookReady")&&!Json.write(openContract).contains("hookConfirmed"),"App result exposes actual hookReady field");
  for(String id:sdkIds) {
   var detail=map(data(call(registry,reader,"script_command_get",Map.of("id",id))).get("command"));
   check(detail.keySet().containsAll(List.of("parameters","returns","notes","example","capability")),"SDK complete documentation for "+id);
  }
  for(Map<String,Object> invalid:List.<Map<String,Object>>of(Map.of("page",-1),Map.of("pageSize",0),Map.of("pageSize",101),Map.of("page","1"),Map.of("group","bogus"),Map.of("kind","function"),Map.of("q","x".repeat(201)),Map.of("unknown",true)))
   expectToolFailure(()->call(registry,reader,"script_commands_list",invalid),"SDK rejects invalid list arguments "+invalid);
  for(Map<String,Object> invalid:List.<Map<String,Object>>of(Map.of(),Map.of("id",1),Map.of("id",""),Map.of("id","tap"),Map.of("id","self.ui.tap()"),Map.of("id","ui.missing")))
   expectToolFailure(()->call(registry,reader,"script_command_get",invalid),"SDK rejects missing/unknown command "+invalid);
  check(server.invokes==beforeSdkInvokes&&server.writes==beforeSdkWrites&&Db.receipts.size()==beforeSdkReceipts,"SDK docs never invoke business API, phone or write receipts");
  int sdkDirectAccesses=Db.accesses;ScriptSdkCatalog.list(Map.of());ScriptSdkCatalog.get("task.spawn_child");
  check(Db.accesses==sdkDirectAccesses,"compiled SDK reference itself does not access DB");
  int receiptCount=Db.receipts.size();
  var shot=call(registry,admin,"device_snapshot",Map.of("deviceId",1));
  check(rows(shot.get("content")).stream().anyMatch(c->"image".equals(c.get("type"))&&"image/png".equals(c.get("mimeType"))),"device screenshot returned as native MCP image content");
  check("succeeded".equals(data(shot).get("status")),"device operation record retained alongside image");
  var capability=call(registry,admin,"device_capabilities",Map.of("deviceId",1));check(Boolean.TRUE.equals(data(capability).get("controlConnected")),"device capability adapter");
  server.deviceStatus="accepted";var pendingDevice=call(registry,admin,"device_ui_action",Map.of("deviceId",1,"leaseId","fixture-lease","idempotencyKey","unique-device-action","action","back","waitMs",0));
  check("accepted".equals(data(pendingDevice).get("status"))&&server.deviceWrites==1,"pending UI action submitted once without remote replay");
  check(Db.receipts.size()==receiptCount,"device adapter delegates durable receipts to broker instead of locked MCP write path");
  server.deviceStatus="unknown";var unknown=call(registry,admin,"device_operation_get",Map.of("operationId","fixture-operation","waitMs",0));check(Boolean.TRUE.equals(unknown.get("isError"))&&"unknown".equals(data(unknown).get("status")),"uncertain device action preserved and marked as error");
  server.deviceStatus="succeeded";server.denyArtifact=true;var expiredImage=call(registry,admin,"device_screenshot",Map.of("deviceId",1));check(Boolean.TRUE.equals(data(expiredImage).get("imageUnavailable")),"expired screenshot never reruns operation");server.denyArtifact=false;
  server.denyArtifact=true;for(int code:List.of(401,403)){server.artifactDenial=code;var revokedScene=call(registry,admin,"device_snapshot",Map.of("deviceId",1));check(Boolean.TRUE.equals(revokedScene.get("isError"))&&map(revokedScene.get("structuredContent")).get("data")==null,"artifact permission rejection never leaks pre-read scene "+code);}server.denyArtifact=false;server.artifactDenial=404;
  try{call(registry,reader,"device_snapshot",Map.of("deviceId",1));throw new AssertionError("reader can inspect screen");}catch(ApiException expected){check(expected.ret==403,"screen observation requires explicit admin permission");}
  expectToolFailure(()->call(registry,admin,"device_ocr",Map.of("deviceId",1,"screenshotPath","/private/file.png")),"device vision refuses phone paths");
  call(registry,admin,"device_find_image",Map.of("deviceId",1,"snapshotId","fixture-snapshot","templateId","fixture-template","region",Map.of("left",10,"top",20,"right",100,"bottom",80),"includeImage",false));
  check(map(McpJson.read(server.lastArgs.get("arguments"))).get("region") instanceof Map<?,?>,"vision region remains typed native object");
  var getResult=call(registry,reader,"task_get",Map.of("id",7));check(!Boolean.TRUE.equals(getResult.get("isError"))&&getResult.containsKey("structuredContent"),"structured task result");
  check(map(data(getResult).get("params")).get("precise").toString().equals("0.12345678901234567890123456789")&&map(data(getResult).get("params")).get("huge").toString().equals("18446744073709551616"),"task_get reconstructs precise params from real API paramsJson");
  var precisePage=data(call(registry,reader,"task_list",Map.of()));check(map(rows(precisePage.get("items")).get(0).get("params")).get("precise").toString().equals("0.12345678901234567890123456789"),"task_list reconstructs precise params from real API paramsJson");
  var children=call(registry,reader,"task_children",Map.of("parentId",7,"page",0,"pageSize",25));check(rows(data(children).get("items")).size()==2&&rows(data(children).get("items")).stream().anyMatch(row->"success".equals(row.get("status"))),"management child listing retains completed and disabled children");
  var originalLogs=server.logRows;var largeLogs=new ArrayList<Map<String,Object>>();for(int i=1;i<=150;i++)largeLogs.add(Map.of("id",i,"line","x".repeat(2000),"createdAt",100+i));server.logRows=largeLogs;
  var historical=data(call(registry,reader,"task_logs",Map.of("id",7,"beforeId",151,"limit",500)));var historicalItems=rows(historical.get("items"));long minHistory=n(historicalItems.get(0).get("id"));
  check(Boolean.TRUE.equals(historical.get("truncated"))&&minHistory>1&&n(historicalItems.get(historicalItems.size()-1).get("id"))==150,"historical log truncation retains newest end");check(n(historical.get("nextBeforeId"))==minHistory,"history cursor points before earliest delivered row");
  var older=data(call(registry,reader,"task_logs",Map.of("id",7,"beforeId",minHistory,"limit",500)));check(rows(older.get("items")).size()+historicalItems.size()==150,"history cursor traverses truncated rows without gaps or duplicates");
  var incremental=data(call(registry,reader,"task_logs",Map.of("id",7,"afterId",1,"limit",500)));var incrementalItems=rows(incremental.get("items"));long maxIncrement=n(incrementalItems.get(incrementalItems.size()-1).get("id"));
  check(Boolean.TRUE.equals(incremental.get("truncated"))&&n(incrementalItems.get(0).get("id"))==2&&maxIncrement<150,"incremental truncation retains oldest unread end");check(n(incremental.get("nextAfterId"))==maxIncrement,"incremental cursor advances only to delivered rows");
  var newer=data(call(registry,reader,"task_logs",Map.of("id",7,"afterId",maxIncrement,"limit",500)));check(rows(newer.get("items")).size()+incrementalItems.size()==149,"incremental cursor traverses truncation without gaps");server.logRows=originalLogs;
  expectToolFailure(()->call(registry,reader,"task_get",Map.of("id",999)),"absent or invisible task");
  var createArgs=new LinkedHashMap<String,Object>();createArgs.put("name","fixture");createArgs.put("bizCode","plain");createArgs.put("params",Map.of("keyword","沙发,床","nested",List.of(1,2)));createArgs.put("idempotencyKey","fixture-create-1");
  int before=server.writes;var created=call(registry,admin,"task_create",createArgs);check(!Boolean.TRUE.equals(created.get("isError")),"task create success");check(server.writes==before+1,"create dispatched once");
  check(map(Json.read(server.lastArgs.get("params"))).get("keyword").equals("沙发,床"),"object arguments serialized as JSON without comma loss");
  call(registry,admin,"task_create",createArgs);check(server.writes==before+1,"identical idempotent retry does not create twice");
  var reconstructed=new McpRegistry(server);call(reconstructed,admin,"task_create",createArgs);check(server.writes==before+1,"durable receipt survives registry reconstruction");
  issue("mcp-admin");call(new McpRegistry(server),admin,"task_create",createArgs);check(server.writes==before+1,"account-token rotation retains idempotency receipt");
  var changedCreate=new LinkedHashMap<String,Object>(createArgs);changedCreate.put("name","changed");var reuse=call(registry,admin,"task_create",changedCreate);check(Boolean.TRUE.equals(reuse.get("isError")),"idempotency key cannot bind different arguments");
  expectToolFailure(()->call(registry,reader,"script_draft_publish",Map.of("id",3,"idempotencyKey","reader-forbidden-publish")),"ordinary account cannot use admin tool");
  expectToolFailure(()->call(registry,reader,"task_pause",Map.of("id",13,"idempotencyKey","reader-forbidden-task")),"underlying task ownership still enforced");
  expectToolFailure(()->call(registry,admin,"Database_query",Map.of("sql","SELECT 1")),"nonregistered tool cannot execute");
  expectToolFailure(()->call(registry,admin,"task_list",Map.of("pageSize",101)),"schema range enforced");
  expectToolFailure(()->call(registry,admin,"task_list",Map.of("surprise",true)),"unknown argument rejected");
  var draft=call(registry,admin,"script_draft_get",Map.of("id",3));String snapshot=String.valueOf(data(draft).get("snapshot"));check(!snapshot.isBlank()&&!snapshot.equals("null"),"draft read returns optimistic snapshot");
  var save=new LinkedHashMap<String,Object>();save.put("id",3);save.put("scriptId",2);save.put("baseVersion",1);save.put("name","fixture");save.put("bizCode","plain");save.put("entry","app.py");save.put("files",List.of(Map.of("path","app.py","content","print('a,b')")));save.put("expectedSnapshot",snapshot);save.put("idempotencyKey","fixture-save-1");
  var saved=call(registry,admin,"script_draft_save",save);check(!Boolean.TRUE.equals(saved.get("isError")),"native file array save");check(rows(Json.read(server.lastArgs.get("filesJson"))).get(0).get("content").equals("print('a,b')"),"file array retains content");
  var preview=call(registry,admin,"script_draft_publish",Map.of("id",3,"idempotencyKey","fixture-preview-1"));String confirmation=String.valueOf(data(preview).get("confirmationToken"));check(!confirmation.equals("null")&&!confirmation.isBlank(),"publication preview returns confirmation handle");
  server.draftContent="print('concurrent change')";server.draftRevision++;
  int beforePublish=server.writes;var stale=call(registry,admin,"script_draft_publish",Map.of("id",3,"preview",false,"confirmationToken",confirmation,"idempotencyKey","fixture-publish-1"));check(Boolean.TRUE.equals(stale.get("isError"))&&server.writes==beforePublish,"changed draft invalidates confirmation without publishing");
  server.draftContent="class TaskClass:\n def run(self): pass\n";server.draftRevision++;
  var freshPreview=call(registry,admin,"script_draft_publish",Map.of("id",3,"idempotencyKey","fixture-preview-2"));String freshConfirmation=String.valueOf(data(freshPreview).get("confirmationToken"));
  var publishArgs=Map.<String,Object>of("id",3,"preview",false,"confirmationToken",freshConfirmation,"idempotencyKey","fixture-publish-2");
  var published=call(registry,admin,"script_draft_publish",publishArgs);check(!Boolean.TRUE.equals(published.get("isError"))&&server.writes==beforePublish+1,"fresh preview authorizes exactly one publication");
  call(registry,admin,"script_draft_publish",publishArgs);check(server.writes==beforePublish+1,"publication retry returns receipt without publishing twice");
  var reusedConfirmation=call(registry,admin,"script_draft_publish",Map.of("id",3,"preview",false,"confirmationToken",freshConfirmation,"idempotencyKey","fixture-publish-3"));check(Boolean.TRUE.equals(reusedConfirmation.get("isError"))&&server.writes==beforePublish+1,"confirmation is one-use across different write keys");
  var staleSave=new LinkedHashMap<String,Object>(save);staleSave.put("idempotencyKey","fixture-save-stale");check(Boolean.TRUE.equals(call(registry,admin,"script_draft_save",staleSave).get("isError")),"optimistic draft save rejects changed snapshot");
  var bindingPreview=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"idempotencyKey","binding-preview-stable"));String bindingConfirmation=String.valueOf(data(bindingPreview).get("confirmationToken"));
  server.device.put("lastOnlineAt",999);server.device.put("taskOk",42);server.unrelatedDevice.put("username","unrelated-owner-changed");server.unrelatedDevice.put("enabled",0);
  int beforeBinding=server.writes;var stableBinding=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"preview",false,"confirmationToken",bindingConfirmation,"idempotencyKey","binding-write-stable"));check(!Boolean.TRUE.equals(stableBinding.get("isError"))&&server.writes==beforeBinding+1,"heartbeat and unrelated device changes preserve binding preview");
  var enabledPreview=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"idempotencyKey","binding-preview-enabled"));server.device.put("enabled",0);int beforeEnabled=server.writes;
  var enabledChanged=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"preview",false,"confirmationToken",data(enabledPreview).get("confirmationToken"),"idempotencyKey","binding-write-enabled"));check(Boolean.TRUE.equals(enabledChanged.get("isError"))&&server.writes==beforeEnabled,"relevant enabled state invalidates binding preview");server.device.put("enabled",1);
  var ownerPreview=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"idempotencyKey","binding-preview-owner"));server.device.put("username","changed-owner");
  var ownerChanged=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"preview",false,"confirmationToken",data(ownerPreview).get("confirmationToken"),"idempotencyKey","binding-write-owner"));check(Boolean.TRUE.equals(ownerChanged.get("isError"))&&server.writes==beforeEnabled,"relevant account change invalidates binding preview");server.device.put("username","runner");
  var boundPreview=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"idempotencyKey","binding-preview-bound"));server.bindingIds=List.of(2L);
  var boundChanged=call(registry,admin,"business_set_devices",Map.of("id",1,"deviceIds",List.of(1),"preview",false,"confirmationToken",data(boundPreview).get("confirmationToken"),"idempotencyKey","binding-write-bound"));check(Boolean.TRUE.equals(boundChanged.get("isError"))&&server.writes==beforeEnabled,"binding set change invalidates binding preview");server.bindingIds=List.of();
  var devicePreview=call(registry,admin,"device_set_enabled",Map.of("id",1,"enabled",false,"idempotencyKey","device-preview-stable"));server.device.put("lastOnlineAt",1000);server.device.put("taskFail",10);
  var deviceStable=call(registry,admin,"device_set_enabled",Map.of("id",1,"enabled",false,"preview",false,"confirmationToken",data(devicePreview).get("confirmationToken"),"idempotencyKey","device-write-stable"));check(!Boolean.TRUE.equals(deviceStable.get("isError"))&&server.writes==beforeEnabled+1,"device heartbeat and counters preserve enable preview");
  var deletionPreview=call(registry,admin,"device_delete",Map.of("id",1,"idempotencyKey","device-preview-online"));server.device.put("online",1);int beforeDeletion=server.writes;
  var onlineChanged=call(registry,admin,"device_delete",Map.of("id",1,"preview",false,"confirmationToken",data(deletionPreview).get("confirmationToken"),"idempotencyKey","device-write-online"));check(Boolean.TRUE.equals(onlineChanged.get("isError"))&&server.writes==beforeDeletion,"device deletion binds online state");server.device.put("online",0);
  var scriptDeletion=call(registry,admin,"script_delete",Map.of("id",2,"idempotencyKey","script-delete-preview-existing"));server.draftRevision++;
  var editedDraft=call(registry,admin,"script_delete",Map.of("id",2,"preview",false,"confirmationToken",data(scriptDeletion).get("confirmationToken"),"idempotencyKey","script-delete-write-existing"));check(Boolean.TRUE.equals(editedDraft.get("isError"))&&server.writes==beforeDeletion,"changed cascaded draft invalidates script deletion");
  var scriptNewDraft=call(registry,admin,"script_delete",Map.of("id",2,"idempotencyKey","script-delete-preview-new"));server.extraDraft=true;
  var addedDraft=call(registry,admin,"script_delete",Map.of("id",2,"preview",false,"confirmationToken",data(scriptNewDraft).get("confirmationToken"),"idempotencyKey","script-delete-write-new"));check(Boolean.TRUE.equals(addedDraft.get("isError"))&&server.writes==beforeDeletion,"new cascaded draft invalidates script deletion");server.extraDraft=false;
  var durableRow=Db.receipts.values().stream().filter(row->row.get("tool").equals("task_create")).findFirst().orElseThrow();durableRow.put("state","pending");
  int beforePending=server.writes;var pending=call(new McpRegistry(server),admin,"task_create",createArgs);check(Boolean.TRUE.equals(pending.get("isError"))&&n(map(pending.get("structuredContent")).get("code"))==409&&server.writes==beforePending,"uncertain durable pending receipt blocks automatic retry");
  check(Db.receipts.values().stream().anyMatch(row->row.get("state").equals("pending")),"uncertain receipt retained for reconciliation");
  var resources=registry.handle("resources/list",Map.of(),authenticate(reader));check(!rows(resources.get("resources")).isEmpty(),"resources discoverable");
  var firstResource=rows(resources.get("resources")).get(0);var resource=registry.handle("resources/read",Map.of("uri",firstResource.get("uri")),authenticate(reader));check(!rows(resource.get("contents")).isEmpty(),"resource content available");
  check(rows(resources.get("resources")).size()==10,"existing resources plus four skill scenario references");
  var sdkResource=registry.handle("resources/read",Map.of("uri","crawler://sdk/commands"),authenticate(reader));
  var sdkResourceRow=rows(sdkResource.get("contents")).get(0);var sdkResourceJson=Json.readMap(String.valueOf(sdkResourceRow.get("text")));
  check("application/json".equals(sdkResourceRow.get("mimeType"))&&sdkPage.get("catalogVersion").equals(sdkResourceJson.get("catalogVersion"))&&rows(sdkResourceJson.get("commands")).size()==72,"SDK resource exposes complete same-version catalog");
  var skillResource=rows(registry.handle("resources/read",Map.of("uri","crawler://skills/crawler-script"),authenticate(reader)).get("contents")).get(0);
  check("text/markdown".equals(skillResource.get("mimeType"))&&String.valueOf(skillResource.get("text")).contains("script_commands_list"),"skill resource provides compiled script workflow");
  for(String name:List.of("authoring","draft-workflow","device-debug","validation")) {
   String uri="crawler://skills/crawler-script/"+name;
   check(rows(resources.get("resources")).stream().anyMatch(r->uri.equals(r.get("uri"))),"scenario reference discoverable: "+name);
   var reference=rows(registry.handle("resources/read",Map.of("uri",uri),authenticate(reader)).get("contents")).get(0);
   check("text/markdown".equals(reference.get("mimeType"))&&String.valueOf(reference.get("text")).equals(ScriptSdkData.REFERENCES.get(name)),"scenario reference compiled and complete: "+name);
  }
  var prompts=registry.handle("prompts/list",Map.of(),authenticate(reader));check(!rows(prompts.get("prompts")).isEmpty(),"workflows discoverable");
  check(rows(prompts.get("prompts")).stream().anyMatch(row->"write_crawler_script".equals(row.get("name"))),"script-writing workflow discoverable");
  var writePrompt=registry.handle("prompts/get",Map.of("name","write_crawler_script","arguments",Map.of("goal","读取测试页面并保存草稿")),authenticate(reader));
  String promptText=String.valueOf(map(rows(writePrompt.get("messages")).get(0).get("content")).get("text"));
  check(promptText.contains("script_commands_list")&&promptText.contains("script_command_get")&&promptText.contains("只有用户范围明确包含发布"),"writing prompt directs SDK lookup and honors release authorization");
  for(Map<String,Object> invalid:List.<Map<String,Object>>of(Map.of(),Map.of("goal"," "),Map.of("goal",1),Map.of("goal","x".repeat(4001)),Map.of("goal","valid","extra","ignored")))
   expectToolFailure(()->registry.handle("prompts/get",Map.of("name","write_crawler_script","arguments",invalid),authenticate(reader)),"writing prompt rejects invalid goal "+invalid.keySet());
  check(Db.unexpected==0&&Db.accesses>0,"all SQL confined to in-memory credential allowlist");
  java.nio.file.Files.writeString(java.nio.file.Path.of(arguments[0]),Json.write(contractResults),StandardCharsets.UTF_8);
  System.out.println("PASS: "+checks+" MCP protocol/tool checks; synthetic exchanges, fixture API, no service/database/network");
 }
}
'''


def validate_schema(schema, value, location="result"):
    """Independent consumer-side check of the JSON Schema keywords we publish."""
    if "anyOf" in schema:
        alternatives = []
        for candidate in schema["anyOf"]:
            try:
                validate_schema(candidate, value, location)
                break
            except AssertionError as failure:
                alternatives.append(str(failure))
        else:
            raise AssertionError(f"{location}: no anyOf alternative matched: {alternatives}")
    kind = schema.get("type")
    checks = {
        "object": isinstance(value, dict),
        "array": isinstance(value, list),
        "string": isinstance(value, str),
        "integer": isinstance(value, int) and not isinstance(value, bool),
        "number": isinstance(value, (int, float)) and not isinstance(value, bool),
        "boolean": isinstance(value, bool),
        "null": value is None,
    }
    if kind:
        assert checks[kind], f"{location}: expected {kind}, got {type(value).__name__}"
    if "const" in schema:
        expected = schema["const"]
        assert value == expected and isinstance(value, bool) == isinstance(expected, bool), f"{location}: const mismatch"
    if "enum" in schema:
        assert value in schema["enum"], f"{location}: enum mismatch"
    if isinstance(value, dict):
        assert set(schema.get("required", [])) <= value.keys(), f"{location}: required fields missing"
        properties = schema.get("properties", {})
        if schema.get("additionalProperties") is False:
            assert value.keys() <= properties.keys(), f"{location}: unexpected fields"
        for key in value.keys() & properties.keys():
            validate_schema(properties[key], value[key], f"{location}.{key}")
    if isinstance(value, list):
        assert len(value) >= schema.get("minItems", 0), f"{location}: too few items"
        assert len(value) <= schema.get("maxItems", float("inf")), f"{location}: too many items"
        for index, item in enumerate(value):
            validate_schema(schema.get("items", {}), item, f"{location}[{index}]")
    if isinstance(value, str):
        assert len(value) >= schema.get("minLength", 0), f"{location}: string too short"
        assert len(value) <= schema.get("maxLength", float("inf")), f"{location}: string too long"
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        assert value >= schema.get("minimum", float("-inf")), f"{location}: below minimum"
        assert value <= schema.get("maximum", float("inf")), f"{location}: above maximum"


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="mcp-contract-isolated-") as directory:
        work = Path(directory)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "framework" / "Db.java").write_text(DB_FIXTURE, encoding="utf-8")
        (fixture / "framework" / "McpProtocolTest.java").write_text(SOURCE, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], cwd=work, check=True)
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], cwd=work, check=True)
        contracts_file = work / "contracts.json"
        subprocess.run([shutil.which("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join((str(fixture), str(production))), "framework.McpProtocolTest", str(contracts_file)], cwd=work, check=True, timeout=90)
        contracts = json.loads(contracts_file.read_text(encoding="utf-8"))
        for contract in contracts:
            validate_schema(contract["schema"], contract["value"], contract["name"])
        print(f"PASS: {len(contracts)} structured tool results match their published output schemas")


if __name__ == "__main__":
    main()
