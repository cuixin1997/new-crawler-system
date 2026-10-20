package com.crawler.executor;

import org.json.JSONObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

/** Only public identity fields leave this decoder. No raw data or login credentials are retained. */
final class XhsAccountStorage {
    static final int MAX_STORE = 1024 * 1024;
    private static final Set<String> LOGIN_KEYS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("login_user_id_key", "login_account_info_key")));
    static final class Result {
        final String state, userId, nickname, redId;
        Result(String state, String userId, String nickname, String redId) {
            this.state=state; this.userId=userId; this.nickname=nickname; this.redId=redId;
        }
        static Result unavailable() { return new Result("UNAVAILABLE", "", "", ""); }
    }

    static Result decode(byte[][] files) {
        Map<String,byte[]> login=null, profile=null;
        try {
            if (files.length!=6) return Result.unavailable();
            login=decodeMap(files[1], files[0], files[2], LOGIN_KEYS);
            profile=decodeMap(files[4], files[3], files[5], Collections.singleton("key_desc_userinfo"));
            String uid=string(login.get("login_user_id_key"));
            JSONObject account=new JSONObject(string(login.get("login_account_info_key")));
            Object flag=account.opt("isRealLogin");
            if (Boolean.FALSE.equals(flag)) return new Result("LOGGED_OUT", "", "", "");
            if (!Boolean.TRUE.equals(flag) || !uid.matches("[a-f0-9]{24}")) return Result.unavailable();
            JSONObject user=new JSONObject(string(profile.get("key_desc_userinfo")));
            boolean profileMatches=false;
            for(String key:new String[]{"userid","user_id","userId","uid"}) if(user.has(key)) {
                if(!uid.equals(user.opt(key))) return new Result("SWITCHING", "", "", "");
                profileMatches=true;
            }
            if(!profileMatches) profileMatches=uid.equals(user.opt("id"));
            if (!uid.equals(account.opt("userId")) || !profileMatches)
                return new Result("SWITCHING", "", "", "");
            return new Result("READY",uid,display(field(user,"nickname","nick_name"),80),
                    display(field(user,"red_id","redId","redid"),128));
        } catch (Exception invalid) {
            // Never include parser errors or raw JSON in logs/results.
            return Result.unavailable();
        } finally {
            if (login!=null) login.values().forEach(v->Arrays.fill(v,(byte)0));
            if (profile!=null) profile.values().forEach(v->Arrays.fill(v,(byte)0));
        }
    }

    private static String field(JSONObject object,String... keys) {
        for(String key:keys) if(object.opt(key) instanceof String) return (String)object.opt(key);
        return "";
    }
    private static String display(String value,int max) {
        return value.codePoints().filter(c->!Character.isISOControl(c)).limit(max)
                .collect(StringBuilder::new,StringBuilder::appendCodePoint,StringBuilder::append).toString();
    }
    private static String utf8(byte[] data,int offset,int length) throws Exception {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data,offset,length)).toString();
    }
    private static int unsigned(byte[] data,int offset) {
        return ByteBuffer.wrap(data,offset,4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }
    private static long varint(byte[] data,int[] at,int limit) {
        long value=0;
        for(int shift=0;shift<35;shift+=7) {
            if(at[0]>=limit) throw new IllegalArgumentException();
            int b=data[at[0]++]&255; value|=(long)(b&127)<<shift;
            if(b<128) { if(value>0xffffffffL) throw new IllegalArgumentException(); return value; }
        }
        throw new IllegalArgumentException();
    }
    private static int length(byte[] data,int[] at,int limit) {
        long n=varint(data,at,limit);
        if(n>limit-at[0]) throw new IllegalArgumentException();
        return (int)n;
    }
    private static String string(byte[] value) throws Exception {
        if(value==null) throw new IllegalArgumentException();
        int[] at={0}; int n=length(value,at,value.length);
        if(at[0]+n!=value.length) throw new IllegalArgumentException();
        return utf8(value,at[0],n);
    }
    private static Map<String,byte[]> decodeMap(byte[] data,byte[] before,byte[] after,Set<String> keys) throws Exception {
        if(data.length<4 || data.length>MAX_STORE || before.length<32 || before.length>4096 || !Arrays.equals(before,after))
            throw new IllegalArgumentException();
        int size=unsigned(data,0), version=unsigned(before,4);
        if(version<1 || version>4 || size<1 || size>data.length-4 || (version>=3 && unsigned(before,28)!=size))
            throw new IllegalArgumentException();
        if(version>=4 && (before.length<112 || ByteBuffer.wrap(before,104,8).order(ByteOrder.LITTLE_ENDIAN).getLong()!=0))
            throw new IllegalArgumentException(); // Expiring/encrypted/unknown formats require an explicit adapter.
        CRC32 crc=new CRC32(); crc.update(data,4,size);
        if(crc.getValue()!=(unsigned(before,0)&0xffffffffL)) throw new IllegalArgumentException();
        int[] at={4};int limit=4+size;varint(data,at,limit); // MMKV's container placeholder.
        Map<String,byte[]> found=new HashMap<>();
        try {
            while(at[0]<limit) {
                int count=length(data,at,limit);
                if(count==0 || count>512) throw new IllegalArgumentException();
                String key=utf8(data,at[0],count);at[0]+=count;
                int n=length(data,at,limit);
                if(keys.contains(key)) {
                    byte[] old=found.remove(key);if(old!=null) Arrays.fill(old,(byte)0);
                    if(n>0) found.put(key,Arrays.copyOfRange(data,at[0],at[0]+n));
                }
                at[0]+=n;
            }
            return found;
        } catch(Exception invalid) { found.values().forEach(v->Arrays.fill(v,(byte)0));throw invalid; }
    }
}
