#ifndef LI_DUMPER_H
#define LI_DUMPER_H
#include <stdint.h>
#include <stddef.h>
int  li_dump_maps(const char *outdir);
long li_dump_module(const char *module, const char *outdir);
int  li_dump_all_dex(const char *outdir, int *out_count);
int  li_dump_all_dex_ex(const char *outdir, uint32_t min_size, int dedupe, int *out_count);
int  li_dump_memory(const char *file, uint64_t addr, uint64_t len);
int  li_inject_so(const char *path, char *err, size_t errlen);
#endif
