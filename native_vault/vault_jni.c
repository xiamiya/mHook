#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <time.h>
#include <dlfcn.h>
#include <stdio.h>

#include "micro-ecc/uECC.h"
#include "vault_strings.h"
#include "expected_text_sha.h"

/*
 * libmhookvault —— 授权校验 + 引擎密钥派生（全部在 native）
 *  - 内置 P-256 公钥验签（micro-ecc）
 *  - 机器码由 so 自算（JNI 反射 Build + ANDROID_ID）
 *  - 校验 payload 的 features/exp
 *  - 自身 .text 段 SHA-256 自校验：被 patch 即拒绝（g_tampered）
 *  - 关键字符串密文存储（dstr 运行时解密）
 *  - 全通过才派生正确引擎密钥，否则垃圾 key
 */

static const uint8_t K[32] = {
        0x7b, 0x51, 0xc4, 0x1d, 0x9e, 0x02, 0xa8, 0x63,
        0x35, 0xf0, 0x8c, 0x27, 0xd1, 0x4a, 0x6e, 0xbb,
        0x19, 0xe2, 0x73, 0x5f, 0xaa, 0x08, 0xc6, 0x34,
        0x92, 0x1b, 0xdd, 0x67, 0x40, 0xfe, 0x25, 0x83
};

/* 签发端 P-256 公钥（X||Y）；-DVAULT_PUB=... 仅用于自测覆盖 */
#ifndef VAULT_PUB
#define VAULT_PUB { \
        0xe1, 0xcb, 0x35, 0x09, 0xa4, 0xf8, 0x01, 0x58, 0x9b, 0xc8, 0xaa, 0x70, 0x1c, 0x15, 0xe2, 0xcf, \
        0x72, 0x50, 0xe1, 0x3c, 0x09, 0x5e, 0x2a, 0xa0, 0x57, 0xd8, 0xc1, 0x7c, 0x9e, 0x6e, 0x1c, 0x48, \
        0xd4, 0xb0, 0xd9, 0xe8, 0xc4, 0x19, 0x88, 0xe4, 0xd9, 0x02, 0x24, 0x41, 0x6d, 0xe6, 0x8e, 0x6a, \
        0x51, 0x7e, 0xc0, 0x2f, 0x03, 0xd1, 0x31, 0x42, 0xc1, 0xea, 0x49, 0x00, 0x98, 0x60, 0xe9, 0xbe \
}
#endif
static const uint8_t PUB[64] = VAULT_PUB;

static inline uint32_t rotl(uint32_t x, int r) {
    return (x << r) | (x >> (32 - r));
}

