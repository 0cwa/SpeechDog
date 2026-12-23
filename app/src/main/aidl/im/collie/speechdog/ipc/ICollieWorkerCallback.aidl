/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc;

interface ICollieWorkerCallback {
  void onStarted();
  void onSegment(long startMs, long endMs, String text);
  void onResult(String text);
  void onError(int errorCode);
}
