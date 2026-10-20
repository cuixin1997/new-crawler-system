package com.crawler.executor;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Synthetic records only: appending/tombstones/allocated tails must not resurrect an old account. */
public final class XhsAccountStorageRegression {
    static int checks;
    static final String A="111111111111111111111111",B="222222222222222222222222";
    static void ok(boolean v,String m){checks++;if(!v)throw new AssertionError(m);}
    static byte[] utf8(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static byte[] variable(long n){var b=new ByteArrayOutputStream();do{int x=(int)(n&127);n>>>=7;b.write(x|(n==0?0:128));}while(n!=0);return b.toByteArray();}
    static byte[] cat(byte[]... values){var b=new ByteArrayOutputStream();for(var v:values)b.writeBytes(v);return b.toByteArray();}
    static byte[] string(String s){byte[] v=utf8(s);return cat(variable(v.length),v);}
    static byte[] kv(String key,byte[] value){return cat(string(key),variable(value.length),value);}
    static byte[][] store(byte[] entries,byte[] staleTail){
        byte[] body=cat(variable(0xffffffffL),entries);
        byte[] data=cat(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.length).array(),body,staleTail);
        byte[] meta=new byte[112];CRC32 crc=new CRC32();crc.update(body);
        ByteBuffer.wrap(meta).order(ByteOrder.LITTLE_ENDIAN).putInt((int)crc.getValue()).putInt(4).putInt(1);
        ByteBuffer.wrap(meta,28,4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.length);
        return new byte[][]{meta,data,meta.clone()};
    }
    static byte[][] files(String uid,String accountUid,String profileUid,boolean real)throws Exception{
        String account=new JSONObject().put("userId",accountUid).put("isRealLogin",real)
            .put("sessionId","PRIVATE_SENTINEL_NEVER_EXPORTED").toString();
        String user=new JSONObject().put("userid",profileUid).put("nickname","测试昵称")
            .put("red_id","123456789").put("phone","PRIVATE_PHONE_NOT_NEEDED").toString();
        byte[] login=cat(kv("login_user_id_key",string(uid)),kv("login_account_info_key",string(account)),kv("token",string("PRIVATE_TOKEN")));
        byte[][] l=store(login,new byte[100]),p=store(kv("key_desc_userinfo",string(user)),new byte[100]);
        return new byte[][]{l[0],l[1],l[2],p[0],p[1],p[2]};
    }
    static XhsAccountStorage.Result decode(byte[][] f){return XhsAccountStorage.decode(f);}
    static void unavailable(byte[][] f,String name){ok(decode(f).state.equals("UNAVAILABLE"),name);}
    public static void main(String[] args)throws Exception{
        var r=decode(files(A,A,A,true));ok(r.state.equals("READY")&&r.userId.equals(A),"three identities");
        ok(r.nickname.equals("测试昵称")&&r.redId.equals("123456789"),"display fields");
        ok(!String.join("|",r.state,r.userId,r.nickname,r.redId).contains("PRIVATE"),"credentials escaped decoder");
        ok(decode(files("","",A,false)).state.equals("LOGGED_OUT"),"cached old profile revived logout");
        ok(decode(files(B,A,A,true)).state.equals("SWITCHING"),"login store mismatch");
        ok(decode(files(B,B,A,true)).state.equals("SWITCHING"),"stale nickname profile attached to new user");
        ok(decode(files(B,B,B,true)).userId.equals(B),"account switch");
        for(String key:new String[]{"user_id","userId","uid","id"}) {
            byte[][] alias=files(A,A,A,true);
            byte[][] p=store(kv("key_desc_userinfo",string(new JSONObject().put(key,A).toString())),new byte[0]);
            System.arraycopy(p,0,alias,3,3);ok(decode(alias).state.equals("READY"),"legacy profile key "+key);
        }
        byte[][] conflict=files(A,A,A,true);
        byte[][] conflictProfile=store(kv("key_desc_userinfo",string(new JSONObject().put("userid",A).put("user_id",B).toString())),new byte[0]);
        System.arraycopy(conflictProfile,0,conflict,3,3);ok(decode(conflict).state.equals("SWITCHING"),"conflicting identity aliases");
        unavailable(files("bad",A,A,true),"invalid id");
        byte[][] good=files(A,A,A,true);byte[] original=good[1].clone();
        good[1][good[1].length-1]=100;ok(decode(good).userId.equals(A),"unused allocated tail affected identity");
        good=files(A,A,A,true);good[1][20]^=1;unavailable(good,"CRC corruption");
        good=files(A,A,A,true);good[2][10]^=1;unavailable(good,"changed during read");
        good=files(A,A,A,true);good[0][28]^=1;good[2]=good[0].clone();unavailable(good,"meta/header size mismatch");
        good=files(A,A,A,true);good[0][104]=1;good[2]=good[0].clone();unavailable(good,"unsupported expiry");
        good=files(A,A,A,true);good[0][4]=5;good[2]=good[0].clone();unavailable(good,"future format");
        good=files(A,A,A,true);good[1]=new byte[XhsAccountStorage.MAX_STORE+1];unavailable(good,"budget");
        good=files(A,A,A,true);good[0]=new byte[4];unavailable(good,"short metadata");
        byte[] newer=cat(kv("login_user_id_key",string(B)),kv("login_account_info_key",string(new JSONObject().put("userId",B).put("isRealLogin",true).toString())));
        byte[][] l=store(cat(kv("login_user_id_key",string(A)),kv("login_user_id_key",new byte[0]),newer),original);
        good=files(B,B,B,true);System.arraycopy(l,0,good,0,3);ok(decode(good).userId.equals(B),"latest active write wins over old entry and tail");
        l=store(cat(newer,kv("login_user_id_key",new byte[0])),original);
        System.arraycopy(l,0,good,0,3);unavailable(good,"deleted identity revived");
        l=store(kv("login_account_info_key",string("{not-json")),original);
        good=files(A,A,A,true);System.arraycopy(l,0,good,0,3);unavailable(good,"malformed JSON");
        for(int length=0;length<30;length++){
            good=files(A,A,A,true);good[1]=Arrays.copyOf(good[1],length);unavailable(good,"truncation "+length);
        }
        System.out.println("PASS: "+checks+" production MMKV identity decoder checks; synthetic data only");
    }
}
