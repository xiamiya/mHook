/*
 * li_dumper.c — 进程内内存脱壳/导出 native 实现（cn.mhook.lidump）
 * SCAN dex / Dump So / Maps / Memory / Inject So
 */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <errno.h>
#include <sys/mman.h>
#include "li_mem.h"
#include "li_dumper.h"

#define MAX_PATH_LEN 512

typedef struct {
    uint64_t start, end;
    char perms[8];
    uint64_t offset;
    char path[256];
} li_map_entry;

static int li_read_maps(li_map_entry **out) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return -1;
    size_t cap = 256, n = 0;
    li_map_entry *arr = (li_map_entry *)calloc(cap, sizeof(li_map_entry));
    if (!arr) { fclose(f); return -1; }
    char line[1024];
    while (fgets(line, sizeof(line), f)) {
        unsigned long s = 0, e = 0, off = 0, inode = 0;
        char perms[8] = {0};
        char path[256] = {0};
        int got = sscanf(line, "%lx-%lx %7s %lx %*s %lu %255[^\n]",
                         &s, &e, perms, &off, &inode, path);
        if (got < 5) continue;
        if (n == cap) {
            cap *= 2;
            li_map_entry *na = (li_map_entry *)realloc(arr, cap * sizeof(li_map_entry));
            if (!na) break;
            arr = na;
        }
        arr[n].start = s; arr[n].end = e; arr[n].offset = off;
        snprintf(arr[n].perms, sizeof(arr[n].perms), "%s", perms);
        char *p = path;
        while (*p == ' ' || *p == '\t') p++;
        snprintf(arr[n].path, sizeof(arr[n].path), "%s", p);
        n++;
    }
    fclose(f);
    *out = arr;
    return (int)n;
}

static int li_path_match(const char *path, const char *module) {
    if (!path || !*path || !module || !*module) return 0;
    if (strchr(module, '/')) return strcmp(path, module) == 0;
    const char *base = strrchr(path, '/');
    base = base ? base + 1 : path;
    return strcmp(base, module) == 0;
}

/* ---------------- Dump Maps ---------------- */
int li_dump_maps(const char *outdir) {
    char path[MAX_PATH_LEN];
    snprintf(path, sizeof(path), "%s/maps.txt", outdir);
    int in = open("/proc/self/maps", O_RDONLY);
    if (in < 0) return -1;
    int out = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (out < 0) { close(in); return -2; }
    char buf[8192];
    ssize_t r;
    while ((r = read(in, buf, sizeof(buf))) > 0) {
        ssize_t off = 0;
        while (off < r) {
            ssize_t w = write(out, buf + off, (size_t)(r - off));
            if (w <= 0) { close(in); close(out); return -3; }
            off += w;
        }
    }
    close(in); close(out);
    return 0;
}

