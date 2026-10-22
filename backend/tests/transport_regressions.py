"""Production HTTP/MCP transport with synthetic exchanges. No service/DB/credentials."""
from pathlib import Path
import subprocess
import tempfile
import upload_limits

SOURCE = upload_limits.SOURCE.split('        String json=')[0] + r'''
        ((Map<String,Class<? extends Api>>)classes.get(server)).put("Admin",api.Admin.class);
        var target=new AuthManager.Session();target.username="target";target.token="target-session";target.expireAt=session.expireAt;
        ((Map<String,AuthManager.Session>)sessions.get(null)).put(target.token,target);
        var kick=call("/?s=Admin.SessionKick",new ByteArrayInputStream("sessionToken=target-session".getBytes(StandardCharsets.UTF_8)));
        check(((Number)kick.get("ret")).intValue()==200&&AuthManager.session(target.token)==null,"session kick failed");
        check(AuthManager.session(session.token)!=null,"kick removed admin session");
        var flat=McpEndpoint.class.getDeclaredMethod("flatten",Map.class);flat.setAccessible(true);
        check(((Map<?,?>)flat.invoke(null,Map.of("sessionToken","target-session"))).containsKey("sessionToken"),"MCP strips target session");
        var options=new Exchange("/",InputStream.nullInputStream()) { public String getRequestMethod(){return "OPTIONS";} };
        options.request.set("Origin","http://localhost:5173");options.request.set("Access-Control-Request-Headers","token,authorization");
        handle.invoke(server,options);
        check(options.status==204&&options.response.getFirst("Access-Control-Allow-Headers").contains("token")&&options.response.getFirst("Access-Control-Allow-Headers").contains("Authorization"),"CORS auth headers");
        check(options.response.getFirst("Access-Control-Allow-Methods").contains("POST"),"CORS methods");
        var secret=call("/?s=Auth.Login&username=fixture&password=dummy-test-value",InputStream.nullInputStream());
        check(((Number)secret.get("ret")).intValue()==400&&!secret.get("msg").toString().contains("dummy-test-value"),"query credential accepted or echoed");
        ((Map<String,Class<? extends Api>>)classes.get(server)).put("Auth",api.Auth.class);
        var hash=AuthManager.class.getDeclaredMethod("hashPassword",String.class);hash.setAccessible(true);
        String dummy="dummy+password&中文";
        var credentials=(String[])hash.invoke(null,dummy);
        var loginUser=new AuthManager.User();loginUser.username="post-fixture";loginUser.group="admin";
        loginUser.salt=credentials[0];loginUser.hash=credentials[1];
        ((List<AuthManager.User>)users.get(null)).add(loginUser);
        String form="username=post-fixture&password="+java.net.URLEncoder.encode(dummy,StandardCharsets.UTF_8);
        var login=call("/?s=Auth.Login",new ByteArrayInputStream(form.getBytes(StandardCharsets.UTF_8)));
        check(((Number)login.get("ret")).intValue()==200&&"post-fixture".equals(((Map<?,?>)login.get("data")).get("username")),"POST login failed");
        String retainedToken=String.valueOf(((Map<?,?>)login.get("data")).get("token"));
        var verifyExchange=new Exchange("/?s=Auth.CheckCredentials",new ByteArrayInputStream(form.getBytes(StandardCharsets.UTF_8)));
        verifyExchange.request.remove("token"); // This validation endpoint must work before login.
        handle.invoke(server,verifyExchange);
        var verified=Json.readMap(verifyExchange.result.toString(StandardCharsets.UTF_8));
        check(((Number)verified.get("ret")).intValue()==200&&verified.get("data").equals(Map.of("ok",true,"username","post-fixture")),"POST credential check response");
        check(AuthManager.session(retainedToken)!=null,"credential check revoked active executor token");
        var badCheck=call("/?s=Auth.CheckCredentials&username=post-fixture&password=synthetic",InputStream.nullInputStream());
        check(((Number)badCheck.get("ret")).intValue()==400,"credential check accepted URL password");
        McpEndpoint.init(server);
        var field=McpEndpoint.class.getDeclaredField("SESSION_TOKENS");field.setAccessible(true);
        ((Map<String,String>)field.get(null)).put("fixture-sid",session.token);
        String data="{\"v\":\""+"x".repeat(DATA-8)+"\"}";
        var argsMap=new LinkedHashMap<String,Object>();argsMap.put("taskId",1);argsMap.put("runCount",1);argsMap.put("recordKey","limit");argsMap.put("data",data);
        var req=new LinkedHashMap<String,Object>();req.put("jsonrpc","2.0");req.put("id",1);req.put("method","tools/call");
        req.put("params",Map.of("name","Task_uploadData","arguments",argsMap));
        byte[] body=Json.write(req).getBytes(StandardCharsets.UTF_8);
        var exchange=new Exchange("/mcp",new ByteArrayInputStream(body));exchange.request.set("Mcp-Session-Id","fixture-sid");
        McpEndpoint.handle(exchange);
        var reply=Json.readMap(exchange.result.toString(StandardCharsets.UTF_8));
        var result=(Map<String,Object>)reply.get("result");
        check(result!=null&&!Boolean.TRUE.equals(result.get("isError")),"20MiB upload failed through MCP: "+reply);
        var content=(List<Map<String,Object>>)result.get("content");var response=Json.readMap((String)content.get(0).get("text"));
        check(((Number)((Map<String,Object>)response.get("data")).get("bytes")).intValue()==DATA,"MCP changed payload size");
        req.put("params",Map.of("name","Other_call","arguments",argsMap));
        var ordinary=new Exchange("/mcp",new ByteArrayInputStream(Json.write(req).getBytes(StandardCharsets.UTF_8)));
        McpEndpoint.handle(ordinary);
        check(Json.readMap(ordinary.result.toString(StandardCharsets.UTF_8)).containsKey("error"),"ordinary MCP budget bypass");
        java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]),DocsPage.html());
        System.out.println("PASS: "+checks+" HTTP/MCP safety checks; synthetic exchanges, no service/DB/network");
    }
}
'''

def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="transport-safety-") as folder:
        work = Path(folder)
        source = work / 'UploadLimitsTest.java'
        source.write_text(SOURCE, encoding='utf-8')
        sources = [backend / 'App.java', *sorted((backend / 'framework').glob('*.java')), *sorted((backend / 'api').glob('*.java')), source]
        subprocess.run(['javac', '-encoding', 'UTF-8', '-d', str(work), *map(str, sources)], cwd=work, check=True)
        html = work / 'docs.html'
        subprocess.run(['java', '-Xmx1g', '-Dfile.encoding=UTF-8', '-cp', str(work), 'framework.UploadLimitsTest', str(html)], cwd=work, check=True, timeout=120)
        subprocess.run(['node', str(backend / 'tests' / 'docs_post.test.cjs'), str(html)], check=True)

if __name__ == '__main__':
    main()