/* ===================== SHA-256 ===================== */
typedef struct { uint32_t h[8]; uint64_t len; uint8_t buf[64]; size_t n; } sha256_ctx;
static const uint32_t KT[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};
#define ROTR(x,n) (((x)>>(n))|((x)<<(32-(n))))
#define CH(x,y,z)  (((x)&(y))^((~(x))&(z)))
#define MAJ(x,y,z) (((x)&(y))^((x)&(z))^((y)&(z)))
#define BS0(x) (ROTR(x,2)^ROTR(x,13)^ROTR(x,22))
#define BS1(x) (ROTR(x,6)^ROTR(x,11)^ROTR(x,25))
#define SS0(x) (ROTR(x,7)^ROTR(x,18)^((x)>>3))
#define SS1(x) (ROTR(x,17)^ROTR(x,19)^((x)>>10))
static uint32_t be32(const uint8_t *p){ return ((uint32_t)p[0]<<24)|((uint32_t)p[1]<<16)|((uint32_t)p[2]<<8)|p[3]; }
static void sha_init(sha256_ctx *c){ c->h[0]=0x6a09e667;c->h[1]=0xbb67ae85;c->h[2]=0x3c6ef372;c->h[3]=0xa54ff53a;c->h[4]=0x510e527f;c->h[5]=0x9b05688c;c->h[6]=0x1f83d9ab;c->h[7]=0x5be0cd19;c->len=0;c->n=0; }
static void sha_block(sha256_ctx *c, const uint8_t *p){
    uint32_t w[64];
    for(int i=0;i<16;i++) w[i]=be32(p+i*4);
    for(int i=16;i<64;i++) w[i]=SS1(w[i-2])+w[i-7]+SS0(w[i-15])+w[i-16];
    uint32_t a=c->h[0],b=c->h[1],cc=c->h[2],d=c->h[3],e=c->h[4],f=c->h[5],g=c->h[6],hh=c->h[7];
    for(int i=0;i<64;i++){ uint32_t t1=hh+BS1(e)+CH(e,f,g)+KT[i]+w[i]; uint32_t t2=BS0(a)+MAJ(a,b,cc); hh=g;g=f;f=e;e=d+t1;d=cc;cc=b;b=a;a=t1+t2; }
    c->h[0]+=a;c->h[1]+=b;c->h[2]+=cc;c->h[3]+=d;c->h[4]+=e;c->h[5]+=f;c->h[6]+=g;c->h[7]+=hh;
}
static void sha_update(sha256_ctx *c,const uint8_t*p,size_t len){ c->len+=(uint64_t)len*8; while(len>0){ size_t t=64-c->n; if(t>len)t=len; memcpy(c->buf+c->n,p,t); c->n+=t;p+=t;len-=t; if(c->n==64){sha_block(c,c->buf);c->n=0;} } }
static void sha_final(sha256_ctx *c,uint8_t out[32]){ uint64_t bits=c->len; uint8_t pad=0x80,z=0; sha_update(c,&pad,1); while(c->n!=56) sha_update(c,&z,1); uint8_t lb[8]; for(int i=0;i<8;i++) lb[i]=(uint8_t)(bits>>(56-i*8)); sha_update(c,lb,8); for(int i=0;i<8;i++){ out[i*4]=(uint8_t)(c->h[i]>>24);out[i*4+1]=(uint8_t)(c->h[i]>>16);out[i*4+2]=(uint8_t)(c->h[i]>>8);out[i*4+3]=(uint8_t)c->h[i]; } }
static void sha256(const uint8_t* d, size_t n, uint8_t out[32]){ sha256_ctx c; sha_init(&c); sha_update(&c,d,n); sha_final(&c,out); }

/* ===================== 字符串解密 / 自身完整性 ===================== */
static void dstr(char *out, const volatile unsigned char *e, int n) {
    for (int i = 0; i < n; i++) out[i] = (char) (e[i] ^ 0x5A ^ ((i * 7) & 0xFF));
    out[n] = 0;
}

static volatile int g_tampered = 0;

