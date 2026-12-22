// The Camera's frame shrinker (see FEED in apps/camera/index.html), 1440x1920 -> 480x640, I420 planes.
// Built into the page as base64 by tools/build-shrink.mjs (Apple's clang has the wasm32 target).
typedef unsigned char u8;
typedef u8 v16 __attribute__((vector_size(16), aligned(1)));
#define AVG __builtin_wasm_avgr_u_i8x16
// luma: average of 2x2 pixels out of every 3x3
static void luma(const u8 *s, int stride, u8 *d, int w, int h) {
  for (int y = 0; y < h; y++, s += 3 * stride) {
    const u8 *a = s, *b = s + stride;
    for (int x = 0; x < w; x += 16, a += 48, b += 48, d += 16) {
      v16 r0 = AVG(*(const v16 *)a, *(const v16 *)b), r1 = AVG(*(const v16 *)(a + 16), *(const v16 *)(b + 16)), r2 = AVG(*(const v16 *)(a + 32), *(const v16 *)(b + 32));
      v16 p = __builtin_shufflevector(r0, r1, 0, 3, 6, 9, 12, 15, 18, 21, 24, 27, 30, 0, 0, 0, 0, 0);
      p = __builtin_shufflevector(p, r2, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 17, 20, 23, 26, 29);
      v16 q = __builtin_shufflevector(r0, r1, 1, 4, 7, 10, 13, 16, 19, 22, 25, 28, 31, 0, 0, 0, 0, 0);
      q = __builtin_shufflevector(q, r2, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 18, 21, 24, 27, 30);
      *(v16 *)d = AVG(p, q);
    }
  }
}
// chroma: every third value
static void chroma(const u8 *s, int stride, u8 *d, int w, int h) {
  for (int y = 0; y < h; y++, s += 3 * stride) for (int x = 0; x < w; x++) *d++ = s[3 * x];
}
// w: output width, a multiple of 16
void shrink(const u8 *y, int sy, const u8 *u, int su, const u8 *v, int sv, u8 *d, int w, int h) {
  luma(y, sy, d, w, h); d += w * h;
  chroma(u, su, d, w >> 1, h >> 1); d += (w >> 1) * (h >> 1);
  chroma(v, sv, d, w >> 1, h >> 1);
}
