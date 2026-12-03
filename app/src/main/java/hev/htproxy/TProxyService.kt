package hev.htproxy

/**
 * Class name and method names are fixed by hev-socks5-tunnel's own JNI file
 * (hev-jni.c registers natives for hev/htproxy/TProxyService). Do not rename.
 */
object TProxyService {
    @JvmStatic external fun TProxyStartService(configPath: String, fd: Int)
    @JvmStatic external fun TProxyStopService()
    @JvmStatic external fun TProxyGetStats(): LongArray
}
