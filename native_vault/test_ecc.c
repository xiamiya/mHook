// micro-ecc P-256 验签自测（Android 可执行）。A=期望通过(临时密钥)，B=期望失败(官方公钥验伪造license)
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include "micro-ecc/uECC.h"

/* ---- SHA-256 (与 vault 相同) ---- */
typedef struct { uint32_t h[8]; uint64_t len; uint8_t buf[64]; size_t n; } sc;
static const uint32_t KT[64]={0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2};
#define RR(x,n)(((x)>>(n))|((x)<<(32-(n))))
static uint32_t be(const uint8_t*p){return((uint32_t)p[0]<<24)|((uint32_t)p[1]<<16)|((uint32_t)p[2]<<8)|p[3];}
static void sb(sc*c,const uint8_t*p){uint32_t w[64];for(int i=0;i<16;i++)w[i]=be(p+i*4);for(int i=16;i<64;i++)w[i]=(RR(w[i-2],17)^RR(w[i-2],19)^(w[i-2]>>10))+w[i-7]+(RR(w[i-15],7)^RR(w[i-15],18)^(w[i-15]>>3))+w[i-16];uint32_t a=c->h[0],b=c->h[1],cc=c->h[2],d=c->h[3],e=c->h[4],f=c->h[5],g=c->h[6],h=c->h[7];for(int i=0;i<64;i++){uint32_t t1=h+(RR(e,6)^RR(e,11)^RR(e,25))+((e&f)^(~e&g))+KT[i]+w[i];uint32_t t2=(RR(a,2)^RR(a,13)^RR(a,22))+((a&b)^(a&cc)^(b&cc));h=g;g=f;f=e;e=d+t1;d=cc;cc=b;b=a;a=t1+t2;}c->h[0]+=a;c->h[1]+=b;c->h[2]+=cc;c->h[3]+=d;c->h[4]+=e;c->h[5]+=f;c->h[6]+=g;c->h[7]+=h;}
static void su(sc*c,const uint8_t*p,size_t l){c->len+=l*8;while(l){size_t t=64-c->n;if(t>l)t=l;memcpy(c->buf+c->n,p,t);c->n+=t;p+=t;l-=t;if(c->n==64){sb(c,c->buf);c->n=0;}}}
static void sha256(const uint8_t*d,size_t n,uint8_t o[32]){sc c;c.h[0]=0x6a09e667;c.h[1]=0xbb67ae85;c.h[2]=0x3c6ef372;c.h[3]=0xa54ff53a;c.h[4]=0x510e527f;c.h[5]=0x9b05688c;c.h[6]=0x1f83d9ab;c.h[7]=0x5be0cd19;c.len=0;c.n=0;su(&c,d,n);uint64_t bits=c.len;uint8_t pad=0x80,z=0;su(&c,&pad,1);while(c.n!=56)su(&c,&z,1);uint8_t lb[8];for(int i=0;i<8;i++)lb[i]=(uint8_t)(bits>>(56-i*8));su(&c,lb,8);for(int i=0;i<8;i++){o[i*4]=c.h[i]>>24;o[i*4+1]=c.h[i]>>16;o[i*4+2]=c.h[i]>>8;o[i*4+3]=c.h[i];}}

static int der_to_rs(const uint8_t*der,int len,uint8_t rs[64]){
    if(len<8||der[0]!=0x30)return -1;int i=1;int sl=der[i++];if(sl&0x80){int n=sl&0x7f;i+=n;}
    if(i>=len||der[i]!=0x02)return -1;i++;int rl=der[i++];if(i+rl>len)return -1;const uint8_t*r=der+i;i+=rl;
    if(i>=len||der[i]!=0x02)return -1;i++;int sll=der[i++];if(i+sll>len)return -1;const uint8_t*s=der+i;
    while(rl>1&&r[0]==0){r++;rl--;}while(sll>1&&s[0]==0){s++;sll--;}
    if(rl>32||sll>32)return -1;memset(rs,0,64);memcpy(rs+(32-rl),r,rl);memcpy(rs+32+(32-sll),s,sll);return 0;
}
static int hx(const char*h,uint8_t*o,int cap){int n=0;for(int i=0;h[i]&&h[i+1]&&n<cap;i+=2){char b[3]={h[i],h[i+1],0};o[n++]=(uint8_t)strtol(b,0,16);}return n;}

static const char *PUB1="ed591240e99bb89fefb712f6095fcfc65ca7aa74a98c4fb4337e54660f70e5e90c1fc268c113670e6de2ddcf983ffef764b043328a58d0fb055d285c683a15d2";
static const char *DER1="3045022100cb3b52998318478bed6776522247f6c9a4ed5f89b47225c45aba2eb9df1b02a6022079431c3040fcfc7cc227d4fcba70233e9b2ef47e35e47113444f360631de3f7f";
static const char *PUB2="e1cb3509a4f801589bc8aa701c15e2cf7250e13c095e2aa057d8c17c9e6e1c48d4b0d9e8c41988e4d90224416de68e6a517ec02f03d13142c1ea49009860e9be";
static const char *DER2="3045022100d7e0ec6b74ccabbab0696752d5722ae89e14caa78066be9b104dfaf4f01db3a10220264926e15b36aa2bf22c24ee1cb0a9f53412334407cecb40a4aab64cba293b63";
static const char *PAYHEX="6d633d333544324439394646303645454241333341464139303246314434434535453840393446463236434243444339393534443734464346364136453535313641343b66656174757265733d64657368656c6c3b763d313b656b3d7151374f4a464b76327742455a3552526651644a59546b66646b576375493349374b653853774742364d6b3b6578703d34303730393038383030303030";

int main(void){
    uint8_t pub[64],hash[32],rs[64],der[256];int dl;
    hex_decode_retry: ;
    // A: 临时密钥自洽
    int pn=hx(PUB1,pub,64);
    sha256((const uint8_t*)"mhook-test",10,hash);
    dl=hx(DER1,der,256);
    int da=der_to_rs(der,dl,rs);
    int ra=(pn==64&&da==0)?uECC_verify(pub,hash,32,rs,uECC_secp256r1()):-99;
    // B: 官方公钥 + 伪造 license（签名无效）
    uint8_t m2[512];int m2n=hx(PAYHEX,m2,512);int p2=hx(PUB2,pub,64);
    sha256(m2,m2n,hash);dl=hx(DER2,der,256);int db=der_to_rs(der,dl,rs);
    int rb=(p2==64&&db==0)?uECC_verify(pub,hash,32,rs,uECC_secp256r1()):-99;
    printf("A_interop_expect1 = %d\n", ra);
    printf("B_forged_expect0 = %d\n", rb);
    printf("RESULT=%s\n",(ra==1&&rb==0)?"PASS":"FAIL");
    return (ra==1&&rb==0)?0:1;
}
