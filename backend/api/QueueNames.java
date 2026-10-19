package api;

import framework.ApiException;
import java.net.IDN;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/** Deterministic names from an intercepted endpoint, never from query parameters or credentials. */
final class QueueNames {
    private QueueNames() { }

    static String endpoint(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isEmpty()) return "";
        if (sourceUrl.length() > 4096 || sourceUrl.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw new ApiException("sourceUrl 必须是不超过4096字符的有效HTTP(S)地址");
        }
        try {
            URI uri = URI.create(sourceUrl);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getRawAuthority() == null || uri.getRawUserInfo() != null
                    || uri.getRawAuthority().contains("@")) throw new IllegalArgumentException();
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null) {
                // URI.getHost excludes international domain names; accept only a plain DNS authority here.
                String authority = uri.getRawAuthority();
                int colon = authority.lastIndexOf(':');
                if (colon >= 0) {
                    port = Integer.parseInt(authority.substring(colon + 1));
                    authority = authority.substring(0, colon);
                }
                if (authority.contains("%") || authority.contains("[") || authority.contains("]")) throw new IllegalArgumentException();
                host = IDN.toASCII(authority, IDN.USE_STD3_ASCII_RULES);
            }
            if (host.isEmpty() || port < -1 || port == 0 || port > 65535) throw new IllegalArgumentException();
            host = host.toLowerCase(Locale.ROOT);
            boolean defaultPort = port == -1 || (scheme.equalsIgnoreCase("http") && port == 80)
                    || (scheme.equalsIgnoreCase("https") && port == 443);
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            return host + (defaultPort ? "" : ":" + port) + path;
        } catch (RuntimeException e) {
            throw new ApiException("sourceUrl 必须是有效HTTP(S)地址，不能包含登录凭据");
        }
    }

    static String name(String sourceUrl, String prefix) {
        return fromEndpoint(endpoint(sourceUrl), prefix);
    }

    static String exchange(String targetApp) {
        if (targetApp == null || targetApp.isEmpty() || targetApp.length() > 255
                || targetApp.codePoints().anyMatch(c -> Character.isISOControl(c)
                        || Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw new ApiException("按APP/接口自动命名需要业务配置有效的targetApp包名");
        }
        String value = targetApp.replaceAll("[^A-Za-z0-9_]", "_").replaceAll("_+", "_")
                .replaceAll("^_+|_+$", "");
        if (value.isEmpty()) throw new ApiException("targetApp包名无法生成交换机名称");
        return value;
    }

    static String fromEndpoint(String endpoint, String prefix) {
        if (endpoint == null || endpoint.isEmpty()) throw new ApiException("自动生成队列名称需要本条拦截数据的 sourceUrl");
        if (prefix == null) prefix = "";
        if (prefix.length() > 64 || !prefix.matches("[A-Za-z0-9_]*")) throw new ApiException("队列前缀仅支持64位以内字母、数字和下划线");
        prefix = prefix.replaceAll("_+", "_").replaceAll("^_+|_+$", "");
        String raw = (prefix.isEmpty() ? "" : prefix + "_") + endpoint;
        String normalized = raw.replaceAll("[^A-Za-z0-9_]", "_").replaceAll("_+", "_")
                .replaceAll("^_+|_+$", "");
        if (normalized.isEmpty()) throw new ApiException("拦截地址无法生成有效队列名称");
        if (normalized.length() <= 255) return normalized;
        try {
            String suffix = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
            return normalized.substring(0, 238) + "_" + suffix;
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