/* 读自身文件 .text 段 SHA-256，与内嵌期望比对；不符即 tampered（读取失败不误判）。 */
static void self_check(void) {
    Dl_info info;
    if (!dladdr((void *) &self_check, &info) || info.dli_fname == NULL) return;
    FILE *f = fopen(info.dli_fname, "rb");
    if (!f) return;
    unsigned char hdr[64];
    if (fread(hdr, 1, 64, f) != 64 || hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') { fclose(f); return; }
    unsigned long shoff = *(unsigned long *) (hdr + 0x28);
    unsigned short shent = *(unsigned short *) (hdr + 0x3A);
    unsigned short shnum = *(unsigned short *) (hdr + 0x3C);
    unsigned short shstr = *(unsigned short *) (hdr + 0x3E);
    if (shoff == 0 || shent < 64 || shnum == 0 || shstr >= shnum) { fclose(f); return; }
    unsigned char sh[64];
    if (fseek(f, (long) (shoff + (unsigned long) shstr * shent), SEEK_SET) != 0 || fread(sh, 1, 64, f) != 64) { fclose(f); return; }
    unsigned long str_off = *(unsigned long *) (sh + 0x18);
    unsigned long str_sz = *(unsigned long *) (sh + 0x20);
    if (str_sz == 0 || str_sz > (1u << 20)) { fclose(f); return; }
    unsigned char *strtab = (unsigned char *) malloc((size_t) str_sz);
    if (!strtab) { fclose(f); return; }
    if (fseek(f, (long) str_off, SEEK_SET) != 0 || fread(strtab, 1, (size_t) str_sz, f) != (size_t) str_sz) { free(strtab); fclose(f); return; }
    unsigned long text_off = 0, text_sz = 0;
    for (unsigned short i = 0; i < shnum; i++) {
        if (fseek(f, (long) (shoff + (unsigned long) i * shent), SEEK_SET) != 0 || fread(sh, 1, 64, f) != 64) break;
        unsigned int name = *(unsigned int *) sh;
        if (name < str_sz && strcmp((char *) (strtab + name), ".text") == 0) {
            text_off = *(unsigned long *) (sh + 0x18);
            text_sz = *(unsigned long *) (sh + 0x20);
            break;
        }
    }
    free(strtab);
    if (text_off == 0 || text_sz == 0 || text_sz > (64u << 20)) { fclose(f); return; }
    unsigned char *buf = (unsigned char *) malloc((size_t) text_sz);
    if (!buf) { fclose(f); return; }
    if (fseek(f, (long) text_off, SEEK_SET) != 0 || fread(buf, 1, (size_t) text_sz, f) != (size_t) text_sz) { free(buf); fclose(f); return; }
    fclose(f);
    unsigned char d[32];
    sha256(buf, (size_t) text_sz, d);
    free(buf);
    int diff = 0;
    for (int i = 0; i < 32; i++) if (d[i] != EXPECTED_TEXT_SHA[i]) { diff = 1; break; }
    if (diff) g_tampered = 1;
}

__attribute__((constructor)) static void vault_onload(void) {
    self_check();
}

/* ===================== base64url 解析 ===================== */
static int b64val(int c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '-' || c == '+') return 62;
    if (c == '_' || c == '/') return 63;
    return -1;
}
static int b64url_decode(const uint8_t *in, int n, uint8_t *out) {
    int acc = 0, bits = 0, pn = 0;
    for (int i = 0; i < n; i++) {
        int v = b64val(in[i]);
        if (v < 0) break;
        acc = (acc << 6) | v;
        bits += 6;
        if (bits >= 8) { bits -= 8; out[pn++] = (uint8_t)((acc >> bits) & 0xFF); }
    }
    return pn;
}

/* ===================== DER ECDSA 签名 -> r||s(64) ===================== */
static int der_to_rs(const uint8_t *der, int len, uint8_t rs[64]) {
    if (len < 8 || der[0] != 0x30) return -1;
    int i = 1;
    int seqlen = der[i++];
    if (seqlen & 0x80) { int n = seqlen & 0x7f; i += n; }
    if (i >= len || der[i] != 0x02) return -1;
    i++;
    int rlen = der[i++];
    if (i + rlen > len) return -1;
    const uint8_t *r = der + i;
    i += rlen;
    if (i >= len || der[i] != 0x02) return -1;
    i++;
    int slen = der[i++];
    if (i + slen > len) return -1;
    const uint8_t *s = der + i;
    while (rlen > 1 && r[0] == 0x00) { r++; rlen--; }
    while (slen > 1 && s[0] == 0x00) { s++; slen--; }
    if (rlen > 32 || slen > 32) return -1;
    memset(rs, 0, 64);
    memcpy(rs + (32 - rlen), r, rlen);
    memcpy(rs + 32 + (32 - slen), s, slen);
    return 0;
}

/* ===================== 机器码（native 自算，JNI 反射，与 Java 算法一致） ===================== */
static const char B32C[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

static jstring jstr(JNIEnv *env, const char *cls, const char *name, const char *sig) {
    jclass c = (*env)->FindClass(env, cls);
    if (!c) { if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env); return NULL; }
    jfieldID f = (*env)->GetStaticFieldID(env, c, name, sig);
    if (!f) { if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env); return NULL; }
    jstring s = (jstring)(*env)->GetStaticObjectField(env, c, f);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    return s;
}
static void append_jstr(JNIEnv *env, jstring s, char *buf, int cap, int *len) {
    if (!s) return;
    const char *p = (*env)->GetStringUTFChars(env, s, NULL);
    if (p) {
        int l = (int) strlen(p);
        if (*len + l < cap - 1) { memcpy(buf + *len, p, l); *len += l; }
        (*env)->ReleaseStringUTFChars(env, s, p);
    }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}