/* ---------------- Dump So：按 path 聚合区间，空洞补 0 ---------------- */
long li_dump_module(const char *module, const char *outdir) {
    if (!module || !*module) return -1;
    li_map_entry *maps = NULL;
    int n = li_read_maps(&maps);
    if (n <= 0) return -1;
    uint64_t lo = ~0ULL, hi = 0;
    for (int i = 0; i < n; i++) {
        if (!li_path_match(maps[i].path, module)) continue;
        if (maps[i].start < lo) lo = maps[i].start;
        if (maps[i].end > hi) hi = maps[i].end;
    }
    if (lo == ~0ULL || hi <= lo) { free(maps); return -2; }
    if (hi - lo > (256UL << 20)) { free(maps); return -3; }

    char out[MAX_PATH_LEN];
    const char *base = strrchr(module, '/');
    if (!base) base = strrchr(maps[0].path, '/');
    snprintf(out, sizeof(out), "%s/%s", outdir, base ? base + 1 : module);
    int fd = open(out, O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (fd < 0) { free(maps); return -5; }

    unsigned char *buf = (unsigned char *)malloc(0x10000);
    unsigned char zeros[4096];
    memset(zeros, 0, sizeof(zeros));
    if (!buf) { close(fd); free(maps); return -ENOMEM; }

    uint64_t cursor = lo;
    for (int i = 0; i < n; i++) {
        if (!li_path_match(maps[i].path, module)) continue;
        uint64_t s = maps[i].start > lo ? maps[i].start : lo;
        uint64_t e = maps[i].end < hi ? maps[i].end : hi;
        if (e <= s) continue;
        if (s < cursor) s = cursor;
        /* 空洞补 0，保持 ELF 文件偏移 */
        uint64_t gap = s - cursor;
        while (gap > 0) {
            size_t c = gap > sizeof(zeros) ? sizeof(zeros) : (size_t)gap;
            if (write(fd, zeros, c) != (ssize_t)c) { close(fd); free(buf); free(maps); return -6; }
            gap -= c; cursor += c;
        }
        uint64_t done = 0;
        while (done < (e - s)) {
            size_t chunk = (size_t)((e - s - done) > 0x10000 ? 0x10000 : (e - s - done));
            long got = li_read_mem_raw(s + done, buf, chunk);
            if (got <= 0) {
                /* 读失败填 0 保持偏移 */
                memset(buf, 0, chunk);
                got = (long)chunk;
            }
            ssize_t w = write(fd, buf, (size_t)got);
            if (w != got) { close(fd); free(buf); free(maps); return -7; }
            done += (uint64_t)got;
        }
        cursor = e;
    }
    if (cursor < hi) {
        uint64_t gap = hi - cursor;
        while (gap > 0) {
            size_t c = gap > sizeof(zeros) ? sizeof(zeros) : (size_t)gap;
            if (write(fd, zeros, c) != (ssize_t)c) break;
            gap -= c; cursor += c;
        }
    }
    close(fd);
    free(buf);
    free(maps);
    return (long)(hi - lo);
}

/* ---------------- Dump Dex：内存魔法扫描 ---------------- */
static int li_is_dex_magic(const unsigned char *p) {
    return p[0] == 'd' && p[1] == 'e' && p[2] == 'x' && p[3] == '\n' &&
           p[4] == '0' && p[5] >= '3' && p[6] >= '0' && p[7] == 0;
}

static uint32_t rd32(const unsigned char *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static uint32_t li_hash(const unsigned char *p, size_t n) {
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < n; i++) { h ^= p[i]; h *= 16777619u; }
    return h;
}

static int li_ends_with(const char *s, const char *suf) {
    size_t a = strlen(s), b = strlen(suf);
    return a >= b && strcmp(s + a - b, suf) == 0;
}

/*
 * 扫描范围：
 * 1) 匿名映射（空 path、[anon:*]、[heap]）——加固壳/InMemoryDexClassLoader 解密后的 dex 都在这里；
 * 2) memfd / ashmem / /dev/zero；
 * 3) 应用数据目录下的 apk/jar/dex/vdex/odex/zip 文件映射（未加固应用直接 mmap base.apk 里的 dex）。
 * 跳过系统库/apex/odex 等文件映射与控制栈区域，避免把扫描面放大到数 GB。
 */
static int li_scan_path_ok(const char *path) {
    if (!path || !path[0]) return 1;
    if (path[0] == '[') {
        if (strstr(path, "stack") || strstr(path, "vvar") || strstr(path, "vdso")
            || strstr(path, "vsyscall") || strstr(path, "guard")) return 0;
        return 1;
    }
    if (strncmp(path, "/memfd:", 7) == 0 || strstr(path, "/ashmem")
        || strstr(path, "/dev/ashmem") || strstr(path, "/dev/zero")) return 1;
    if (strstr(path, "/data/app/") || strstr(path, "/data/user/")
        || strstr(path, "/data/data/")) {
        if (li_ends_with(path, ".apk") || li_ends_with(path, ".jar")
            || li_ends_with(path, ".dex") || li_ends_with(path, ".vdex")
            || li_ends_with(path, ".odex") || li_ends_with(path, ".zip")) return 1;
    }
    return 0;
}

int li_dump_all_dex_ex(const char *outdir, uint32_t min_size, int dedupe, int *out_count) {
    li_map_entry *maps = NULL;
    int n = li_read_maps(&maps);
    if (n <= 0 || !outdir) { if (maps) free(maps); return -1; }
    uint32_t seen[4096];
    int seen_n = 0;
    int count = 0;
    const size_t CHUNK = 4u << 20;
    unsigned char *buf = (unsigned char *)malloc(CHUNK + 16);
    if (!buf) { free(maps); return -1; }
    for (int mi = 0; mi < n && count < 2048; mi++) {
        if (maps[mi].perms[0] != 'r') continue;
        if (!li_scan_path_ok(maps[mi].path)) continue;
        uint64_t sz = maps[mi].end - maps[mi].start;
        /* 壳常把多个 dex 解密进同一块大匿名区（实测 92.5MB 装 12 个 dex），上限放到 512MB；
         * 超大保留区（如 1GB dalvik 主空间）直接跳过。 */
        if (sz > (512UL << 20) || sz < 0x90) continue;
        uint64_t base = maps[mi].start;
        uint64_t pos = 0;
        while (pos + 0x90 < sz && count < 2048) {
            size_t want = (size_t)((sz - pos) > CHUNK ? CHUNK : (sz - pos));
            /* 必须走 process_vm_readv 读，不能直接解引用映射地址：大保留区内部可能有
             * PROT_NONE/已解除映射的页（实测直接 memchr 触发 SIGSEGV_ACCERR 杀目标进程）。 */
            long got = li_read_mem_raw(base + pos, buf, want);
            if (got <= 0) {
                pos = (pos + 4096) & ~(uint64_t)4095;
                if (pos <= (uint64_t)(-1) && pos >= sz) break;
                continue;
            }
            size_t g = (size_t)got;
            int jumped = 0;
            size_t i = 0;
            while (i + 8 <= g) {
                unsigned char *hit = (unsigned char *)memchr(buf + i, 'd', g - i);
                if (!hit) break;
                size_t j = (size_t)(hit - buf);
                if (j + 8 > g) break;
                uint64_t abs = pos + j;
                if (abs + 0x90 > sz) break;
                if (li_is_dex_magic(buf + j)) {
                    unsigned char hdr[0x70];
                    if (li_read_mem_raw(base + abs, hdr, sizeof(hdr)) == (long)sizeof(hdr)) {
                        uint32_t header_size = rd32(hdr + 0x24);
                        uint32_t file_size   = rd32(hdr + 0x20);
                        uint32_t endian      = rd32(hdr + 0x28);
                        uint32_t map_off     = rd32(hdr + 0x34);
                        if (header_size == 0x70 && endian == 0x12345678
                            && file_size >= min_size && file_size <= (32u << 20)
                            && map_off != 0 && map_off < file_size
                            && abs + file_size <= sz) {
                            uint32_t h = li_hash(hdr, 64);
                            int dup = 0;
                            if (dedupe) {
                                for (int k = 0; k < seen_n; k++) if (seen[k] == h) { dup = 1; break; }
                            }
                            if (dup) {
                                pos = abs + file_size;   /* 重复 dex：整块跳过 */
                                jumped = 1;
                                break;
                            }
                            char out[MAX_PATH_LEN];
                            snprintf(out, sizeof(out), "%s/dex_%03d_%08x.dex", outdir, count, h);
                            if (li_dump_to_file(out, base + abs, file_size, 0) == 0) {
                                count++;
                                if (dedupe && seen_n < 4096) seen[seen_n++] = h;
                                pos = abs + file_size;   /* 跳过已 dump 的 dex 本体 */
                                jumped = 1;
                                break;
                            }
                        }
                    }
                }
                i = j + 1;
            }
            if (jumped) continue;
            if (g == want) {
                pos += (g > 8) ? (g - 7) : g;   /* 留 7 字节重叠，防 magic 跨块 */
            } else {
                /* 中途遇到不可读页：跳到下一页边界继续 */
                pos = ((pos + g) + 4095) & ~(uint64_t)4095;
            }
        }
    }
    free(buf);
    free(maps);
    if (out_count) *out_count = count;
    return count;
}

int li_dump_all_dex(const char *outdir, int *out_count) {
    return li_dump_all_dex_ex(outdir, 0x70, 1, out_count);
}

/* ---------------- Dump Memory ---------------- */
int li_dump_memory(const char *file, uint64_t addr, uint64_t len) {
    if (!file || !len || len > (256UL << 20)) return -1;
    if (!li_is_valid_mem(addr)) return -2;
    /* 自读走 process_vm_readv，通常无需改页权限；仅对只读页等异常时可调用方自行保护 */
    return li_dump_to_file(file, addr, len, 0);
}

/* ---------------- Inject So ---------------- */
int li_inject_so(const char *path, char *err, size_t errlen) {
    if (!path || !*path) { snprintf(err, errlen, "empty path"); return -1; }
    dlerror();
    void *h = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!h) {
        const char *e = dlerror();
        snprintf(err, errlen, "%s", e ? e : "dlopen failed");
        return -1;
    }
    return 0;
}

