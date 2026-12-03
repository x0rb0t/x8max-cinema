#pragma once

#include <stdbool.h>

void x8_geometry(void *receiver, float sw, float sh, float x, float y, float w, float h);
void x8_remote_offer(void *receiver, void *conn, unsigned char *peer, int len, unsigned int scope,
                     const char *id, const char *key);
void x8_remote_end(void *receiver, void *conn);
bool x8_connection_failed(void *conn);
bool x8_take_media_failure(void *receiver);
void x8_media_ended(void *receiver);