static int native_machine_code(JNIEnv *env, char *out, int cap) {
    char sBuild[32], sAT[48], sCtx[32], sSec[48], sCur[32], sSigCur[40], sGcr[32], sSigGcr[48], sGs[16], sSigGs[72], sAid[16], sSigStr[24];
    char sBoard[16], sBrand[16], sDevice[16], sHw[16], sModel[16], sProduct[16], sManu[32], sFp[24];
    dstr(sBuild, S_CLS_BUILD, sizeof(S_CLS_BUILD)); dstr(sAT, S_CLS_AT, sizeof(S_CLS_AT));
    dstr(sCtx, S_CLS_CTX, sizeof(S_CLS_CTX)); dstr(sSec, S_CLS_SEC, sizeof(S_CLS_SEC));
    dstr(sCur, S_M_CURAPP, sizeof(S_M_CURAPP)); dstr(sSigCur, S_SIG_CURAPP, sizeof(S_SIG_CURAPP));
    dstr(sGcr, S_M_GETCR, sizeof(S_M_GETCR)); dstr(sSigGcr, S_SIG_GETCR, sizeof(S_SIG_GETCR));
    dstr(sGs, S_M_GETSTR, sizeof(S_M_GETSTR)); dstr(sSigGs, S_SIG_GETSTR, sizeof(S_SIG_GETSTR));
    dstr(sAid, S_KEY_AID, sizeof(S_KEY_AID)); dstr(sSigStr, S_SIG_STR, sizeof(S_SIG_STR));
    dstr(sBoard, S_F_BOARD, sizeof(S_F_BOARD)); dstr(sBrand, S_F_BRAND, sizeof(S_F_BRAND));
    dstr(sDevice, S_F_DEVICE, sizeof(S_F_DEVICE)); dstr(sHw, S_F_HARDWARE, sizeof(S_F_HARDWARE));
    dstr(sModel, S_F_MODEL, sizeof(S_F_MODEL)); dstr(sProduct, S_F_PRODUCT, sizeof(S_F_PRODUCT));
    dstr(sManu, S_F_MANUFACTURER, sizeof(S_F_MANUFACTURER)); dstr(sFp, S_F_FINGERPRINT, sizeof(S_F_FINGERPRINT));

    char raw[512]; int rl = 0;
    jstring board = jstr(env, sBuild, sBoard, sSigStr);
    jstring brand = jstr(env, sBuild, sBrand, sSigStr);
    jstring device = jstr(env, sBuild, sDevice, sSigStr);
    jstring hw = jstr(env, sBuild, sHw, sSigStr);
    jstring model = jstr(env, sBuild, sModel, sSigStr);
    jstring product = jstr(env, sBuild, sProduct, sSigStr);
    jstring manu = jstr(env, sBuild, sManu, sSigStr);
    jstring fp = jstr(env, sBuild, sFp, sSigStr);
    jstring aid = NULL;
    jclass at = (*env)->FindClass(env, sAT);
    if (at) {
        jmethodID cur = (*env)->GetStaticMethodID(env, at, sCur, sSigCur);
        if (cur) {
            jobject app = (*env)->CallStaticObjectMethod(env, at, cur);
            if (app) {
                jclass ctxc = (*env)->FindClass(env, sCtx);
                jmethodID gcr = ctxc ? (*env)->GetMethodID(env, ctxc, sGcr, sSigGcr) : NULL;
                if (gcr) {
                    jobject cr = (*env)->CallObjectMethod(env, app, gcr);
                    jclass sc = (*env)->FindClass(env, sSec);
                    if (cr && sc) {
                        jmethodID gs = (*env)->GetStaticMethodID(env, sc, sGs, sSigGs);
                        if (gs) {
                            jstring key = (*env)->NewStringUTF(env, sAid);
                            aid = (jstring)(*env)->CallStaticObjectMethod(env, sc, gs, cr, key);
                        }
                    }
                }
            }
        }
    }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    append_jstr(env, aid, raw, sizeof(raw), &rl);
    const char *sep = "|";
    jstring parts[8] = {board, brand, device, hw, model, product, manu, fp};
    for (int i = 0; i < 8; i++) {
        memcpy(raw + rl, sep, 1); rl++;
        append_jstr(env, parts[i], raw, sizeof(raw), &rl);
    }
    uint8_t h[32]; sha256((const uint8_t*)raw, (size_t)rl, h);
    uint32_t buffer = 0; int bits = 0; int o = 0;
    for (int i = 0; i < 15; i++) {
        buffer = (buffer << 8) | h[i];
        bits += 8;
        while (bits >= 5) { out[o++] = B32C[(buffer >> (bits - 5)) & 31]; bits -= 5; }
    }
    if (bits > 0) out[o++] = B32C[(buffer << (5 - bits)) & 31];
    out[o] = 0;
    return 0;
}