/* ================= JNI 桥（cn.mhook.lidump） ================= */

JNIEXPORT jint JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpMaps(JNIEnv *e, jclass c, jstring dir) {
    (void)c;
    const char *d = (*e)->GetStringUTFChars(e, dir, NULL);
    if (!d) return -1;
    int r = li_dump_maps(d);
    (*e)->ReleaseStringUTFChars(e, dir, d);
    return r;
}

JNIEXPORT jlong JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpModule(JNIEnv *e, jclass c, jstring mod, jstring dir) {
    (void)c;
    const char *m = (*e)->GetStringUTFChars(e, mod, NULL);
    const char *d = (*e)->GetStringUTFChars(e, dir, NULL);
    long r = -1;
    if (m && d) r = li_dump_module(m, d);
    if (m) (*e)->ReleaseStringUTFChars(e, mod, m);
    if (d) (*e)->ReleaseStringUTFChars(e, dir, d);
    return (jlong)r;
}

JNIEXPORT jint JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpAllDex(JNIEnv *e, jclass c, jstring dir, jint minSize, jint dedupe) {
    (void)c;
    const char *d = (*e)->GetStringUTFChars(e, dir, NULL);
    if (!d) return 0;
    int cnt = 0;
    li_dump_all_dex_ex(d, (uint32_t)(minSize > 0 ? minSize : 0x70), dedupe != 0, &cnt);
    (*e)->ReleaseStringUTFChars(e, dir, d);
    return cnt;
}

