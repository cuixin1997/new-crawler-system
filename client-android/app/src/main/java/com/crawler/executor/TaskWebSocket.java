package com.crawler.executor;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.net.ssl.*;

/** Small RFC6455 text/control client for the task status channel; no third-party dependency. */
public final class TaskWebSocket implements AutoCloseable {
    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;
    private final SecureRandom random = new SecureRandom();
    public TaskWebSocket(String address) throws Exception {
        URI uri = URI.create(address);
        boolean tls = "wss".equals(uri.getScheme());
        if ((!tls && !"ws".equals(uri.getScheme())) || uri.getHost()==null || uri.getRawUserInfo()!=null) throw new IOException("Invalid status endpoint");
        int port = uri.getPort()<0 ? (tls?443:80) : uri.getPort();
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(uri.getHost(),port), 5000); raw.setSoTimeout(12000);
            if (tls) {
                SSLSocket secure=(SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(raw,uri.getHost(),port,true);
                SSLParameters parameters=secure.getSSLParameters();parameters.setEndpointIdentificationAlgorithm("HTTPS");secure.setSSLParameters(parameters);
                secure.startHandshake();raw=secure;
            }
            socket=raw;input=socket.getInputStream();output=socket.getOutputStream();
            byte[] bytes=new byte[16];random.nextBytes(bytes);String key=base64(bytes);
            String host=uri.getHost().contains(":")?"["+uri.getHost()+"]":uri.getHost();
            String path=uri.getRawPath();if(path==null||path.isEmpty())path="/";
            if(uri.getRawQuery()!=null)throw new IOException("Status endpoint query not supported");
            output.write(("GET "+path+" HTTP/1.1\r\nHost: "+host+":"+port+"\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "+key+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));output.flush();
            ByteArrayOutputStream header=new ByteArrayOutputStream();int match=0;
            byte[] end={13,10,13,10};
            long handshakeDeadline=System.nanoTime()+10_000_000_000L;
            while(match<4){long left=(handshakeDeadline-System.nanoTime())/1_000_000L;if(left<=0)throw new SocketTimeoutException("Status handshake timeout");socket.setSoTimeout((int)Math.min(12000,Math.max(1,left)));int b=input.read();if(b<0)throw new EOFException();header.write(b);if(header.size()>16384)throw new IOException("Oversized handshake");match=b==end[match]?match+1:(b==13?1:0);}
            socket.setSoTimeout(12000);
            String response=header.toString("US-ASCII");String[] lines=response.split("\r\n");
            if(!lines[0].matches("HTTP/1\\.[01] 101(?: .*)?"))throw new IOException("Status upgrade rejected");
            // SHA-1 is required only for the RFC6455 handshake, not a security digest. mimosa-ignore
            String expected=base64(MessageDigest.getInstance("SHA-1").digest((key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            String accept="",upgrade="",connection="";
            for(String line:lines){int at=line.indexOf(':');if(at<=0)continue;String k=line.substring(0,at).trim(),v=line.substring(at+1).trim();
                if(k.equalsIgnoreCase("Sec-WebSocket-Accept"))accept=v;if(k.equalsIgnoreCase("Upgrade"))upgrade=v;if(k.equalsIgnoreCase("Connection"))connection=v;}
            if(!expected.equals(accept)||!upgrade.equalsIgnoreCase("websocket")||!connection.toLowerCase(java.util.Locale.ROOT).contains("upgrade"))throw new IOException("Invalid status handshake");
        } catch(Exception e){try{raw.close();}catch(Exception ignored){}throw e;}
    }
    private static String base64(byte[] data) {
        String alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";StringBuilder out=new StringBuilder();
        for(int i=0;i<data.length;i+=3){int a=data[i]&255,b=i+1<data.length?data[i+1]&255:0,c=i+2<data.length?data[i+2]&255:0;
            out.append(alphabet.charAt(a>>>2)).append(alphabet.charAt(((a&3)<<4)|(b>>>4)))
                .append(i+1<data.length?alphabet.charAt(((b&15)<<2)|(c>>>6)):'=').append(i+2<data.length?alphabet.charAt(c&63):'=');}
        return out.toString();
    }
    public synchronized void send(String text)throws IOException { frame(1,text.getBytes(StandardCharsets.UTF_8)); }
    private synchronized void frame(int opcode,byte[] body)throws IOException {
        if(body.length>65536)throw new IOException("Oversized status frame");
        output.write(0x80|opcode);
        if(body.length<126)output.write(0x80|body.length);
        else if(body.length<=65535){output.write(0xfe);output.write(body.length>>>8);output.write(body.length);}
        else{output.write(0xff);for(int i=7;i>=0;i--)output.write((int)(((long)body.length)>>>(i*8)));}
        byte[] mask=new byte[4];random.nextBytes(mask);output.write(mask);
        byte[] encoded=body.clone();for(int i=0;i<encoded.length;i++)encoded[i]^=mask[i%4];output.write(encoded);output.flush();
    }
    private int one()throws IOException {int b=input.read();if(b<0)throw new EOFException();return b;}
    public String read()throws IOException {
        ByteArrayOutputStream message=new ByteArrayOutputStream();boolean started=false;
        while(true){int first=one(),second=one();boolean fin=(first&128)!=0;int op=first&15;
            if((first&112)!=0||(second&128)!=0)throw new IOException("Invalid server status frame");
            long size=second&127;if(size==126)size=(one()<<8)|one();else if(size==127){size=0;for(int i=0;i<8;i++){int b=one();if(i==0&&b!=0)throw new IOException("Oversized status frame");size=(size<<8)|b;}}
            if(size>65536||size<0||message.size()+size>65536)throw new IOException("Oversized status message");
            if(op>=8&&(!fin||size>125))throw new IOException("Invalid status control frame");
            byte[] body=new byte[(int)size];int at=0;while(at<body.length){int n=input.read(body,at,body.length-at);if(n<0)throw new EOFException();at+=n;}
            if(op==8)throw new EOFException("Status channel closed");
            if(op==9){frame(10,body);continue;}if(op==10)continue;
            if(op==1&&!started)started=true;else if(op!=0||!started)throw new IOException("Unexpected status opcode");
            message.write(body,0,body.length);
            if(fin){return new String(message.toByteArray(),StandardCharsets.UTF_8);}
        }
    }
    @Override public void close(){try{socket.close();}catch(IOException ignored){}}
}