/* ===================== payload 校验 + 派生 ===================== */
static int find_key(const uint8_t *buf, int len, const char *key, int klen) {
    for (int i = 0; i + klen <= len; i++) {
        if (memcmp(buf + i, key, klen) == 0) return i + klen;
    }
    return -1;
}
static int get_val(const uint8_t *buf, int len, const char *key, int klen, char *out, int cap) {
    int at = find_key(buf, len, key, klen);
    if (at < 0) return -1;
    int o = 0;
    for (int i = at; i < len; i++) {
        char ch = (char) buf[i];
        if (ch == ';' || ch == '\n' || ch == '\r') break;
        if (o < cap - 1) out[o++] = ch;
    }
    out[o] = 0;
    return o;
}
static long parse_long(const uint8_t *buf, int len, const char *key, int klen) {
    char v[32];
    if (get_val(buf, len, key, klen, v, sizeof(v)) <= 0) return -1;
    return atol(v);
}
static void derive_from_ek(const uint8_t *ek, int ekLen, uint8_t out[32]) {
    for (int i = 0; i < 32; i++) out[i] = (uint8_t)(K[i] ^ (uint8_t)(0x3C + i * 17));
    if (ek == NULL || ekLen != 32) return;
    uint32_t s[8];
    for (int i = 0; i < 8; i++) {
        s[i] = ((uint32_t) K[i * 4] << 24) | ((uint32_t) K[i * 4 + 1] << 16)
               | ((uint32_t) K[i * 4 + 2] << 8) | (uint32_t) K[i * 4 + 3];
        s[i] ^= ((uint32_t) ek[i * 4] << 24) | ((uint32_t) ek[i * 4 + 1] << 16)
                | ((uint32_t) ek[i * 4 + 2] << 8) | (uint32_t) ek[i * 4 + 3];
    }
    for (int r = 0; r < 73; r++) {
        for (int i = 0; i < 8; i++) {
            uint32_t t = s[(i + 1) & 7] ^ (s[(i + 3) & 7] + rotl(s[(i + 5) & 7], 7));
            s[i] = rotl((s[i] + t) ^ (s[(i + 2) & 7] >> 3), 11) * 0x9E3779B1u;
        }
    }
    for (int i = 0; i < 8; i++) {
        out[i * 4] = (uint8_t)(s[i] >> 24); out[i * 4 + 1] = (uint8_t)(s[i] >> 16);
        out[i * 4 + 2] = (uint8_t)(s[i] >> 8); out[i * 4 + 3] = (uint8_t) s[i];
    }
}

