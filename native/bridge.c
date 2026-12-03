#include <android/log.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "raop.h"
#include "x8_session.h"

typedef struct {
  jobject owner;
  jmethodID frame, geometry, reset, flush_audio, set_volume;
  jmethodID volume_db, offer_remote, end_remote;
  raop_t *server;
  dnssd_t *records;
  atomic_bool media_failed;
} Receiver;
static JavaVM *vm;
static pthread_key_t attached;
static void detach(void *p) {
  if (p) (*vm)->DetachCurrentThread(vm);
}
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *v, void *unused) {
  vm = v;
  pthread_key_create(&attached, detach);
  return JNI_VERSION_1_6;
}
static JNIEnv *env(void) {
  JNIEnv *e = NULL;
  if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) == JNI_EDETACHED) {
    if ((*vm)->AttachCurrentThread(vm, &e, NULL) != JNI_OK) return NULL;
    pthread_setspecific(attached, (void *)1);
  }
  return e;
}
static void check(JNIEnv *e) {
  if ((*e)->ExceptionCheck(e)) {
    (*e)->ExceptionDescribe(e);
    (*e)->ExceptionClear(e);
  }
}
static void submit(Receiver *r, int type, unsigned char *data, int size, uint64_t pts) {
  if (!data || size < 1 || size > 8 * 1024 * 1024) return;
  JNIEnv *e = env();
  if (!e) return;
  jobject buffer = (*e)->NewDirectByteBuffer(e, data, size);
  if (buffer) {
    (*e)->CallVoidMethod(e, r->owner, r->frame, type, buffer, (jlong)pts);
    (*e)->DeleteLocalRef(e, buffer);
  }
  check(e);
}
static void audio(void *p, raop_ntp_t *ntp, audio_decode_struct *s) {
  submit(p, s->ct, s->data, s->data_len, s->ntp_time_local);
}
static void video(void *p, raop_ntp_t *ntp, video_decode_struct *s) {
  if (s->data && s->data_len > 4 && !s->data[0]) submit(p, 0, s->data, s->data_len, s->ntp_time_local);
}
static void noop(void *p) {}
static void flush_audio(void *p) {
  Receiver *r = p;
  JNIEnv *e = env();
  if (e) {
    (*e)->CallVoidMethod(e, r->owner, r->flush_audio);
    check(e);
  }
}
static void reset(void *p, reset_type_t reason) {
  Receiver *r = p;
  JNIEnv *e = env();
  if (e) {
    (*e)->CallVoidMethod(e, r->owner, r->reset);
    check(e);
  }
}
static void conn_reset(void *p, int why) {
  Receiver *r = p;
  atomic_store(&r->media_failed, true);
}
bool x8_take_media_failure(void *p) {
  Receiver *r = p;
  return atomic_exchange(&r->media_failed, false);
}
void x8_media_ended(void *p) {
  // The HTTP thread has joined this owner's media workers. No old callback can reach its successor.
  x8_take_media_failure(p);
  reset(p, RESET_TYPE_RTP_SHUTDOWN);
}
static void geom_marker(void *p, float *a, float *b, float *c, float *d) {}
void x8_geometry(void *p, float sw, float sh, float x, float y, float w, float h) {
  if (!(sw > 0 && sh > 0 && w > 0 && h > 0 && sw <= 8192 && sh <= 8192 && w <= 8192 && h <= 8192 && x >= 0 &&
        y >= 0 && x <= 8192 && y <= 8192))
    return;
  Receiver *r = p;
  JNIEnv *e = env();
  if (e) {
    (*e)->CallVoidMethod(e, r->owner, r->geometry, (int)sw, (int)sh, (int)x, (int)y, (int)w, (int)h);
    check(e);
  }
}
static int codec(void *p, video_codec_t c) { return c == VIDEO_CODEC_H264 ? 0 : -1; }
static double client_volume(void *p) {
  Receiver *r = p;
  JNIEnv *e = env();
  return e ? (*e)->CallFloatMethod(e, r->owner, r->volume_db) : -144.0;
}
static void set_volume(void *p, float db) {
  Receiver *r = p;
  JNIEnv *e = env();
  if (e) {
    (*e)->CallVoidMethod(e, r->owner, r->set_volume, (jfloat)db);
    check(e);
  }
}
// The sender address comes from the current RTSP socket. Only the matching Bonjour service may receive its
// token.
void x8_remote_offer(void *p, void *conn, unsigned char *peer, int len, unsigned int scope, const char *id,
                     const char *key) {
  if ((len != 4 && len != 16) || !id || !key || !*id || !*key || strlen(id) > 16 || strlen(key) > 10 ||
      strspn(id, "0123456789abcdefABCDEF") != strlen(id) || strspn(key, "0123456789") != strlen(key))
    return;
  Receiver *r = p;
  JNIEnv *e = env();
  if (!e || (*e)->PushLocalFrame(e, 3) < 0) return;
  jbyteArray address = (*e)->NewByteArray(e, len);
  if (address) {
    (*e)->SetByteArrayRegion(e, address, 0, len, (const jbyte *)peer);
    jstring ident = (*e)->NewStringUTF(e, id), token = (*e)->NewStringUTF(e, key);
    if (ident && token)
      (*e)->CallVoidMethod(e, r->owner, r->offer_remote, (jlong)(intptr_t)conn, address, (jint)scope, ident,
                           token);
  }
  check(e);
  (*e)->PopLocalFrame(e, NULL);
}
void x8_remote_end(void *p, void *conn) {
  Receiver *r = p;
  JNIEnv *e = env();
  if (e) {
    (*e)->CallVoidMethod(e, r->owner, r->end_remote, (jlong)(intptr_t)conn);
    check(e);
  }
}
static void play(void *p, const char *url, float pos) {}
static void seek(void *p, float pos) {}
static float remove_item(void *p) { return 0; }
static void info(void *p, playback_info_t *s) { s->ready_to_play = false; }
static void logmsg(void *p, int level, const char *msg) {
  __android_log_write(ANDROID_LOG_DEBUG, "X8Protocol", msg);
}
JNIEXPORT jlong JNICALL Java_net_x8max_player_AirReceiver_open(JNIEnv *e, jobject self, jbyteArray addr,
                                                               jstring path) {
  Receiver *r = calloc(1, sizeof *r);
  if (!r) return 0;
  atomic_init(&r->media_failed, false);
  jclass cls = (*e)->GetObjectClass(e, self);
  r->owner = (*e)->NewGlobalRef(e, self);
  r->frame = (*e)->GetMethodID(e, cls, "packet", "(ILjava/nio/ByteBuffer;J)V");
  r->reset = (*e)->GetMethodID(e, cls, "sessionEnded", "()V");
  r->flush_audio = (*e)->GetMethodID(e, cls, "flushAudio", "()V");
  r->set_volume = (*e)->GetMethodID(e, cls, "setVolumeDb", "(F)V");
  r->volume_db = (*e)->GetMethodID(e, cls, "getVolumeDb", "()F");
  r->offer_remote = (*e)->GetMethodID(e, cls, "offerRemote", "(J[BILjava/lang/String;Ljava/lang/String;)V");
  r->end_remote = (*e)->GetMethodID(e, cls, "endRemote", "(J)V");
  r->geometry = (*e)->GetMethodID(e, cls, "geometry", "(IIIIII)V");
  unsigned char m[6];
  (*e)->GetByteArrayRegion(e, addr, 0, 6, (jbyte *)m);
  char id[18];
  snprintf(id, sizeof id, "%02X:%02X:%02X:%02X:%02X:%02X", m[0], m[1], m[2], m[3], m[4], m[5]);
  raop_callbacks_t cb = {.cls = r,
                         .audio_process = audio,
                         .audio_flush = flush_audio,
                         .video_process = video,
                         .video_pause = noop,
                         .video_resume = noop,
                         .conn_feedback = noop,
                         .conn_reset = conn_reset,
                         .video_reset = reset,
                         .video_set_codec = codec,
                         .video_report_size = geom_marker,
                         .audio_set_client_volume = client_volume,
                         .audio_set_volume = set_volume,
                         .on_video_play = play,
                         .on_video_scrub = seek,
                         .on_video_rate = seek,
                         .on_video_stop = noop,
                         .on_video_acquire_playback_info = info,
                         .on_video_playlist_remove = remove_item};
  int error = 0;
  r->records = dnssd_init("X8Max Cinema", 12, (char *)m, 6, &error, 0);
  r->server = raop_init(&cb);
  if (!r->server || !r->records) goto fail;
  const char *key = (*e)->GetStringUTFChars(e, path, NULL);
  int status = raop_init2(r->server, 0, id, key);
  (*e)->ReleaseStringUTFChars(e, path, key);
  if (status) goto fail;
  raop_set_log_callback(r->server, logmsg, NULL);
  raop_set_log_level(r->server, 4);
  raop_set_dnssd(r->server, r->records);
  raop_set_plist(r->server, "width", 1280);
  raop_set_plist(r->server, "height", 720);
  raop_set_plist(r->server, "maxFPS", 30);
  unsigned short port = 0;
  if (raop_start_httpd(r->server, &port) < 0 || !port) goto fail;
  raop_set_port(r->server, port);
  return (jlong)(intptr_t)r;
fail:
  if (r->server) raop_destroy(r->server);
  dnssd_destroy(r->records);
  (*e)->DeleteGlobalRef(e, r->owner);
  free(r);
  return 0;
}
JNIEXPORT jint JNICALL Java_net_x8max_player_AirReceiver_port(JNIEnv *e, jobject self, jlong h) {
  return raop_get_port(((Receiver *)(intptr_t)h)->server);
}
JNIEXPORT jbyteArray JNICALL Java_net_x8max_player_AirReceiver_txt(JNIEnv *e, jobject self, jlong h,
                                                                   jboolean air) {
  Receiver *r = (Receiver *)(intptr_t)h;
  int n;
  const char *p = air ? dnssd_get_airplay_txt(r->records, &n) : dnssd_get_raop_txt(r->records, &n);
  jbyteArray b = (*e)->NewByteArray(e, n);
  if (b) (*e)->SetByteArrayRegion(e, b, 0, n, (const jbyte *)p);
  return b;
}
JNIEXPORT void JNICALL Java_net_x8max_player_AirReceiver_closeNative(JNIEnv *e, jobject self, jlong h) {
  Receiver *r = (Receiver *)(intptr_t)h;
  raop_destroy(r->server);
  dnssd_destroy(r->records);
  (*e)->DeleteGlobalRef(e, r->owner);
  free(r);
}
