/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0 OR MIT
 */
package im.collie.speechdog.ipc.v1;

/**
 * Exactly one terminal callback (onResult or onError) is delivered for an accepted session.
 * All methods are oneway; the provider delivers segments and terminal events in order on the
 * same Binder proxy.
 */
oneway interface ITranscriptionCallback {
  /**
   * Incremental timestamped segment preview while transcription is running.
   * startMs and endMs are milliseconds relative to the start of the audio.
   * At most one preview is in flight until the caller calls ackSegment(sessionId, sequence, callback).
   */
  void onSegment(long sessionId, long sequence, long startMs, long endMs, String text);

  /** Final joined transcript. Never waits for ackSegment. */
  void onResult(long sessionId, String transcript);

  /**
   * Terminal failure for an accepted session.
   * Error codes:
   *  1 = ERROR_FAILED (general transcription or worker failure)
   *  2 = ERROR_CANCELLED (cancelled by caller or caller disconnect)
   *  3 = ERROR_TEARDOWN_UNCONFIRMED (worker teardown could not be confirmed before timeout)
   *  4 = ERROR_NO_MODEL (no speech model is installed in SpeechDog)
   *  5 = ERROR_INVALID_AUDIO (unsupported format, malformed container, or exceeds 32 MB / 20 min)
   *  6 = ERROR_BUSY (provider is already running a transcription session)
   *  7 = ERROR_UNAUTHORIZED (caller is not authorized)
   */
  void onError(long sessionId, int errorCode);
}
