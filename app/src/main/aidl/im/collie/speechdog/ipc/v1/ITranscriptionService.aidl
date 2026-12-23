/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0 OR MIT
 */
package im.collie.speechdog.ipc.v1;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import im.collie.speechdog.ipc.v1.ITranscriptionCallback;

/**
 * Offline voice-note transcription service.
 *
 * Caller authentication is performed via Binder.getCallingUid() against trusted signing
 * certificates. Unauthorized callers receive SecurityException.
 */
interface ITranscriptionService {
  /**
   * Returns provider capabilities and model readiness. Keys:
   *  - "api_version" (int): 1
   *  - "model_ready" (boolean): true when an ASR model is selected and readable
   *  - "model_name" (String): display name of the selected model, or ""
   *  - "languages" (StringArrayList): ISO language codes supported by the selected model
   *  - "features" (StringArrayList): supported features ("segments", "audio/aac", "audio/mp4", "audio/pcm")
   *  - "max_audio_bytes" (int): maximum input size in bytes (33554432)
   *  - "max_audio_seconds" (int): maximum decoded duration in seconds (1200)
   */
  Bundle getServiceInfo();

  /**
   * Starts a transcription session. The service takes ownership of its duplicate of `audio`
   * and closes it once read or cancelled.
   *
   * Supported mimeType values: "audio/aac", "audio/mp4", "audio/pcm".
   * Optional keys in `options` (unknown keys are safely ignored):
   *  - "streaming" (boolean): emit timed onSegment previews (default false)
   *  - "language_hint" (String): optional BCP-47 / ISO-639-1 language hint
   *  - "pcm_sample_rate" (int): for "audio/pcm", default 16000 (4000..192000)
   *  - "pcm_channel_count" (int): for "audio/pcm", default 1 (1..8)
   *
   * Returns a positive sessionId if accepted, or 0 if rejected (e.g., busy, no model, invalid args).
   * Throws SecurityException if the caller is not authorized.
   */
  long transcribe(long requestId, in ParcelFileDescriptor audio, String mimeType, in Bundle options, ITranscriptionCallback callback);

  /**
   * Blocking; call on a background thread.
   * Cancels the session owned by (callingUid, callback) and returns normally only once the
   * isolated worker process is confirmed terminated (or if the session already reached a
   * confirmed completion). Throws IllegalStateException if teardown cannot be confirmed or the
   * session is unknown; throws SecurityException if unauthorized.
   */
  void cancel(long sessionId, ITranscriptionCallback callback);

  /**
   * Acknowledges an onSegment preview to allow the next preview to be emitted.
   * Stale or unknown sequences are ignored safely.
   */
  void ackSegment(long sessionId, long sequence, ITranscriptionCallback callback);
}
