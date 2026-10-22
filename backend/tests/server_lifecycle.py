"""Startup ownership and bounded WS shutdown; isolated directory, shadow Db, no real DB."""
from pathlib import Path
import os
import subprocess
import tempfile

DB = r'''package framework;
import java.util.*;
public final class Db {
 public static int writes;
 public static Map<String,Object> execute(String sql,Object... args){writes++;throw new ApiException(500,"isolated startup failure");}
 public static void close(){}
}'''

TEST = r'''package framework;
import java.net.*;import java.io.*;import java.nio.file.*;import java.lang.reflect.*;
import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
public final class LifecycleRegression {
 static int checks;
 static void check(boolean b,String why){checks++;if(!b)throw new AssertionError(why);}
 static int free()throws Exception{try(ServerSocket s=new ServerSocket(0)){return s.getLocalPort();}}
 static void reusable(int port)throws Exception{try(ServerSocket s=new ServerSocket(port)){check(s.isBound(),"port was not released");}}
 static void app(int http,int ws)throws Exception{Class.forName("App").getMethod("main",String[].class).invoke(null,(Object)new String[]{""+http,""+ws});}
 static final class TestSocket extends Socket {
  final CountDownLatch release;final AtomicBoolean closed=new AtomicBoolean();
  TestSocket(CountDownLatch release){this.release=release;}
  public void close(){closed.set(true);release.countDown();}
  public boolean isClosed(){return closed.get();}
 }
 @SuppressWarnings("unchecked") static WsServer transport(TestSocket socket,OutputStream out,AtomicInteger closes)throws Exception{
  WsServer server=new WsServer();Field handler=WsServer.class.getDeclaredField("handler");handler.setAccessible(true);
  handler.set(server,new WsServer.Handler(){public void onOpen(long id,String ip){}public void onMessage(long id,String msg){}public void onClose(long id){closes.incrementAndGet();}});
  Class<?> type=Class.forName("framework.WsServer$Conn");Constructor<?> ctor=type.getDeclaredConstructor(long.class,Socket.class,InputStream.class,OutputStream.class);ctor.setAccessible(true);
  Object connection=ctor.newInstance(1L,socket,InputStream.nullInputStream(),out);
  Field connections=WsServer.class.getDeclaredField("conns");connections.setAccessible(true);((Map<Long,Object>)connections.get(server)).put(1L,connection);return server;
 }
 static OutputStream blocking(TestSocket socket,CountDownLatch entered){return new OutputStream(){public void write(int b)throws IOException{
  entered.countDown();try{socket.release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}throw new IOException("socket closed by deadline");
 }};}
 public static void main(String[] args)throws Exception{
  check(Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"),"shadow Db absent");
  Path data=Path.of("data");int http=free(),ws=free();while(http==ws)ws=free();
  try(ServerInstance held=ServerInstance.acquire(data)){
   app(http,ws);check(Db.writes==0,"duplicate instance touched DB");reusable(http);reusable(ws);
  }
  try(ServerSocket occupied=new ServerSocket(http)){
   app(http,ws);check(Db.writes==0,"HTTP collision touched DB");reusable(ws);
  }
  try(ServerSocket occupied=new ServerSocket(ws)){
   app(http,ws);check(Db.writes==0,"WS collision touched DB");reusable(http);
   try{TaskManager.start(ws);throw new AssertionError("start accepted occupied WS");}catch(RuntimeException expected){check(Db.writes==0,"TaskManager start writes before bind");}
  }
  app(http,http);check(Db.writes==0,"same ports touched DB");
  app(http,ws);check(Db.writes==1,"startup failure fixture not reached exactly once");reusable(http);reusable(ws);
  try(ServerInstance released=ServerInstance.acquire(data)){check(true,"failed startup lock released");}

  // Closing must not wait for a sender already blocked under the connection write lock.
  CountDownLatch entered=new CountDownLatch(1);TestSocket socket=new TestSocket(new CountDownLatch(1));AtomicInteger closes=new AtomicInteger();
  WsServer server=transport(socket,blocking(socket,entered),closes);AtomicBoolean sent=new AtomicBoolean(true);
  Thread writer=new Thread(()->sent.set(server.send(1,"hello")));writer.setDaemon(true);writer.start();
  check(entered.await(1,TimeUnit.SECONDS),"writer did not block");long start=System.nanoTime();server.close(1,"test");
  check((System.nanoTime()-start)/1_000_000<500,"close blocked on writer lock");writer.join(1000);
  check(socket.isClosed()&&!writer.isAlive()&&!sent.get(),"close did not release pending sender");check(closes.get()==1,"close callback repeated");

  // An uncontended graceful Close can itself stall: its shorter deadline must close the socket.
  TestSocket closing=new TestSocket(new CountDownLatch(1));AtomicInteger closeCallbacks=new AtomicInteger();
  WsServer graceful=transport(closing,blocking(closing,new CountDownLatch(1)),closeCallbacks);start=System.nanoTime();graceful.close(1,"test");
  check(closing.isClosed()&&(System.nanoTime()-start)/1_000_000<1000,"graceful close has no deadline");check(closeCallbacks.get()==1,"graceful callback count");

  TestSocket timed=new TestSocket(new CountDownLatch(1));AtomicInteger timeCallbacks=new AtomicInteger();
  WsServer deadline=transport(timed,blocking(timed,new CountDownLatch(1)),timeCallbacks);start=System.nanoTime();
  check(!deadline.send(1,"hello"),"timed out send returned success");long elapsed=(System.nanoTime()-start)/1_000_000;
  check(timed.isClosed()&&elapsed>=4000&&elapsed<7000,"write deadline did not bound send");check(timeCallbacks.get()==1,"deadline callback count");

  ByteArrayOutputStream bytes=new ByteArrayOutputStream();TestSocket normal=new TestSocket(new CountDownLatch(1));AtomicInteger normalCallbacks=new AtomicInteger();
  WsServer clean=transport(normal,bytes,normalCallbacks);clean.close(1,"normal");clean.close(1,"again");
  check((bytes.toByteArray()[0]&255)==0x88&&normal.isClosed()&&normalCallbacks.get()==1,"normal close lost protocol reply");
  WsServer bound=new WsServer();bound.bind(ws);bound.stop();reusable(ws);
  System.out.println("PASS: "+checks+" lifecycle/WS failure checks; shadow Db and local port reservation only");
 }
}'''


def main():
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="server-lifecycle-isolated-") as directory:
        work = Path(directory)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "framework/Db.java").write_text(DB, encoding="utf-8")
        (fixture / "framework/LifecycleRegression.java").write_text(TEST, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], check=True, cwd=work)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], check=True, cwd=work)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join((str(fixture), str(production))), "framework.LifecycleRegression"], check=True, cwd=work, timeout=30)


if __name__ == "__main__":
    main()
