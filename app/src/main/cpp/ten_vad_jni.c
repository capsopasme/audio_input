/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 *
 * JNI glue for TEN VAD (https://github.com/TEN-framework/ten-vad, libten_vad.so as released by
 * Agora, see scripts/prepare-native.sh). Built into libten_vad_jni.so.
 *
 * One call scores a whole run of frames: the recognizer feeds ~6 frames (96 ms) per audio
 * message, so a single JNI transition per message, no allocation, and the samples stay int16 all
 * the way (libten_vad takes int16 directly).
 */
#include <jni.h>
#include <stdint.h>

#include "ten_vad.h"

/* TEN VAD is tuned for 160 / 256 sample hops; nothing larger is ever used */
#define MAX_HOP 1024
#define MAX_FRAMES_PER_CALL 64

JNIEXPORT jlong JNICALL
Java_io_github_capsopasme_audioinput_asr_TenVad_nativeCreate(JNIEnv *env, jclass clazz, jint hop,
                                                            jfloat threshold) {
  (void)env;
  (void)clazz;
  if (hop < 32 || hop > MAX_HOP) return 0;
  ten_vad_handle_t handle = NULL;
  if (ten_vad_create(&handle, (size_t)hop, threshold) != 0) {
    if (handle != NULL) ten_vad_destroy(&handle);
    return 0;
  }
  return (jlong)(intptr_t)handle;
}

JNIEXPORT void JNICALL
Java_io_github_capsopasme_audioinput_asr_TenVad_nativeDestroy(JNIEnv *env, jclass clazz,
                                                             jlong ptr) {
  (void)env;
  (void)clazz;
  ten_vad_handle_t handle = (ten_vad_handle_t)(intptr_t)ptr;
  if (handle != NULL) ten_vad_destroy(&handle);
}

/*
 * Scores `frames` consecutive hops of `pcm` starting at `offset`, one speech probability per hop
 * written to probs[0 .. frames). Returns the number of frames scored, or -1 on bad arguments /
 * a failure inside TEN VAD (probabilities of frames before the failure are still written).
 */
JNIEXPORT jint JNICALL
Java_io_github_capsopasme_audioinput_asr_TenVad_nativeProcess(JNIEnv *env, jclass clazz,
                                                             jlong ptr, jint hop,
                                                             jshortArray pcm, jint offset,
                                                             jint frames, jfloatArray probs) {
  (void)clazz;
  ten_vad_handle_t handle = (ten_vad_handle_t)(intptr_t)ptr;
  if (handle == NULL || pcm == NULL || probs == NULL) return -1;
  if (hop < 32 || hop > MAX_HOP || offset < 0 || frames < 0) return -1;
  if (frames > MAX_FRAMES_PER_CALL) frames = MAX_FRAMES_PER_CALL;
  if (frames == 0) return 0;
  const jsize pcm_len = (*env)->GetArrayLength(env, pcm);
  const jsize probs_len = (*env)->GetArrayLength(env, probs);
  if (frames > probs_len) return -1;
  if ((int64_t)offset + (int64_t)frames * hop > (int64_t)pcm_len) return -1;

  jshort frame[MAX_HOP];
  float out[MAX_FRAMES_PER_CALL];
  jint done = 0;
  int status = 0;
  for (jint i = 0; i < frames; ++i) {
    (*env)->GetShortArrayRegion(env, pcm, offset + i * hop, hop, frame);
    float probability = 0.0f;
    int flag = 0;
    /* libten_vad asserts audio_data_length == hop (compiled out in release builds) */
    if (ten_vad_process(handle, (const int16_t *)frame, (size_t)hop, &probability, &flag) != 0) {
      status = -1;
      break;
    }
    /* < 0 while it has not seen enough audio yet (look-ahead): that is "no speech" */
    out[i] = probability > 0.0f ? probability : 0.0f;
    done = i + 1;
  }
  if (done > 0) (*env)->SetFloatArrayRegion(env, probs, 0, done, out);
  return status == 0 ? done : -1;
}

JNIEXPORT jstring JNICALL
Java_io_github_capsopasme_audioinput_asr_TenVad_nativeVersion(JNIEnv *env, jclass clazz) {
  (void)clazz;
  const char *v = ten_vad_get_version();
  return (*env)->NewStringUTF(env, v != NULL ? v : "?");
}
