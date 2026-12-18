/*
 * jni_zcore.c — สะพาน JNI บาง ๆ ระหว่าง Kotlin กับคอร์ Zig (zcore.zig)
 *
 * ไม่มีตรรกะใด ๆ ที่นี่: แปลง jarray -> pointer แล้วเรียกฟังก์ชัน Zig โดยตรง
 * บัฟเฟอร์ทั้งหมดถูกจัดสรรฝั่ง Kotlin (ByteArray/IntArray/FloatArray/DoubleArray)
 * จึงไม่มีการเรียก malloc/free หรือ libc เลย -> คอมไพล์แบบ -nostdlib ได้
 */
#include <jni.h>
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>

extern void zGray(const uint32_t *argb, uint8_t *gray, size_t n);
extern void zAdaptive(const uint8_t *gray, size_t w, size_t h, size_t win, double k,
                      double minContrast, bool wantD, bool wantL, uint8_t *dark,
                      uint8_t *light, double *col);
extern void zColorMask(const uint32_t *argb, uint8_t *mask, size_t n, int32_t cr,
                       int32_t cg, int32_t cb, int32_t t2);
extern size_t zCcl(const uint8_t *mask, size_t w, size_t h, int32_t *labels,
                   int32_t *stats, int32_t *parent, int32_t *ids, size_t cap);
extern void zDilate(const uint8_t *m, size_t w, size_t h, size_t r, uint8_t *out,
                    int32_t *run);
extern void zInpaint(const uint32_t *argb, uint32_t *out, uint8_t *changed,
                     const uint8_t *gray0, size_t w, size_t h, bool passX, bool passY,
                     int32_t darkT, int32_t maxGap, uint32_t *src, uint8_t *gray2,
                     uint8_t *occ);
extern void zFillMasked(uint32_t *argb, size_t w, size_t h, const uint8_t *m,
                        float *acc, float *wt);

