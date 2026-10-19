package android.os;

/** JVM-only identity value; does not emulate Android process behavior. */
public final class Process {
    public static int myPid() { return 12345; }
}