static long verify_core(JNIEnv *env, const uint8_t *lic, int n, long javaNowMs,
                        const uint8_t *mcHint, int mchLen, uint8_t outKey[32]) {
    for (int i = 0; i < 32; i++) outKey[i] = (uint8_t)(K[i] ^ (uint8_t)(0xA5 + i * 31));
    /* 自身完整性：被 patch 直接拒绝 */
    if (g_tampered) {
        for (int i = 0; i < 32; i++) outKey[i] = (uint8_t)(K[i] ^ (uint8_t)(0x11 + i * 29));
        return -1;
    }
    if (lic == NULL || n < 16 || n > 65536) return -1;
    int dot = -1;
    for (int i = 0; i < n; i++) { if (lic[i] == '.' || lic[i] == '\n' || lic[i] == '\r') { dot = i; break; } }
    if (dot <= 0) return -1;
    uint8_t pay[4096]; int pn = b64url_decode(lic, dot, pay);
    if (pn <= 0 || pn >= (int)sizeof(pay)) return -1;
    int sigStart = dot + 1; int sigN = n - sigStart;
    while (sigN > 0 && (lic[sigStart + sigN - 1] == '\n' || lic[sigStart + sigN - 1] == '\r' || lic[sigStart + sigN - 1] == ' ')) sigN--;
    uint8_t sigDer[256]; int dl = b64url_decode(lic + sigStart, sigN, sigDer);
    if (dl <= 0) return -1;
    uint8_t hash[32]; sha256(pay, (size_t) pn, hash);
    uint8_t rs[64];
    if (der_to_rs(sigDer, dl, rs) != 0) return -1;
    if (!uECC_verify(PUB, hash, 32, rs, uECC_secp256r1())) return -1;
    char mc[64];
    int got = 0;
    if (native_machine_code(env, mc, sizeof(mc)) == 0 && mc[0]) got = 1;
    if (!got && mcHint != NULL && mchLen > 0 && mchLen < (int) sizeof(mc)) {
        memcpy(mc, mcHint, (size_t) mchLen);
        mc[mchLen] = 0;
        got = 1;
    }
    if (!got) return -1;
    char vbuf[128];
    if (get_val(pay, pn, "mc=", 3, vbuf, sizeof(vbuf)) <= 0) return -1;
    if (strcmp(vbuf, mc) != 0) return -1;
    if (find_key(pay, pn, "features=deshell", 16) < 0) return -1;
    long exp = parse_long(pay, pn, "exp=", 4);
    if (exp < 0) exp = 0;
    long now = javaNowMs > 0 ? javaNowMs : 0;
    time_t t = time(NULL);
    long sysMs = (long) t * 1000L;
    if (sysMs > now) now = sysMs;
    if (exp > 0 && now > exp) return -1;
    uint8_t ek[64]; int ekl = 0;
    {
        int at = find_key(pay, pn, "ek=", 3);
        if (at >= 0) {
            int acc = 0, bits = 0;
            for (int i = at; i < pn; i++) {
                int ch = pay[i];
                if (ch == ';' || ch == ' ' || ch == '\n' || ch == '\r') break;
                int v = b64val(ch);
                if (v < 0) break;
                acc = (acc << 6) | v; bits += 6;
                if (bits >= 8) { bits -= 8; if (ekl < 64) ek[ekl++] = (uint8_t)((acc >> bits) & 0xFF); }
            }
        }
    }
    derive_from_ek(ekl == 32 ? ek : NULL, ekl, outKey);
    return exp;
}

/* ===================== JNI 导出 ===================== */

JNIEXPORT jbyteArray JNICALL
Java_cn_mhook_license_VaultNative_deriveKeyFromLicenseNative(JNIEnv *env, jclass clazz, jbyteArray licArr) {
    uint8_t out[32];
    for (int i = 0; i < 32; i++) out[i] = (uint8_t)(K[i] ^ (uint8_t)(0xA5 + i * 31));
    if (licArr != NULL) {
        jsize n = (*env)->GetArrayLength(env, licArr);
        uint8_t *lic = (uint8_t *) malloc((size_t)(n > 0 ? n : 1));
        if (lic != NULL) {
            (*env)->GetByteArrayRegion(env, licArr, 0, n, (jbyte *) lic);
            verify_core(env, lic, (int) n, 0, NULL, 0, out);
            free(lic);
        }
    }
    jbyteArray res = (*env)->NewByteArray(env, 32);
    if (res != NULL) (*env)->SetByteArrayRegion(env, res, 0, 32, (jbyte *) out);
    return res;
}

