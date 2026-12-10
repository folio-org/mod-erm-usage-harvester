package org.olf.erm.usage.harvester.worker;

import io.vertx.core.Future;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * A {@link WorkerController} for tests. It doesn't run anything, it only records the calls it
 * receives.
 */
final class TestWorkerController implements WorkerController {

  final List<QueueItem> queueItems = new ArrayList<>();

  boolean concurrencyWasDisabled = false;

  boolean startQueueWithWasCalled = false;

  Function<QueueItem, Future<Void>> queueCallback;

  boolean endWasCalled = false;

  String abortMessage = "";

  Throwable abortThrowable;

  final List<DeferCall> deferCalls = new ArrayList<>();

  Optional<String> stopReason = Optional.empty();

  /** Thrown by {@link #stopReason()} if set, like a job store that can't be reached */
  RuntimeException stopRequestedFailure;

  @Override
  public void enqueue(List<QueueItem> items) {
    queueItems.addAll(items);
  }

  @Override
  public void disableConcurrency() {
    concurrencyWasDisabled = true;
  }

  @Override
  public void startQueueWith(Function<QueueItem, Future<Void>> callback) {
    this.startQueueWithWasCalled = true;
    this.queueCallback = callback;
  }

  @Override
  public void abort(Throwable cause) {
    this.abortThrowable = cause;
  }

  @Override
  public void abort(String message) {
    this.abortMessage = message;
  }

  @Override
  public boolean isAborted() {
    return abortThrowable != null || !abortMessage.isEmpty();
  }

  @Override
  public void end() {
    this.endWasCalled = true;
  }

  @Override
  public Optional<String> stopReason() {
    if (stopRequestedFailure != null) {
      throw stopRequestedFailure;
    }
    return stopReason;
  }

  @Override
  public void defer(List<QueueItem> items, Instant dueAt) {
    deferCalls.add(new DeferCall(items, dueAt));
  }

  @Override
  public List<DeferredQueueItem> deferred() {
    return List.of();
  }

  /** One recorded call of {@link #defer(List, Instant)}. */
  record DeferCall(List<QueueItem> items, Instant dueAt) {}
}
