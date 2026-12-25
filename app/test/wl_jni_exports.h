/*
 * Shared host-test declarations for WaylandServer JNI entry points exported by
 * app/jni/wayland/{wl_jni.c,wl_jni_input.c,wl_jni_data.c,wl_cursor.c}.
 */
#ifndef ORONIX_WL_JNI_EXPORTS_H
#define ORONIX_WL_JNI_EXPORTS_H

#include <jni.h>

/* wl_jni.c */
JNIEXPORT jint JNICALL Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls);
JNIEXPORT jstring JNICALL Java_today_honkai_oronix_WaylandServer_nativeGpuError(JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeInitGpu(
    JNIEnv *env, jclass cls, jstring jDriverPath, jint targetMode);
JNIEXPORT jstring JNICALL Java_today_honkai_oronix_WaylandServer_nativeProbeSystemVulkan(
    JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStart(
    JNIEnv *env, jclass cls, jstring jPath, jint w, jint h, jint mmW, jint mmH,
    jint scale, jint refreshMhz, jstring jTurnipPath);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeStop(JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface,
    jint dispW, jint dispH, jint virtW, jint virtH, jint scale, jint flags);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
    JNIEnv *env, jclass cls, jint winId, jobject expectedSurface);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
    JNIEnv *env, jclass cls, jobject encSurface, jint width, jint height, jint fps);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(
    JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
    JNIEnv *env, jclass cls, jint layoutEpoch,
    jintArray jWinIds, jintArray jTileRects, jintArray jLogicalSizes, jintArray jScales120);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamResubmitLast(
    JNIEnv *env, jclass cls);
JNIEXPORT jlong JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(
    JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
    JNIEnv *env, jclass cls, jlong ptsUs, jlongArray jOutMeta);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(
    JNIEnv *env, jclass cls, jint w, jint h, jint mmW, jint mmH, jint scale120, jint refreshMhz);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
    JNIEnv *env, jclass cls, jint winId, jboolean focused);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(
    JNIEnv *env, jclass cls, jint winId, jfloat refreshHz);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeRequestClose(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeAttachDesktopWindow(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface,
    jint deskX, jint deskY, jint dispW, jint dispH, jint scale, jint zRank, jint flags);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetDesktopDeco(
    JNIEnv *env, jclass cls, jint winId, jbyteArray jRgba, jint w, jint h, jint dx, jint dy);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(
    JNIEnv *env, jclass cls, jint timeMs);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStepDesktopDamageFlush(
    JNIEnv *env, jclass cls, jobject jSurface, jint w, jint h, jint minFrames);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeVsync(
    JNIEnv *env, jclass cls, jint winId, jint timeMs);
JNIEXPORT jint JNICALL Java_today_honkai_oronix_WaylandServer_nativeClientPid(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(
    JNIEnv *env, jclass cls, jboolean enabled);
JNIEXPORT jlong JNICALL Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(
    JNIEnv *env, jclass cls, jint winId);

/* wl_cursor.c */
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(
    JNIEnv *env, jclass cls, jint winId, jboolean enabled);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(
    JNIEnv *env, jclass cls, jint mode);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jfloat dxLog, jfloat dyLog);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jint button, jboolean down);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jfloat vAxisLog, jfloat hAxisLog, jint axisFlags);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jint discreteSteps);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint kind, jint phase, jint timeMs, jint fingers,
    jfloat dxLog, jfloat dyLog, jfloat scale, jfloat rotation);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
    JNIEnv *env, jclass cls, jint winId, jfloatArray outXY);

/* wl_jni_input.c */
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointer(
    JNIEnv *env, jclass cls, jint winId, jint popupId, jint kind, jint timeMs,
    jfloat x, jfloat y, jint arg);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
    JNIEnv *env, jclass cls, jint winId, jfloat dx, jfloat dy, jlong timeUs);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(
    JNIEnv *env, jclass cls, jint winId, jboolean locked);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativePointerGesture(
    JNIEnv *env, jclass cls, jint winId, jint popupId, jint kind, jint phase, jint timeMs,
    jint fingers, jfloat x, jfloat y, jfloat dx, jfloat dy, jfloat scale, jfloat rotation);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasTouch(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasTextInput(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeHasTablet(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeTablet(
    JNIEnv *env, jclass cls, jint winId, jint popupId, jint kind, jint toolKind, jint timeMs,
    jfloat x, jfloat y, jfloat pressure, jfloat distance, jfloat tiltXDeg, jfloat tiltYDeg, jint buttons);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeTouch(
    JNIEnv *env, jclass cls, jint winId, jint popupId, jint kind, jint timeMs,
    jint pid, jfloat x, jfloat y);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeKey(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jint evdevKey, jint state,
    jint modsDepressed, jint modsLocked);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(
    JNIEnv *env, jclass cls, jint winId, jint virtMask);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeImeUpdate(
    JNIEnv *env, jclass cls, jint winId, jint delBefore, jint delAfter,
    jbyteArray jCommit, jbyteArray jPreedit, jint preeditCursor);

/* wl_jni_data.c */
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboard(
    JNIEnv *env, jclass cls, jbyteArray jUtf8);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetClipboardDir(
    JNIEnv *env, jclass cls, jstring jDir);
JNIEXPORT jint JNICALL Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(
    JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboardRich(
    JNIEnv *env, jclass cls, jint expectedGen, jbyteArray jUtf8,
    jobjectArray jMimes, jobjectArray jFilePaths);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDndEnter(
    JNIEnv *env, jclass cls, jint winId, jfloat x, jfloat y, jobjectArray jMimes);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDndMotion(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jfloat x, jfloat y);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDndLeave(
    JNIEnv *env, jclass cls, jint winId);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDndDrop(
    JNIEnv *env, jclass cls, jint winId, jfloat x, jfloat y,
    jobjectArray jMimes, jobjectArray jPayloads, jobjectArray jFilePaths);

#endif /* ORONIX_WL_JNI_EXPORTS_H */
