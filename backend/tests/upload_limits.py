"""Run real ApiServer body parsing/Task rules with synthetic exchanges, no server or DB.

Large UploadData bodies must name the service in their URL. Body-only routing
retains the ordinary 20MiB request limit. No production files/config are read.
"""
from pathlib import Path
import shutil
import subprocess
import tempfile


SOURCE = r'''
package framework;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.*;
import java.util.*;

public final class UploadLimitsTest {
    static int checks;
    static final int DATA=20*1024*1024, ENVELOPE=64*1024*1024;
    public static class UploadEcho extends api.Task {
        @Override public Object uploadData(){return Map.of("bytes",getString("data").getBytes(StandardCharsets.UTF_8).length);}
    }
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    static class Exchange extends HttpExchange {
        final Headers request=new Headers(),response=new Headers();
        final URI uri; final InputStream body; final ByteArrayOutputStream result=new ByteArrayOutputStream();
        int status;
        Exchange(String url,InputStream body){uri=URI.create(url);this.body=body;request.set("Content-Type","application/x-www-form-urlencoded; charset=UTF-8");request.set("token","fixture-token");}
        public Headers getRequestHeaders(){return request;} public Headers getResponseHeaders(){return response;}
        public URI getRequestURI(){return uri;} public String getRequestMethod(){return "POST";}
        public HttpContext getHttpContext(){return null;} public void close(){}
        public InputStream getRequestBody(){return body;} public OutputStream getResponseBody(){return result;}
        public void sendResponseHeaders(int code,long length){status=code;}
        public InetSocketAddress getRemoteAddress(){return new InetSocketAddress(0);}
        public InetSocketAddress getLocalAddress(){return new InetSocketAddress(0);}
        public int getResponseCode(){return status;} public String getProtocol(){return "HTTP/1.1";}
        public Object getAttribute(String name){return null;} public void setAttribute(String name,Object value){}
        public void setStreams(InputStream input,OutputStream output){} public HttpPrincipal getPrincipal(){return null;}
    }
    static InputStream repeated(int length){return new InputStream(){int remaining=length;
        public int read(){if(remaining<=0)return -1;remaining--;return 'x';}
        public int read(byte[] b,int offset,int count){if(remaining<=0)return -1;int n=Math.min(count,remaining);Arrays.fill(b,offset,offset+n,(byte)'x');remaining-=n;return n;}
    };}
    static ApiServer server; static Method handle;
    @SuppressWarnings("unchecked") static Map<String,Object> call(String route,InputStream body)throws Exception{
        Exchange exchange=new Exchange(route,body);handle.invoke(server,exchange);
        check(exchange.status==200,"API response must retain JSON wrapper");
        return Json.readMap(exchange.result.toString(StandardCharsets.UTF_8));
    }
    static void rejected(String route,int bytes,String expected)throws Exception{
        Map<String,Object> result=call(route,repeated(bytes));
        check(((Number)result.get("ret")).intValue()==400&&String.valueOf(result.get("msg")).contains(expected),"Wrong body rejection: "+result);
        System.gc();
    }
    static byte[] form(String data,String extra){
        return ("taskId=1&runCount=1&recordKey=limit&data="+URLEncoder.encode(data,StandardCharsets.UTF_8)+extra).getBytes(StandardCharsets.UTF_8);
    }
    @SuppressWarnings("unchecked") static void accepted(String route,byte[] body)throws Exception{
        Map<String,Object> result=call(route,new ByteArrayInputStream(body));
        check(((Number)result.get("ret")).intValue()==200,"Encoded upload rejected: "+result);
        check(((Number)((Map<String,Object>)result.get("data")).get("bytes")).intValue()==DATA,"Decoded data changed");
    }
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
        Field users=AuthManager.class.getDeclaredField("users");users.setAccessible(true);
        AuthManager.User user=new AuthManager.User();user.username="fixture-admin";user.group="admin";((List<AuthManager.User>)users.get(null)).add(user);
        Field sessions=AuthManager.class.getDeclaredField("sessions");sessions.setAccessible(true);
        AuthManager.Session session=new AuthManager.Session();session.username=user.username;session.token="fixture-token";session.expireAt=System.currentTimeMillis()/1000+3600;
        ((Map<String,AuthManager.Session>)sessions.get(null)).put(session.token,session);
        server=new ApiServer(0);Field classes=ApiServer.class.getDeclaredField("apiClasses");classes.setAccessible(true);
        ((Map<String,Class<? extends Api>>)classes.get(server)).put("Task",UploadEcho.class);
        handle=ApiServer.class.getDeclaredMethod("handle",HttpExchange.class);handle.setAccessible(true);
        String json="{\"v\":\""+"/".repeat(DATA-8)+"\"}";byte[] encoded=form(json,"");
        check(encoded.length>59*1024*1024&&encoded.length<ENVELOPE,"Fixture must exercise near-60MiB percent encoding");
        accepted("/?s=Task.UploadData",encoded);System.gc();
        accepted("/?service=task.uploaddata",encoded);System.gc();
        accepted("/api/Task/UploadData",encoded);System.gc();
        // A body field cannot use the upload URL allowance to invoke another endpoint.
        Map<String,Object> overridden=call("/?s=Task.UploadData",new ByteArrayInputStream(form(json,"&s=Task.List")));
        check(((Number)overridden.get("ret")).intValue()==400&&String.valueOf(overridden.get("msg")).contains("20MiB"),"Form route override bypassed ordinary body budget");
        encoded=null;json=null;System.gc();
        rejected("/?s=Task.List",DATA+1,"20MiB");
        rejected("/",DATA+1,"20MiB"); // body-only routing retains the ordinary cap.
        rejected("/?s=Task.UploadData",ENVELOPE+1,"64MiB");
        // Exactly 64MiB passes the transport cap, then fails ordinary missing-parameter validation.
        Map<String,Object> exact=call("/?s=Task.UploadData",repeated(ENVELOPE));
        check(((Number)exact.get("ret")).intValue()==400&&!String.valueOf(exact.get("msg")).contains("请求体超过"),"Exact envelope limit rejected by transport");
        System.out.println("Upload HTTP boundary checks passed: "+checks+"; real ApiServer/Task rules, synthetic exchange, no service/network/database");
    }
}
'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="upload-limits-") as folder:
        work = Path(folder)
        source = work / "UploadLimitsTest.java"
        source.write_text(SOURCE, encoding="utf-8")
        production = [backend / "App.java", *sorted((backend / "framework").glob("*.java")),
                      *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(work),
                        *map(str, production), str(source)], check=True)
        subprocess.run([shutil.which("java"), "-Xmx1g", "-Dfile.encoding=UTF-8", "-cp", str(work),
                        "framework.UploadLimitsTest"], cwd=work, check=True, timeout=120)


if __name__ == "__main__":
    main()
