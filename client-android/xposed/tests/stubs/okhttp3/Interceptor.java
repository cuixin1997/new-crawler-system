package okhttp3;

/** Minimal reflection shape for constructing the proxy; requests are never executed. */
public interface Interceptor {
    Object intercept(Chain chain);

    interface Chain {
        Request request();
        Object proceed(Request request);
    }
}
