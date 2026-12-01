cmake_minimum_required(VERSION 3.18)
project(x8receiver C)
set(ux "${DEPS}/ux/lib")
file(GLOB sources "${ux}/*.c" "${ux}/llhttp/*.c" "${ux}/playfair/*.c")
list(REMOVE_ITEM sources "${ux}/dnssd.c" "${ux}/raop.c" "${ux}/raop_rtp_mirror.c")
# Pass through the offsets exposed by later upstream UxPlay, retaining the pinned release.
file(READ "${ux}/raop_rtp_mirror.c" mirror)
string(REPLACE "raop_rtp_mirror->callbacks.video_report_size(raop_rtp_mirror->callbacks.cls, &width_source, &height_source, &width, &height);" "extern void x8_geometry(void*,float,float,float,float,float,float); x8_geometry(raop_rtp_mirror->callbacks.cls,width_source,height_source,unknown_w,unknown_h,width,height);" mirror "${mirror}")
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/mirror.c" "${mirror}")
# DACP credentials are scoped to the RTSP socket that actually supplied them.
file(READ "${ux}/raop.c" raop)
string(REPLACE "if (active_remote) {" "if (active_remote && http_request_get_header(request, \"DACP-ID\") && cseq) { extern void x8_remote_offer(void*,void*,unsigned char*,int,unsigned int,const char*,const char*); x8_remote_offer(raop->callbacks.cls,conn,conn->remote,conn->remotelen,conn->zone_id,http_request_get_header(request,\"DACP-ID\"),active_remote);" raop "${raop}")
string(REPLACE "if (raop->callbacks.conn_destroy) {" "if (conn->have_active_remote) { extern void x8_remote_end(void*,void*); x8_remote_end(raop->callbacks.cls,conn); } if (raop->callbacks.conn_destroy) {" raop "${raop}")
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/receiver_raop.c" "${raop}")
add_library(receiver SHARED bridge.c records.c "${CMAKE_CURRENT_BINARY_DIR}/receiver_raop.c" "${CMAKE_CURRENT_BINARY_DIR}/mirror.c" ${sources})
target_include_directories(receiver PRIVATE "${ux}" "${ux}/llhttp" "${ux}/playfair" "${PREFIX}/ssl/include" "${DEPS}/openssl/include" "${DEPS}/plist/include")
target_compile_definitions(receiver PRIVATE PLIST_210 PLIST_230 OPENSSL_API_COMPAT=0x10101000L _GNU_SOURCE)
target_compile_options(receiver PRIVATE
  "-ffile-prefix-map=${DEPS}=deps"
  "-ffile-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=generated"
  "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=native"
  -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(receiver PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
target_link_libraries(receiver PRIVATE "${PREFIX}/prefix/lib/libplist-2.0.a" "${PREFIX}/ssl/libcrypto.a" log m dl)
