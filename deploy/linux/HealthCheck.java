package release;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Pattern;

/** Read-only readiness check. Does not initialize the application or connect to MySQL. */
public final class HealthCheck {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final Pattern SCRIPT = Pattern.compile("src=\"(/ui/assets/[^\" ]+\\.js)\"");

    public static void main(String[] args) {
        try {
            URI base = URI.create(args.length == 0 ? "http://127.0.0.1:8080/" : args[0]);
            if (!("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                    || base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                    || base.getFragment() != null || !(base.getPath().isEmpty() || "/".equals(base.getPath()))) {
                throw new IllegalArgumentException("Supply an HTTP(S) origin without credentials or a path");
            }
            HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            read(client, base.resolve("/docs"));
            String ui = read(client, base.resolve("/ui/"));
            var script = SCRIPT.matcher(ui);
            if (!ui.contains("id=\"root\"") || !script.find()) {
                throw new IllegalStateException("Built UI is missing");
            }
            read(client, base.resolve(script.group(1)));
            System.out.println("READY: API documentation, UI and JavaScript are available");
        } catch (Exception failure) {
            // No URL, credentials, response body or connection details in container health logs.
            System.err.println("NOT_READY: " + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static String read(HttpClient client, URI uri) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalStateException("HTTP endpoint is not ready");
        return response.body();
    }
}
