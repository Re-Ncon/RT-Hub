/*
 * JNI-обёртка ByeDPI для RT Hub (GPLv3).
 * main() ByeDPI переименован в byedpi_main (-Dmain=byedpi_main) и запускается
 * в потоке, который вызвал jniStart; остановка — shutdown() слушающего сокета.
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <getopt.h>
#include <sys/socket.h>
#include <android/log.h>

#include "params.h"

extern int server_fd;
extern int optreset;
int byedpi_main(int argc, char **argv);
void host_cache_clear(void);

static struct params defaults;
static int defaults_saved = 0;
static int log_pipe_ready = 0;

#include <pthread.h>
#include <stdio.h>

/* stdout/stderr ByeDPI → logcat (тег RTWP) */
static void *log_thread(void *arg)
{
    int fd = (int)(long)arg;
    char buf[1024];
    ssize_t n;
    size_t len = 0;
    char line[1024];
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        for (ssize_t i = 0; i < n; i++) {
            if (buf[i] == '\n' || len == sizeof(line) - 1) {
                line[len] = 0;
                if (len) __android_log_print(ANDROID_LOG_INFO, "RTWP", "ByeDPI: %s", line);
                len = 0;
            } else {
                line[len++] = buf[i];
            }
        }
    }
    return 0;
}

static void setup_log_pipe(void)
{
    if (log_pipe_ready) return;
    int p[2];
    if (pipe(p) < 0) return;
    setvbuf(stdout, 0, _IOLBF, 0);
    setvbuf(stderr, 0, _IONBF, 0);
    dup2(p[1], 1);
    dup2(p[1], 2);
    pthread_t t;
    pthread_create(&t, 0, log_thread, (void *)(long)p[0]);
    pthread_detach(t);
    log_pipe_ready = 1;
}

JNIEXPORT jint JNICALL
Java_com_rtwp_hub_dpi_ByeDpi_jniStart(JNIEnv *env, jclass cls, jobjectArray args)
{
    setup_log_pipe();
    if (!defaults_saved) {
        memcpy(&defaults, &params, sizeof(params));
        defaults_saved = 1;
    } else {
        memcpy(&params, &defaults, sizeof(params));
    }
    int argc = (*env)->GetArrayLength(env, args);
    char **argv = calloc(argc + 1, sizeof(char *));
    if (!argv) return -1;
    for (int i = 0; i < argc; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, args, i);
        const char *c = (*env)->GetStringUTFChars(env, s, 0);
        argv[i] = strdup(c);
        (*env)->ReleaseStringUTFChars(env, s, c);
        (*env)->DeleteLocalRef(env, s);
    }
    host_cache_clear();
    optind = 1;
    optreset = 1;
    server_fd = -1;

    __android_log_print(ANDROID_LOG_INFO, "RTWP", "ByeDPI: запуск, аргументов %d", argc);
    int res = byedpi_main(argc, argv);
    __android_log_print(ANDROID_LOG_INFO, "RTWP", "ByeDPI: остановлен (%d)", res);

    for (int i = 0; i < argc; i++) free(argv[i]);
    free(argv);
    return res;
}

JNIEXPORT void JNICALL
Java_com_rtwp_hub_dpi_ByeDpi_jniStop(JNIEnv *env, jclass cls)
{
    if (server_fd > 0) shutdown(server_fd, SHUT_RDWR);
}
