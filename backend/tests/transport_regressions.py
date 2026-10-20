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
        javascript = "const fs=require('fs'),vm=require('vm');const html=fs.readFileSync(process.argv[1],'utf8');const parts=html.split('<script>');if(parts.length<2)throw Error('missing script');for(const part of parts.slice(1))new vm.Script(part.split('</script>')[0]);console.log('PASS: compiled DocsPage JavaScript syntax');"
        subprocess.run(['node', '-e', javascript, str(html)], check=True)

if __name__ == '__main__':
    main()
