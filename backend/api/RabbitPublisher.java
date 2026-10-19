package api;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/** Small publish-only AMQP 0-9-1 client; one connection/message, no background replay. */
final class RabbitPublisher {
    // UploadData data is at most 20MiB. Json's short-control escapes may expand
    // threefold when reserialized; leave room for the bounded source metadata.
    static final int MAX_MESSAGE_BYTES=64*1024*1024;
    private static final ScheduledExecutorService TIMER=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"rabbit-deadlines");t.setDaemon(true);return t;});
    private static final ThreadPoolExecutor DNS=new ThreadPoolExecutor(0,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),r->{Thread t=new Thread(r,"rabbit-dns");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private RabbitPublisher() {}
    static void check(Map<String,Object> config) throws IOException { exchange(config,null,null); }
    static void publish(Map<String,Object> config,String messageId,byte[] body) throws IOException {
        if(body.length>MAX_MESSAGE_BYTES) throw new IOException("消息超过64MiB信封上限");
        exchange(config,messageId,body);
    }
    private static void exchange(Map<String,Object> c,String id,byte[] body) throws IOException {
        String host=CollectorSettings.str(c,"host","");
        if(host.isBlank()) throw new IOException("RabbitMQ未配置");
        int port=CollectorSettings.number(c,"port",5672,1,65535), timeout=CollectorSettings.number(c,"timeoutSeconds",10,2,30)*1000;
        Socket socket=new Socket();
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
        ScheduledFuture<?> close=TIMER.schedule(()->{try{socket.close();}catch(IOException ignored){}},timeout,TimeUnit.MILLISECONDS);
        try(socket) {
            Future<InetAddress> resolving;
            try {resolving=DNS.submit(()->InetAddress.getByName(host));}
            catch(RejectedExecutionException e){throw new IOException("RabbitMQ DNS解析忙，请稍后重试");}
            InetAddress address;
            try {address=resolving.get(Math.max(1,TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime())),TimeUnit.MILLISECONDS);}
            catch(TimeoutException e){throw new SocketTimeoutException();}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("RabbitMQ连接已取消");}
            catch(ExecutionException e){throw new IOException("RabbitMQ主机解析失败");}
            finally {resolving.cancel(true);}
            long remaining=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());if(remaining<=0)throw new SocketTimeoutException();
            socket.connect(new InetSocketAddress(address,port),(int)remaining); socket.setSoTimeout((int)remaining); socket.setTcpNoDelay(true);
            Socket wire=CollectorSettings.bool(c,"tls") ? ((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(socket,host,port,true) : socket;
            try(wire) {
            if(wire instanceof SSLSocket ssl) {
                SSLParameters p=ssl.getSSLParameters();p.setEndpointIdentificationAlgorithm("HTTPS");ssl.setSSLParameters(p);ssl.startHandshake();
            }
            Session s=new Session(wire,deadline);
            s.out.write(new byte[]{'A','M','Q','P',0,0,9,1}); s.out.flush();
            Frame start=s.expect(0,10,10);
            DataInputStream st=start.args();
            if(st.readUnsignedByte()!=0 || st.readUnsignedByte()!=9) throw new IOException("AMQP协议版本不兼容");
            skipTable(st); String mechanisms=longText(st,65536); longText(st,65536);
            if(!Arrays.asList(mechanisms.split(" ")).contains("PLAIN")) throw new IOException("RabbitMQ不支持PLAIN认证");
            String user=CollectorSettings.str(c,"username",""),pass=CollectorSettings.str(c,"password","");
            s.method(0,10,11,o->{o.writeInt(0);shortText(o,"PLAIN");longBytes(o,("\0"+user+"\0"+pass).getBytes(StandardCharsets.UTF_8));shortText(o,"en_US");});
            Frame tune=s.expect(0,10,30); DataInputStream tn=tune.args();
            int channels=tn.readUnsignedShort(); long offered=Integer.toUnsignedLong(tn.readInt()); int heartbeat=tn.readUnsignedShort();
            if(offered!=0 && offered<4096) throw new IOException("AMQP帧上限无效");
            s.frameMax=(int)(offered==0 ? 131072 : Math.min(offered,131072));
            // A single operation finishes within 30s. Negotiate at least 60s heartbeats.
            int hb=Math.max(60,heartbeat);
            s.method(0,10,31,o->{o.writeShort(channels==0?1:Math.min(channels,1));o.writeInt(s.frameMax);o.writeShort(hb);});
            s.method(0,10,40,o->{shortText(o,CollectorSettings.str(c,"virtualHost","/"));shortText(o,"");o.writeByte(0);});
            s.expect(0,10,41);
            s.method(1,20,10,o->shortText(o,"")); s.expect(1,20,11);
            s.method(1,85,10,o->o.writeByte(0)); s.expect(1,85,11);
            if(body!=null) {
                String exchange=CollectorSettings.str(c,"declareExchange","");
                if (!exchange.isEmpty()) {
                    if (!exchange.matches("[A-Za-z0-9_]{1,255}") || !exchange.equals(c.get("exchange"))) throw new IOException("AMQP自动交换机名称无效");
                    // passive=false, durable=true, auto-delete=false, internal=false, no-wait=false.
                    s.method(1,40,10,o->{o.writeShort(0);shortText(o,exchange);shortText(o,"direct");o.writeByte(2);o.writeInt(0);});
                    s.expect(1,40,11);
                }
                String queue=CollectorSettings.str(c,"declareQueue","");
                if (!queue.isEmpty()) {
                    // passive=false, durable=true, exclusive=false, auto-delete=false, no-wait=false.
                    if (!queue.matches("[A-Za-z0-9_]{1,255}")) throw new IOException("AMQP自动队列名称无效");
                    s.method(1,50,10,o->{o.writeShort(0);shortText(o,queue);o.writeByte(2);o.writeInt(0);});
                    Frame declared=s.expect(1,50,11);
                    DataInputStream response=declared.args();
                    int length=response.readUnsignedByte();byte[] name=response.readNBytes(length);
                    if (name.length!=length || !queue.equals(new String(name,StandardCharsets.UTF_8))) throw new IOException("RabbitMQ队列声明返回名称不匹配");
                    response.readInt();response.readInt();
                    if (!exchange.isEmpty()) {
                        s.method(1,50,20,o->{o.writeShort(0);shortText(o,queue);shortText(o,exchange);shortText(o,CollectorSettings.str(c,"routingKey",""));o.writeByte(0);o.writeInt(0);});
                        s.expect(1,50,21);
                    }
                }
                s.method(1,60,40,o->{o.writeShort(0);shortText(o,CollectorSettings.str(c,"exchange",""));shortText(o,CollectorSettings.str(c,"routingKey",""));o.writeByte(1);});
                ByteArrayOutputStream bytes=new ByteArrayOutputStream(); DataOutputStream head=new DataOutputStream(bytes);
                head.writeShort(60);head.writeShort(0);head.writeLong(body.length);head.writeShort(0x90c0);
                shortText(head,"application/json");head.writeByte(2);shortText(head,id);head.writeLong(System.currentTimeMillis()/1000);
                s.frame(2,1,bytes.toByteArray());
                for(int pos=0;pos<body.length;pos+=s.frameMax-8) s.frame(3,1,Arrays.copyOfRange(body,pos,Math.min(body.length,pos+s.frameMax-8)));
                Frame ack=s.expect(1,60,80); DataInputStream a=ack.args();long tag=a.readLong();boolean multiple=(a.readUnsignedByte()&1)!=0;
                if(!(tag==1 || (multiple && (tag==0 || tag>=1)))) throw new IOException("RabbitMQ发布确认序号无效");
            }
            // Publish success is already established by ack; a lost close handshake cannot undo it.
            try {s.method(0,10,50,o->{o.writeShort(200);shortText(o,"Goodbye");o.writeShort(0);o.writeShort(0);});} catch(IOException ignored) {}
            }
        } finally {close.cancel(false);}
    }
    private static void skipTable(DataInputStream in) throws IOException {
        int n=in.readInt(); if(n<0 || n>1024*1024 || n>in.available()) throw new IOException("AMQP字段表过大或损坏");in.skipNBytes(n);
    }
    private static String longText(DataInputStream in,int max) throws IOException {int n=in.readInt();if(n<0||n>max||n>in.available())throw new IOException("AMQP字段长度无效");return new String(in.readNBytes(n),StandardCharsets.UTF_8);}
    private static void shortText(DataOutputStream out,String v) throws IOException {byte[] b=v.getBytes(StandardCharsets.UTF_8);if(b.length>255)throw new IOException("AMQP短字符串超限");out.writeByte(b.length);out.write(b);}
    private static void longBytes(DataOutputStream out,byte[] v) throws IOException {out.writeInt(v.length);out.write(v);}
    @FunctionalInterface private interface Fields {void write(DataOutputStream out)throws IOException;}
    private record Frame(int type,int channel,byte[] data) {
        int cls() throws IOException{return fields().readUnsignedShort();}
        int method()throws IOException{DataInputStream d=fields();d.readUnsignedShort();return d.readUnsignedShort();}
        DataInputStream fields(){return new DataInputStream(new ByteArrayInputStream(data));}
        DataInputStream args()throws IOException{DataInputStream d=fields();d.skipNBytes(4);return d;}
    }
    private static final class Session {
        final Socket socket;final DataInputStream in;final DataOutputStream out;final long deadline;int frameMax=131072;
        Session(Socket socket,long deadline)throws IOException{this.socket=socket;this.in=new DataInputStream(socket.getInputStream());this.out=new DataOutputStream(socket.getOutputStream());this.deadline=deadline;}
        void budget()throws IOException{long left=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());if(left<=0)throw new SocketTimeoutException();socket.setSoTimeout((int)Math.max(1,left));}
        void frame(int type,int channel,byte[] bytes)throws IOException{budget();if(bytes.length>frameMax-8)throw new IOException("AMQP帧超限");out.writeByte(type);out.writeShort(channel);out.writeInt(bytes.length);out.write(bytes);out.writeByte(0xce);out.flush();}
        void method(int channel,int cls,int method,Fields fields)throws IOException{ByteArrayOutputStream b=new ByteArrayOutputStream();DataOutputStream d=new DataOutputStream(b);d.writeShort(cls);d.writeShort(method);fields.write(d);frame(1,channel,b.toByteArray());}
        Frame expect(int channel,int cls,int method)throws IOException {
            for(int i=0;i<128;i++){
                budget();int type=in.readUnsignedByte(),ch=in.readUnsignedShort();long len=Integer.toUnsignedLong(in.readInt());
                if(len>frameMax-8)throw new IOException("RabbitMQ返回帧超限");byte[] b=new byte[(int)len];in.readFully(b);
                if(in.readUnsignedByte()!=0xce)throw new IOException("AMQP帧结束符无效");
                if(type==8 && ch==0 && len==0)continue;
                Frame f=new Frame(type,ch,b);if(type!=1 || len<4)throw new IOException("AMQP返回帧类型无效");
                if((f.cls()==10 && f.method()==50)||(f.cls()==20 && f.method()==40)){
                    int code=f.args().readUnsignedShort();throw new IOException("RabbitMQ拒绝连接或通道（代码"+code+"）");
                }
                if(f.cls()==60 && f.method()==50)throw new IOException("RabbitMQ消息无法路由，请检查exchange、routingKey及队列绑定");
                if(f.cls()==60 && f.method()==120)throw new IOException("RabbitMQ拒绝发布（nack）");
                if(ch==channel && f.cls()==cls && f.method()==method)return f;
                throw new IOException("RabbitMQ返回非预期协议方法");
            }
            throw new IOException("RabbitMQ返回过多心跳帧");
        }
    }
}
