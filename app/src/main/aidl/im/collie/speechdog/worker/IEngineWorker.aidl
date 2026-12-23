/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.worker;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;

/** Internal IPC between SpeechDog's main process and its isolated :engine_worker process. */
interface IEngineWorker {
  int workerUid();
  void initialize(int threads);
  String[] inspect(in ParcelFileDescriptor file, long offset, long length);
  /** Returns Bundle with "handle" (long, 0 on error) and "status" (int). */
  Bundle openModel(in ParcelFileDescriptor file, long offset, long length);
  String[] describeModel(long handle);
  void closeModel(long handle);
  /** Returns Bundle with "status" (int) and "text" (String). */
  Bundle runModel(long handle, long number, in SharedMemory pcm, int sampleCount, String language, String translateTo);
  oneway void cancelRun(long handle, long number);
  int streamBegin(long handle, long number, String language);
  int streamFeed(long handle, long number, in float[] pcm, int sampleCount);
  int streamFinish(long handle, long number);
  String streamText(long handle);
  void streamClose(long handle);
  long vadOpen(in ParcelFileDescriptor file, long offset, long length);
  float[] vadFeed(long handle, in float[] pcm, int sampleCount);
  void vadReset(long handle);
  void vadClose(long handle);
}
