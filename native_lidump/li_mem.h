#ifndef LI_MEM_H
#define LI_MEM_H
#include <stdint.h>
#include <stddef.h>
int li_is_valid_mem(uint64_t addr);
int li_protect_mem(uint64_t addr, uint64_t len, int prot);
int li_dump_to_file(const char *path, uint64_t addr, uint64_t len, int append);
int li_dump_mem_read(uint64_t addr, void *buf, size_t len);
long li_read_mem_raw(uint64_t addr, void *buf, size_t len);
#endif
