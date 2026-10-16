package com.crawler.executor.hook;

import org.json.JSONException;
import org.json.JSONObject;

/** The process host is fixed by the first package, never by later shared packages. */
final class HostIdentity {
    final String packageName;
    final String processName;

    private HostIdentity(String packageName, String processName) {
        this.packageName = packageName;
        this.processName = processName;
    }

    boolean isXhs() {
        return "com.xingin.xhs".equals(packageName);
    }

    JSONObject envelope(String type) throws JSONException {
        return new JSONObject().put("type", type).put("app", packageName);
    }

    static final class Resolver {
        private final String processName;
        private HostIdentity resolved;

        Resolver(String processName) {
            this.processName = processName;
        }

        synchronized HostIdentity onPackageLoaded(boolean firstPackage,
                                                  String applicationPackage,
                                                  String callbackPackage) {
            if (resolved == null && firstPackage) {
                // Process names may contain :suffix or be unrelated custom names.
                String packageName = nonempty(applicationPackage)
                        ? applicationPackage : callbackPackage;
                if (nonempty(packageName)) resolved = new HostIdentity(packageName, processName);
            }
            return resolved;
        }

        private static boolean nonempty(String value) {
            return value != null && !value.isEmpty();
        }
    }
}
