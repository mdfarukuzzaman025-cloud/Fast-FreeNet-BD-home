#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

/* Provided by hev-socks5-tunnel (src/hev-socks5-tunnel.h). Blocks until quit. */
int hev_socks5_tunnel_main_from_str(const unsigned char *config_str,
                                    unsigned int config_len, int tun_fd);
void hev_socks5_tunnel_quit(void);

#define TAG "tun2socks"

typedef struct {
    char *cfg;
    unsigned int len;
    int fd;
} run_arg;

static void *run_thread(void *p) {
    run_arg *a = (run_arg *)p;
    int rc = hev_socks5_tunnel_main_from_str((const unsigned char *)a->cfg, a->len, a->fd);
    __android_log_print(ANDROID_LOG_INFO, TAG, "hev tunnel exited rc=%d", rc);
    free(a->cfg);
    free(a);
    return NULL;
}

JNIEXPORT jint JNICALL
Java_com_arbdnet_app_vpn_Tun2Socks_startNative(JNIEnv *env, jclass clazz,
                                               jint tunFd, jstring host, jint port, jint mtu) {
    (void)clazz;
    const char *h = (*env)->GetStringUTFChars(env, host, NULL);
    if (!h) return -1;

    char *cfg = malloc(512);
    if (!cfg) { (*env)->ReleaseStringUTFChars(env, host, h); return -2; }
    int n = snprintf(cfg, 512,
        "tunnel:\n"
        "  mtu: %d\n"
        "socks5:\n"
        "  port: %d\n"
        "  address: %s\n"
        "  udp: 'udp'\n"
        "misc:\n"
        "  log-level: warn\n",
        (int)mtu, (int)port, h);
    (*env)->ReleaseStringUTFChars(env, host, h);
    if (n <= 0 || n >= 512) { free(cfg); return -3; }

    run_arg *a = malloc(sizeof(run_arg));
    if (!a) { free(cfg); return -2; }
    a->cfg = cfg;
    a->len = (unsigned int)n;
    a->fd = (int)tunFd;

    pthread_t th;
    if (pthread_create(&th, NULL, run_thread, a) != 0) {
        free(cfg);
        free(a);
        return -4;
    }
    pthread_detach(th);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_arbdnet_app_vpn_Tun2Socks_stopNative(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    hev_socks5_tunnel_quit();
}
