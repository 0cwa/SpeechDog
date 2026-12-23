/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc;

import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import im.collie.speechdog.ipc.ICollieWorkerCallback;

/** Internal IPC between SpeechDog's TranscriptionService broker and its ephemeral :collie_worker process. */
interface ICollieWorker {
  int workerUid();
  void transcribe(
    in SharedMemory audio,
    String mimeType,
    int pcmSampleRate,
    int pcmChannelCount,
    String languageHint,
    in ParcelFileDescriptor modelFd,
    long modelOffset,
    long modelLength,
    in ParcelFileDescriptor vadFd,
    long vadOffset,
    long vadLength,
    in ParcelFileDescriptor lease,
    int threads,
    ICollieWorkerCallback callback,
    boolean streaming
  );
  void cancel();
}
