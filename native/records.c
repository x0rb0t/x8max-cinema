// Service publication goes through Android NsdManager. RTSP /info uses the same TXT bytes.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "dnssd.h"
#include "global.h"
struct record {
  char bytes[640];
  int len;
};
struct dnssd_s {
  char name[64], mac[6], pk[65];
  struct record air, audio;
};
static void append(struct record *r, const char *s) {
  size_t n = strlen(s);
  if (n > 255 || (size_t)r->len + n + 1 > sizeof(r->bytes)) return;
  r->bytes[r->len++] = (char)n;
  memcpy(r->bytes + r->len, s, n);
  r->len += (int)n;
}
dnssd_t *dnssd_init(const char *name, int n, const char *mac, int m, int *error, unsigned char pin) {
  dnssd_t *d = calloc(1, sizeof *d);
  *error = !d;
  if (d) {
    snprintf(d->name, sizeof d->name, "%.*s", n, name);
    memcpy(d->mac, mac, 6);
  }
  return d;
}
void dnssd_set_pk(dnssd_t *d, char *pk) {
  snprintf(d->pk, sizeof d->pk, "%s", pk);
  char id[32], key[68];
  const unsigned char *m = (const unsigned char *)d->mac;
  snprintf(id, sizeof id, "deviceid=%02X:%02X:%02X:%02X:%02X:%02X", m[0], m[1], m[2], m[3], m[4], m[5]);
  snprintf(key, sizeof key, "pk=%s", d->pk);
  const char *air[] = {id,
                       key,
                       "features=0x5A7FFEE6,0x0",
                       "model=" GLOBAL_MODEL,
                       "srcvers=" GLOBAL_VERSION,
                       "flags=0x4",
                       "vv=2",
                       "pw=false",
                       "pi=2e388006-13ba-4041-9a67-25dd4a43d536",
                       NULL};
  const char *au[] = {key,        "txtvers=1",         "ch=2",
                      "cn=2,3",   "da=true",           "et=0,3,5",
                      "vv=2",     "ft=0x5A7FFEE6,0x0", "am=" GLOBAL_MODEL,
                      "sf=0x4",   "sr=44100",          "ss=16",
                      "tp=UDP",   "vn=65537",          "vs=" GLOBAL_VERSION,
                      "pw=false", "md=0,1,2",          NULL};
  for (int i = 0; air[i]; i++) append(&d->air, air[i]);
  for (int i = 0; au[i]; i++) append(&d->audio, au[i]);
}
uint64_t dnssd_get_airplay_features(dnssd_t *d) { return 0x5A7FFEE6; }
const char *dnssd_get_name(dnssd_t *d, int *n) {
  *n = strlen(d->name);
  return d->name;
}
const char *dnssd_get_hw_addr(dnssd_t *d, int *n) {
  *n = 6;
  return d->mac;
}
const char *dnssd_get_airplay_txt(dnssd_t *d, int *n) {
  *n = d->air.len;
  return d->air.bytes;
}
const char *dnssd_get_raop_txt(dnssd_t *d, int *n) {
  *n = d->audio.len;
  return d->audio.bytes;
}
void dnssd_destroy(dnssd_t *d) { free(d); }
