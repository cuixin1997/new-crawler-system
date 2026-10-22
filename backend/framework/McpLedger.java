package framework;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/** Durable retry receipts. A pending attempt is never automatically executed again. */
public final class McpLedger {
    private static final long KEEP_SECONDS = 24 * 60 * 60;
    private static final int MAX_RECEIPTS = 4096;
    private McpLedger() { }

    public static void ensure() {
        Db.execute("CREATE TABLE IF NOT EXISTS auth_mcp_write_receipt ("
                + "receipt_key CHAR(64) NOT NULL PRIMARY KEY, request_hash CHAR(64) NOT NULL,"
                + "username VARCHAR(32) NOT NULL, client_id VARCHAR(32) NOT NULL, tool VARCHAR(64) NOT NULL,"
                + "state VARCHAR(16) NOT NULL, result_json MEDIUMTEXT NOT NULL,"
                + "created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, INDEX idx_mcp_receipt_expiry (expires_at))"
                + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    static String key(String principal,String tool,String requestKey) {
        try {
            byte[] b=MessageDigest.getInstance("SHA-256").digest((principal+"\n"+tool+"\n"+requestKey).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(b);
        } catch(java.security.NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }

    @SuppressWarnings("unchecked")
    static Map<String,Object> replay(String key,String fingerprint) {
        List<Map<String,Object>> rows=Db.query("SELECT request_hash,state,result_json FROM auth_mcp_write_receipt WHERE receipt_key = ?",key);
        if(rows.isEmpty())return null;
        Map<String,Object> row=rows.get(0);
        if(!fingerprint.equals(row.get("request_hash")))throw new ApiException(409,"idempotencyKey已用于不同参数");
        if(!"done".equals(row.get("state")))throw new ApiException(409,"上次写请求的结果尚未确认，请核对对象实际状态；为避免重复操作，本键不会自动重试");
        Object result=McpJson.read(String.valueOf(row.get("result_json")));
        if(!(result instanceof Map<?,?>))throw new ApiException(409,"写请求收据不可用，请核对对象实际状态");
        return (Map<String,Object>)result;
    }

    /** Caller holds Auth -> Db; this insert intentionally precedes any business transaction. */
    static void reserve(String key,String fingerprint,McpAccess.Auth auth,String tool) {
        long now=System.currentTimeMillis()/1000;
        // Uncertain pending rows are retained until an operator resolves the underlying attempt.
        Db.execute("DELETE FROM auth_mcp_write_receipt WHERE state='done' AND expires_at < ?",now);
        Object count=Db.cell("SELECT COUNT(*) FROM auth_mcp_write_receipt");
        if(count instanceof Number n&&n.longValue()>=MAX_RECEIPTS)throw new ApiException(429,"写请求收据容量已满，请稍后重试或核对未确认请求");
        Db.execute("INSERT INTO auth_mcp_write_receipt (receipt_key,request_hash,username,client_id,tool,state,result_json,created_at,expires_at)"
                + " VALUES (?,?,?,?,?,'pending','',?,?)",key,fingerprint,auth.username(),auth.clientId(),tool,now,now+KEEP_SECONDS);
    }

    static void complete(String key,String fingerprint,Map<String,Object> result) {
        Map<String,Object> changed=Db.execute("UPDATE auth_mcp_write_receipt SET state='done',result_json=?"
                + " WHERE receipt_key=? AND request_hash=? AND state='pending'",Json.write(result),key,fingerprint);
        if(!(changed.get("affectedRows") instanceof Number n)||n.longValue()!=1)
            throw new ApiException(409,"操作结果收据未确认，请核对对象实际状态，勿直接重试");
    }
}