#define ENV (*env)

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_gray(JNIEnv *env, jobject thiz, jintArray argb,
                                          jbyteArray gray) {
    (void)thiz;
    const jsize n = ENV->GetArrayLength(env, argb);
    jint *a = ENV->GetIntArrayElements(env, argb, NULL);
    jbyte *g = ENV->GetByteArrayElements(env, gray, NULL);
    if (a != NULL && g != NULL) zGray((const uint32_t *)a, (uint8_t *)g, (size_t)n);
    if (a != NULL) ENV->ReleaseIntArrayElements(env, argb, a, JNI_ABORT);
    if (g != NULL) ENV->ReleaseByteArrayElements(env, gray, g, 0);
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_adaptive(JNIEnv *env, jobject thiz, jbyteArray gray,
                                              jint w, jint h, jint win, jdouble k,
                                              jint minContrast, jboolean wantD,
                                              jboolean wantL, jbyteArray dark,
                                              jbyteArray light, jdoubleArray col) {
    (void)thiz;
    jbyte *g = ENV->GetByteArrayElements(env, gray, NULL);
    jbyte *d = dark != NULL ? ENV->GetByteArrayElements(env, dark, NULL) : NULL;
    jbyte *l = light != NULL ? ENV->GetByteArrayElements(env, light, NULL) : NULL;
    jdouble *c = ENV->GetDoubleArrayElements(env, col, NULL);
    if (g != NULL && c != NULL)
        zAdaptive((const uint8_t *)g, (size_t)w, (size_t)h, (size_t)win, (double)k,
                  (double)minContrast, wantD != 0, wantL != 0, (uint8_t *)d,
                  (uint8_t *)l, (double *)c);
    if (g != NULL) ENV->ReleaseByteArrayElements(env, gray, g, JNI_ABORT);
    if (d != NULL) ENV->ReleaseByteArrayElements(env, dark, d, 0);
    if (l != NULL) ENV->ReleaseByteArrayElements(env, light, l, 0);
    if (c != NULL) ENV->ReleaseDoubleArrayElements(env, col, c, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_colorMask(JNIEnv *env, jobject thiz, jintArray argb,
                                               jbyteArray mask, jint cr, jint cg, jint cb,
                                               jint t2) {
    (void)thiz;
    const jsize n = ENV->GetArrayLength(env, argb);
    jint *a = ENV->GetIntArrayElements(env, argb, NULL);
    jbyte *m = ENV->GetByteArrayElements(env, mask, NULL);
    if (a != NULL && m != NULL)
        zColorMask((const uint32_t *)a, (uint8_t *)m, (size_t)n, (int32_t)cr, (int32_t)cg,
                   (int32_t)cb, (int32_t)t2);
    if (a != NULL) ENV->ReleaseIntArrayElements(env, argb, a, JNI_ABORT);
    if (m != NULL) ENV->ReleaseByteArrayElements(env, mask, m, 0);
}

JNIEXPORT jint JNICALL
Java_com_sunmind_mangaoverlay_Native_ccl(JNIEnv *env, jobject thiz, jbyteArray mask, jint w,
                                         jint h, jintArray labels, jintArray stats,
                                         jintArray parent, jintArray ids, jint cap) {
    (void)thiz;
    jbyte *m = ENV->GetByteArrayElements(env, mask, NULL);
    jint *lb = ENV->GetIntArrayElements(env, labels, NULL);
    jint *st = ENV->GetIntArrayElements(env, stats, NULL);
    jint *pa = ENV->GetIntArrayElements(env, parent, NULL);
    jint *id = ENV->GetIntArrayElements(env, ids, NULL);
    jint cnt = 0;
    if (m != NULL && lb != NULL && st != NULL && pa != NULL && id != NULL)
        cnt = (jint)zCcl((const uint8_t *)m, (size_t)w, (size_t)h, (int32_t *)lb,
                         (int32_t *)st, (int32_t *)pa, (int32_t *)id, (size_t)cap);
    if (m != NULL) ENV->ReleaseByteArrayElements(env, mask, m, JNI_ABORT);
    if (lb != NULL) ENV->ReleaseIntArrayElements(env, labels, lb, 0);
    if (st != NULL) ENV->ReleaseIntArrayElements(env, stats, st, 0);
    if (pa != NULL) ENV->ReleaseIntArrayElements(env, parent, pa, JNI_ABORT);
    if (id != NULL) ENV->ReleaseIntArrayElements(env, ids, id, JNI_ABORT);
    return cnt;
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_dilate(JNIEnv *env, jobject thiz, jbyteArray m, jint w,
                                            jint h, jint r, jbyteArray out,
                                            jintArray run) {
    (void)thiz;
    jbyte *mm = ENV->GetByteArrayElements(env, m, NULL);
    jbyte *oo = ENV->GetByteArrayElements(env, out, NULL);
    jint *rr = ENV->GetIntArrayElements(env, run, NULL);
    if (mm != NULL && oo != NULL && rr != NULL)
        zDilate((const uint8_t *)mm, (size_t)w, (size_t)h, (size_t)r, (uint8_t *)oo,
                (int32_t *)rr);
    if (mm != NULL) ENV->ReleaseByteArrayElements(env, m, mm, JNI_ABORT);
    if (oo != NULL) ENV->ReleaseByteArrayElements(env, out, oo, 0);
    if (rr != NULL) ENV->ReleaseIntArrayElements(env, run, rr, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_inpaint(JNIEnv *env, jobject thiz, jintArray argb,
                                             jintArray out, jbyteArray changed,
                                             jbyteArray gray0, jint w, jint h,
                                             jboolean passX, jboolean passY, jint darkT,
                                             jint maxGap, jintArray src, jbyteArray gray2,
                                             jbyteArray occ) {
    (void)thiz;
    jint *a = ENV->GetIntArrayElements(env, argb, NULL);
    jint *o = ENV->GetIntArrayElements(env, out, NULL);
    jbyte *ch = ENV->GetByteArrayElements(env, changed, NULL);
    jbyte *g0 = gray0 != NULL ? ENV->GetByteArrayElements(env, gray0, NULL) : NULL;
    jint *sr = ENV->GetIntArrayElements(env, src, NULL);
    jbyte *g2 = ENV->GetByteArrayElements(env, gray2, NULL);
    jbyte *oc = ENV->GetByteArrayElements(env, occ, NULL);
    if (a != NULL && o != NULL && ch != NULL && sr != NULL && g2 != NULL && oc != NULL)
        zInpaint((const uint32_t *)a, (uint32_t *)o, (uint8_t *)ch, (const uint8_t *)g0,
                 (size_t)w, (size_t)h, passX != 0, passY != 0, (int32_t)darkT,
                 (int32_t)maxGap, (uint32_t *)sr, (uint8_t *)g2, (uint8_t *)oc);
    if (a != NULL) ENV->ReleaseIntArrayElements(env, argb, a, JNI_ABORT);
    if (o != NULL) ENV->ReleaseIntArrayElements(env, out, o, 0);
    if (ch != NULL) ENV->ReleaseByteArrayElements(env, changed, ch, 0);
    if (g0 != NULL) ENV->ReleaseByteArrayElements(env, gray0, g0, JNI_ABORT);
    if (sr != NULL) ENV->ReleaseIntArrayElements(env, src, sr, JNI_ABORT);
    if (g2 != NULL) ENV->ReleaseByteArrayElements(env, gray2, g2, JNI_ABORT);
    if (oc != NULL) ENV->ReleaseByteArrayElements(env, occ, oc, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_fillMasked(JNIEnv *env, jobject thiz, jintArray argb,
                                                jint w, jint h, jbyteArray m, jfloatArray acc,
                                                jfloatArray wt) {
    (void)thiz;
    jint *a = ENV->GetIntArrayElements(env, argb, NULL);
    jbyte *mm = ENV->GetByteArrayElements(env, m, NULL);
    jfloat *ac = ENV->GetFloatArrayElements(env, acc, NULL);
    jfloat *wtt = ENV->GetFloatArrayElements(env, wt, NULL);
    if (a != NULL && mm != NULL && ac != NULL && wtt != NULL)
        zFillMasked((uint32_t *)a, (size_t)w, (size_t)h, (const uint8_t *)mm,
                    (float *)ac, (float *)wtt);
    if (a != NULL) ENV->ReleaseIntArrayElements(env, argb, a, 0);
    if (mm != NULL) ENV->ReleaseByteArrayElements(env, m, mm, JNI_ABORT);
    if (ac != NULL) ENV->ReleaseFloatArrayElements(env, acc, ac, JNI_ABORT);
    if (wtt != NULL) ENV->ReleaseFloatArrayElements(env, wt, wtt, JNI_ABORT);
}

extern void zErode(const uint8_t *m, size_t w, size_t h, size_t r, uint8_t *out, int32_t *run);
extern void zColorAdaptive(const uint32_t *argb, size_t w, size_t h, size_t win, int32_t minDist,
                           int32_t minLuma, uint8_t *dark, uint8_t *light, int32_t *col,
                           uint8_t *merged);
extern void zFillHarmonic(uint32_t *argb, size_t w, size_t h, const uint8_t *m, float *acc,
                          float *acc2, size_t iters, uint8_t *dil, int32_t *run);
extern size_t zTrackStep(const uint8_t *prev, const uint8_t *cur, size_t w, size_t h,
                         const int32_t *cx, const int32_t *cy, size_t nPts, int32_t patchR,
                         int32_t search, int32_t *outDx, int32_t *outDy);
extern double zFrameDiff(const uint8_t *a, const uint8_t *b, size_t n);
extern void zGrayDown(const uint8_t *src, size_t rowStride, size_t pixStride, size_t w, size_t h,
                      size_t q, uint8_t *out, size_t sw, size_t sh);

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_erode(JNIEnv *env, jobject thiz, jbyteArray m, jint w,
                                           jint h, jint r, jbyteArray out, jintArray run) {
    (void)thiz;
    jbyte *mm = ENV->GetByteArrayElements(env, m, NULL);
    jbyte *oo = ENV->GetByteArrayElements(env, out, NULL);
    jint *rr = ENV->GetIntArrayElements(env, run, NULL);
    if (mm != NULL && oo != NULL && rr != NULL)
        zErode((const uint8_t *)mm, (size_t)w, (size_t)h, (size_t)r, (uint8_t *)oo, (int32_t *)rr);
    if (mm != NULL) ENV->ReleaseByteArrayElements(env, m, mm, JNI_ABORT);
    if (oo != NULL) ENV->ReleaseByteArrayElements(env, out, oo, 0);
    if (rr != NULL) ENV->ReleaseIntArrayElements(env, run, rr, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_colorAdaptive(JNIEnv *env, jobject thiz, jintArray argb,
                                                   jint w, jint h, jint win, jint minDist,
                                                   jint minLuma, jbyteArray dark, jbyteArray light,
                                                   jintArray col, jbyteArray both) {
    (void)thiz;
    jint *a = ENV->GetIntArrayElements(env, argb, NULL);
    jbyte *d = dark != NULL ? ENV->GetByteArrayElements(env, dark, NULL) : NULL;
    jbyte *l = light != NULL ? ENV->GetByteArrayElements(env, light, NULL) : NULL;
    jint *c = ENV->GetIntArrayElements(env, col, NULL);
    jbyte *bo = both != NULL ? ENV->GetByteArrayElements(env, both, NULL) : NULL;
    if (a != NULL && c != NULL)
        zColorAdaptive((const uint32_t *)a, (size_t)w, (size_t)h, (size_t)win, (int32_t)minDist,
                       (int32_t)minLuma, (uint8_t *)d, (uint8_t *)l, (int32_t *)c, (uint8_t *)bo);
    if (a != NULL) ENV->ReleaseIntArrayElements(env, argb, a, JNI_ABORT);
    if (d != NULL) ENV->ReleaseByteArrayElements(env, dark, d, 0);
    if (l != NULL) ENV->ReleaseByteArrayElements(env, light, l, 0);
    if (c != NULL) ENV->ReleaseIntArrayElements(env, col, c, JNI_ABORT);
    if (bo != NULL) ENV->ReleaseByteArrayElements(env, both, bo, 0);
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_fillHarmonic(JNIEnv *env, jobject thiz, jintArray argb,
                                                  jint w, jint h, jbyteArray m, jfloatArray acc,
                                                  jfloatArray acc2, jint iters, jbyteArray dil,
                                                  jintArray run) {
    (void)thiz;
    jint *a = ENV->GetIntArrayElements(env, argb, NULL);
    jbyte *mm = ENV->GetByteArrayElements(env, m, NULL);
    jfloat *ac = ENV->GetFloatArrayElements(env, acc, NULL);
    jfloat *ac2 = ENV->GetFloatArrayElements(env, acc2, NULL);
    jbyte *dl = ENV->GetByteArrayElements(env, dil, NULL);
    jint *rr = ENV->GetIntArrayElements(env, run, NULL);
    if (a != NULL && mm != NULL && ac != NULL && ac2 != NULL && dl != NULL && rr != NULL)
        zFillHarmonic((uint32_t *)a, (size_t)w, (size_t)h, (const uint8_t *)mm, (float *)ac,
                      (float *)ac2, (size_t)iters, (uint8_t *)dl, (int32_t *)rr);
    if (a != NULL) ENV->ReleaseIntArrayElements(env, argb, a, 0);
    if (mm != NULL) ENV->ReleaseByteArrayElements(env, m, mm, JNI_ABORT);
    if (ac != NULL) ENV->ReleaseFloatArrayElements(env, acc, ac, JNI_ABORT);
    if (ac2 != NULL) ENV->ReleaseFloatArrayElements(env, acc2, ac2, JNI_ABORT);
    if (dl != NULL) ENV->ReleaseByteArrayElements(env, dil, dl, JNI_ABORT);
    if (rr != NULL) ENV->ReleaseIntArrayElements(env, run, rr, JNI_ABORT);
}

JNIEXPORT jint JNICALL
Java_com_sunmind_mangaoverlay_Native_trackStep(JNIEnv *env, jobject thiz, jbyteArray prev,
                                               jbyteArray cur, jint w, jint h, jintArray cx,
                                               jintArray cy, jint nPts, jint patchR, jint search,
                                               jintArray outDx, jintArray outDy) {
    (void)thiz;
    jbyte *p = ENV->GetByteArrayElements(env, prev, NULL);
    jbyte *cu = ENV->GetByteArrayElements(env, cur, NULL);
    jint *x = ENV->GetIntArrayElements(env, cx, NULL);
    jint *y = ENV->GetIntArrayElements(env, cy, NULL);
    jint *odx = ENV->GetIntArrayElements(env, outDx, NULL);
    jint *ody = ENV->GetIntArrayElements(env, outDy, NULL);
    jint cnt = 0;
    if (p != NULL && cu != NULL && x != NULL && y != NULL && odx != NULL && ody != NULL)
        cnt = (jint)zTrackStep((const uint8_t *)p, (const uint8_t *)cu, (size_t)w, (size_t)h,
                               (const int32_t *)x, (const int32_t *)y, (size_t)nPts,
                               (int32_t)patchR, (int32_t)search, (int32_t *)odx, (int32_t *)ody);
    if (p != NULL) ENV->ReleaseByteArrayElements(env, prev, p, JNI_ABORT);
    if (cu != NULL) ENV->ReleaseByteArrayElements(env, cur, cu, JNI_ABORT);
    if (x != NULL) ENV->ReleaseIntArrayElements(env, cx, x, JNI_ABORT);
    if (y != NULL) ENV->ReleaseIntArrayElements(env, cy, y, JNI_ABORT);
    if (odx != NULL) ENV->ReleaseIntArrayElements(env, outDx, odx, 0);
    if (ody != NULL) ENV->ReleaseIntArrayElements(env, outDy, ody, 0);
    return cnt;
}

JNIEXPORT jdouble JNICALL
Java_com_sunmind_mangaoverlay_Native_frameDiff(JNIEnv *env, jobject thiz, jbyteArray a,
                                               jbyteArray b) {
    (void)thiz;
    const jsize n = ENV->GetArrayLength(env, a);
    jbyte *aa = ENV->GetByteArrayElements(env, a, NULL);
    jbyte *bb = ENV->GetByteArrayElements(env, b, NULL);
    double d = 0;
    if (aa != NULL && bb != NULL && n > 0)
        d = zFrameDiff((const uint8_t *)aa, (const uint8_t *)bb, (size_t)n);
    if (aa != NULL) ENV->ReleaseByteArrayElements(env, a, aa, JNI_ABORT);
    if (bb != NULL) ENV->ReleaseByteArrayElements(env, b, bb, JNI_ABORT);
    return d;
}

JNIEXPORT void JNICALL
Java_com_sunmind_mangaoverlay_Native_grayDown(JNIEnv *env, jobject thiz, jobject buffer,
                                              jint rowStride, jint pixStride, jint w, jint h,
                                              jint q, jbyteArray out, jint sw, jint sh) {
    (void)thiz;
    void *src = ENV->GetDirectBufferAddress(env, buffer);
    jbyte *o = ENV->GetByteArrayElements(env, out, NULL);
    if (src != NULL && o != NULL)
        zGrayDown((const uint8_t *)src, (size_t)rowStride, (size_t)pixStride, (size_t)w,
                  (size_t)h, (size_t)q, (uint8_t *)o, (size_t)sw, (size_t)sh);
    if (o != NULL) ENV->ReleaseByteArrayElements(env, out, o, 0);
}