JNIEXPORT jint JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpMemory(JNIEnv *e, jclass c, jstring file, jlong addr, jlong len) {
    (void)c;
    const char *f = (*e)->GetStringUTFChars(e, file, NULL);
    if (!f) return -1;
    int r = li_dump_memory(f, (uint64_t)addr, (uint64_t)len);
    (*e)->ReleaseStringUTFChars(e, file, f);
    return r;
}

JNIEXPORT jstring JNICALL
Java_cn_mhook_lidump_NativeDumper_injectSo(JNIEnv *e, jclass c, jstring path) {
    (void)c;
    const char *p = (*e)->GetStringUTFChars(e, path, NULL);
    if (!p) return (*e)->NewStringUTF(e, "empty path");
    char err[256] = {0};
    int r = li_inject_so(p, err, sizeof(err));
    (*e)->ReleaseStringUTFChars(e, path, p);
    if (r == 0) return NULL;
    if (!err[0]) snprintf(err, sizeof(err), "dlopen failed (rc=%d)", r);
    return (*e)->NewStringUTF(e, err);
}

JNIEXPORT jstring JNICALL
Java_cn_mhook_lidump_NativeDumper_listModules(JNIEnv *e, jclass c, jstring sep, jstring filter) {
    (void)c;
    const char *sfx = (*e)->GetStringUTFChars(e, sep, NULL);
    const char *flt = (*e)->GetStringUTFChars(e, filter, NULL);
    if (!sfx) sfx = "\n";
    if (!flt) flt = "";
    li_map_entry *maps = NULL;
    int n = li_read_maps(&maps);
    if (n <= 0) {
        if (maps) free(maps);
        (*e)->ReleaseStringUTFChars(e, sep, sfx);
        (*e)->ReleaseStringUTFChars(e, filter, flt);
        return (*e)->NewStringUTF(e, "");
    }
    char *seen[512]; int seen_n = 0;
    for (int i = 0; i < n && seen_n < 512; i++) {
        const char *p = maps[i].path;
        if (!p[0] || p[0] != '/') continue;
        size_t L = strlen(p);
        if (L < 4 || strcmp(p + L - 3, ".so") != 0) continue;
        if (flt[0] && !strstr(p, flt)) continue;
        int dup = 0;
        for (int k = 0; k < seen_n; k++) if (!strcmp(seen[k], p)) { dup = 1; break; }
        if (dup) continue;
        seen[seen_n] = strdup(p);
        if (seen[seen_n]) seen_n++;
    }
    free(maps);
    size_t total = 1;
    for (int k = 0; k < seen_n; k++) total += strlen(seen[k]) + strlen(sfx);
    char *buf = (char *)calloc(total + 1, 1);
    jstring out = NULL;
    if (buf) {
        for (int k = 0; k < seen_n; k++) {
            strcat(buf, seen[k]);
            if (k + 1 < seen_n) strcat(buf, sfx);
        }
        out = (*e)->NewStringUTF(e, buf);
        free(buf);
    }
    for (int k = 0; k < seen_n; k++) free(seen[k]);
    (*e)->ReleaseStringUTFChars(e, sep, sfx);
    (*e)->ReleaseStringUTFChars(e, filter, flt);
    return out;
}