JNIEXPORT jlong JNICALL
Java_cn_mhook_license_VaultNative_verifyLicenseNative(JNIEnv *env, jclass clazz, jbyteArray licArr, jlong nowMs, jbyteArray mcArr) {
    if (licArr == NULL) return -1;
    jsize n = (*env)->GetArrayLength(env, licArr);
    if (n <= 0) return -1;
    uint8_t *lic = (uint8_t *) malloc((size_t) n);
    if (lic == NULL) return -1;
    (*env)->GetByteArrayRegion(env, licArr, 0, n, (jbyte *) lic);
    jsize mn = mcArr != NULL ? (*env)->GetArrayLength(env, mcArr) : 0;
    uint8_t *mc = NULL;
    if (mn > 0) {
        mc = (uint8_t *) malloc((size_t) mn);
        if (mc != NULL) (*env)->GetByteArrayRegion(env, mcArr, 0, mn, (jbyte *) mc);
    }
    uint8_t key[32];
    long exp = verify_core(env, lic, (int) n, (long) nowMs, mc, (int) mn, key);
    free(lic);
    if (mc != NULL) free(mc);
    return (jlong) exp;
}

JNIEXPORT jbyteArray JNICALL
Java_cn_mhook_license_VaultNative_deriveEngineKeyNative(JNIEnv *env, jclass clazz, jbyteArray licArr, jlong nowMs, jbyteArray mcArr) {
    uint8_t out[32];
    for (int i = 0; i < 32; i++) out[i] = (uint8_t)(K[i] ^ (uint8_t)(0xA5 + i * 31));
    if (licArr != NULL) {
        jsize n = (*env)->GetArrayLength(env, licArr);
        if (n > 0) {
            uint8_t *lic = (uint8_t *) malloc((size_t) n);
            if (lic != NULL) {
                (*env)->GetByteArrayRegion(env, licArr, 0, n, (jbyte *) lic);
                jsize mn = mcArr != NULL ? (*env)->GetArrayLength(env, mcArr) : 0;
                uint8_t *mc = NULL;
                if (mn > 0) {
                    mc = (uint8_t *) malloc((size_t) mn);
                    if (mc != NULL) (*env)->GetByteArrayRegion(env, mcArr, 0, mn, (jbyte *) mc);
                }
                verify_core(env, lic, (int) n, (long) nowMs, mc, (int) mn, out);
                if (mc != NULL) free(mc);
                free(lic);
            }
        }
    }
    jbyteArray res = (*env)->NewByteArray(env, 32);
    if (res != NULL) (*env)->SetByteArrayRegion(env, res, 0, 32, (jbyte *) out);
    return res;
}

JNIEXPORT jstring JNICALL
Java_cn_mhook_license_VaultNative_mcn(JNIEnv *env, jclass clazz) {
    char mc[64];
    if (native_machine_code(env, mc, sizeof(mc)) == 0) {
        return (*env)->NewStringUTF(env, mc);
    }
    return NULL;
}

JNIEXPORT jbyteArray JNICALL
Java_cn_mhook_license_VaultNative_deriveKeyNative(JNIEnv *env, jclass clazz, jbyteArray ekArr) {
    uint8_t out[32];
    for (int i = 0; i < 32; i++) out[i] = (uint8_t)(K[i] ^ (uint8_t)(0xA5 + i * 31));
    if (ekArr != NULL && (*env)->GetArrayLength(env, ekArr) == 32) {
        jbyte buf[32];
        (*env)->GetByteArrayRegion(env, ekArr, 0, 32, buf);
        uint8_t ek[32];
        for (int i = 0; i < 32; i++) ek[i] = (uint8_t) buf[i];
        derive_from_ek(ek, 32, out);
    }
    jbyteArray res = (*env)->NewByteArray(env, 32);
    if (res != NULL) (*env)->SetByteArrayRegion(env, res, 0, 32, (jbyte *) out);
    return res;
}

static const uint8_t SEAL_MAGIC[4] = {'M', 'H', 'K', '1'};

