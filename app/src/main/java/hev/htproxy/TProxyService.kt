package hev.htproxy

/**
 * Class and method signatures are fixed by hev-socks5-tunnel's own JNI table (hev-jni.c):
 *   TProxyStartService (Ljava/lang/String;I)Z
 *   TProxyStopService  ()Z
 *   TProxyIsRunning    ()Z
 *   TProxyGetStats     ()[J
 * All four must exist with exactly these types or System.loadLibrary aborts the app.
 */
object TProxyService {
    @JvmStatic external fun TProxyStartService(configPath: String, fd: Int): Boolean
    @JvmStatic external fun TProxyStopService(): Boolean
    @JvmStatic external fun TProxyIsRunning(): Boolean
    @JvmStatic external fun TProxyGetStats(): LongArray
}