JNIEXPORT jint JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpAllMemory(JNIEnv *e, jclass c, jstring dir, jint minSize) {
    (void)c;
    const char *d = (*e)->GetStringUTFChars(e, dir, NULL);
    if (!d) return 0;
    li_map_entry *maps = NULL;
    int n = li_read_maps(&maps);
    if (n <= 0) { if (maps) free(maps); (*e)->ReleaseStringUTFChars(e, dir, d); return 0; }
    int cnt = 0;
    uint64_t total = 0;
    const uint64_t total_cap = 512UL << 20;
    for (int i = 0; i < n; i++) {
        if (maps[i].perms[0] != 'r') continue;
        if (!strstr(maps[i].perms, "w")) continue;
        uint64_t sz = maps[i].end - maps[i].start;
        if ((int)sz < (minSize > 0 ? minSize : 4096)) continue;
        if (sz > (128UL << 20)) continue;
        if (total + sz > total_cap) break;
        if (!li_is_valid_mem(maps[i].start)) continue;
        char out[600];
        snprintf(out, sizeof(out), "%s/mem_%04d_%012llx_%llu.bin", d, cnt,
                 (unsigned long long)maps[i].start, (unsigned long long)sz);
        if (li_dump_to_file(out, maps[i].start, sz, 0) == 0) { cnt++; total += sz; }
    }
    free(maps);
    (*e)->ReleaseStringUTFChars(e, dir, d);
    return cnt;
}

JNIEXPORT jlong JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpRange(JNIEnv *e, jclass c, jstring file, jlong start, jlong end) {
    (void)c;
    if (end <= start) return -1;
    const char *f = (*e)->GetStringUTFChars(e, file, NULL);
    if (!f) return -1;
    int r = li_dump_to_file(f, (uint64_t)start, (uint64_t)(end - start), 0);
    (*e)->ReleaseStringUTFChars(e, file, f);
    return r == 0 ? (jlong)(end - start) : -2;
}

JNIEXPORT jint JNICALL
Java_cn_mhook_lidump_NativeDumper_dumpDexAt(JNIEnv *e, jclass c, jlong addr, jstring outdir) {
    (void)c;
    const char *d = (*e)->GetStringUTFChars(e, outdir, NULL);
    if (!d) return -1;
    int ret = -1;
    uint64_t a = (uint64_t)addr;
    uint64_t cand[4]; int nc = 0;
    cand[nc++] = a;
    uint64_t p0 = 0;
    if (li_is_valid_mem(a) && li_dump_mem_read(a, &p0, 8) == 0 && p0 > 0x1000) cand[nc++] = p0;
    for (int i = 0; i < nc; i++) {
        unsigned char hdr[0x70];
        if (!li_is_valid_mem(cand[i])) continue;
        if (li_dump_mem_read(cand[i], hdr, sizeof(hdr)) != 0) continue;
        if (memcmp(hdr, "dex\n", 4) != 0) continue;
        uint32_t file_size = rd32(hdr + 0x20);
        if (file_size < 0x70 || file_size > (256u << 20)) continue;
        char out[600];
        snprintf(out, sizeof(out), "%s/dex_%012llx.dex", d, (unsigned long long)cand[i]);
        if (li_dump_to_file(out, cand[i], file_size, 0) == 0) { ret = 0; break; }
    }
    (*e)->ReleaseStringUTFChars(e, outdir, d);
    return ret;
}

/* ART dex_caches_ 探测：release libart 符号被 strip，直接返回 null（不编造偏移） */
JNIEXPORT jlongArray JNICALL
Java_cn_mhook_lidump_NativeDumper_dexCacheAddrs(JNIEnv *e, jclass c) {
    (void)e; (void)c;
    return NULL;
}