static void xor_stream(uint8_t *data, int len, const uint8_t *mc, int mcLen, int encrypt) {
    (void) encrypt;
    uint32_t s[8];
    for (int i = 0; i < 8; i++) {
        s[i] = ((uint32_t) K[i * 4] << 24) | ((uint32_t) K[i * 4 + 1] << 16)
               | ((uint32_t) K[i * 4 + 2] << 8) | (uint32_t) K[i * 4 + 3];
        if (mcLen > 0) {
            uint32_t m = 0x5A5A5A5Au;
            for (int j = 0; j < mcLen; j++) m = (m ^ (uint8_t) mc[j]) * 0x01000193u;
            s[i] ^= m + (uint32_t)(i * 0x9E3779B1u);
        }
    }
    int off = 0;
    while (off < len) {
        for (int r = 0; r < 7; r++)
            for (int i = 0; i < 8; i++) {
                uint32_t t = s[(i + 1) & 7] ^ (s[(i + 3) & 7] + rotl(s[(i + 5) & 7], 7));
                s[i] = rotl((s[i] + t) ^ (s[(i + 2) & 7] >> 3), 11) * 0x9E3779B1u;
            }
        for (int i = 0; i < 8 && off < len; i++) {
            data[off++] ^= (uint8_t)(s[i] >> 24);
            if (off < len) data[off++] ^= (uint8_t)(s[i] >> 16);
            if (off < len) data[off++] ^= (uint8_t)(s[i] >> 8);
            if (off < len) data[off++] ^= (uint8_t) s[i];
        }
    }
}

JNIEXPORT jbyteArray JNICALL
Java_cn_mhook_license_VaultNative_sealNative(JNIEnv *env, jclass clazz, jbyteArray textArr, jbyteArray mcArr) {
    if (textArr == NULL) return NULL;
    jsize n = (*env)->GetArrayLength(env, textArr);
    jsize mn = mcArr != NULL ? (*env)->GetArrayLength(env, mcArr) : 0;
    uint8_t *buf = (uint8_t *) malloc((size_t) n);
    uint8_t *mc = NULL;
    if (buf == NULL) return NULL;
    (*env)->GetByteArrayRegion(env, textArr, 0, n, (jbyte *) buf);
    if (mn > 0) {
        mc = (uint8_t *) malloc((size_t) mn);
        if (mc != NULL) (*env)->GetByteArrayRegion(env, mcArr, 0, mn, (jbyte *) mc);
    }
    xor_stream(buf, (int) n, mc, (int) mn, 1);
    if (mc != NULL) free(mc);
    jbyteArray res = (*env)->NewByteArray(env, n + 4);
    if (res != NULL) {
        (*env)->SetByteArrayRegion(env, res, 0, 4, (jbyte *) SEAL_MAGIC);
        (*env)->SetByteArrayRegion(env, res, 4, n, (jbyte *) buf);
    }
    free(buf);
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_cn_mhook_license_VaultNative_unsealNative(JNIEnv *env, jclass clazz, jbyteArray blobArr, jbyteArray mcArr) {
    if (blobArr == NULL) return NULL;
    jsize n = (*env)->GetArrayLength(env, blobArr);
    if (n <= 0) return NULL;
    uint8_t *blob = (uint8_t *) malloc((size_t) n);
    if (blob == NULL) return NULL;
    (*env)->GetByteArrayRegion(env, blobArr, 0, n, (jbyte *) blob);
    int sealed = (n >= 4 && memcmp(blob, SEAL_MAGIC, 4) == 0);
    jbyteArray res;
    if (!sealed) {
        res = (*env)->NewByteArray(env, n);
        if (res != NULL) (*env)->SetByteArrayRegion(env, res, 0, n, (jbyte *) blob);
        free(blob);
        return res;
    }
    jsize mn = mcArr != NULL ? (*env)->GetArrayLength(env, mcArr) : 0;
    uint8_t *mc = NULL;
    if (mn > 0) {
        mc = (uint8_t *) malloc((size_t) mn);
        if (mc != NULL) (*env)->GetByteArrayRegion(env, mcArr, 0, mn, (jbyte *) mc);
    }
    int len = (int) n - 4;
    xor_stream(blob + 4, len, mc, (int) mn, 0);
    if (mc != NULL) free(mc);
    res = (*env)->NewByteArray(env, len);
    if (res != NULL) (*env)->SetByteArrayRegion(env, res, 0, len, (jbyte *) (blob + 4));
    free(blob);
    return res;
}
