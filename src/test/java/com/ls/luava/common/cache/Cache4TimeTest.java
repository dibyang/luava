package com.ls.luava.common.cache;

import org.junit.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class Cache4TimeTest {
  @Test
  public void firstAsyncReadLoadsAndCachesValue() {
    AtomicInteger calls = new AtomicInteger();
    Cache4Time<Integer> cache = Cache4Time.of(() -> CompletableFuture.completedFuture(calls.incrementAndGet()));

    assertTrue(cache.isExpired());
    assertEquals(1, cache.getAsyncData().join().intValue());
    assertEquals(1, cache.getAsyncData().join().intValue());
    assertEquals(1, calls.get());
  }

  @Test
  public void chainedAsyncReadSeesCacheAfterLoadingCompletes() {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<Integer> source = new CompletableFuture<>();
    Cache4Time<Integer> cache = Cache4Time.of(
        () -> calls.getAndIncrement() == 0 ? source : CompletableFuture.completedFuture(2));

    CompletableFuture<Integer> read = cache.getAsyncData();
    CompletableFuture<Integer> chainedRead = read.thenCompose(value -> cache.getAsyncData());
    assertNotSame(source, read);
    assertFalse(read.isDone());

    source.complete(1);
    assertEquals(1, read.join().intValue());
    assertEquals(1, chainedRead.join().intValue());
    assertEquals(1, calls.get());
    assertFalse(read.cancel(false));
  }

  @Test
  public void cancellingAsyncReadForwardsInterruptPreferenceToSupplier() {
    AtomicBoolean interruptRequested = new AtomicBoolean();
    CompletableFuture<String> source = new CompletableFuture<String>() {
      @Override
      public boolean cancel(boolean mayInterruptIfRunning) {
        interruptRequested.set(mayInterruptIfRunning);
        return super.cancel(mayInterruptIfRunning);
      }
    };
    Cache4Time<String> cache = Cache4Time.of(() -> source);
    CompletableFuture<String> read = cache.getAsyncData();

    assertTrue(read.cancel(true));
    assertTrue(interruptRequested.get());
    assertTrue(source.isCancelled());
    assertTrue(read.isCancelled());
    assertTrue(cache.isExpired());
  }

  @Test
  public void successfulCancellationCompletesReadBeforeSupplierNotification() {
    DeferredNotificationFuture<String> source = new DeferredNotificationFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> source);
    CompletableFuture<String> read = cache.getAsyncData();

    assertTrue(read.cancel(false));
    assertTrue(source.isCancelled());
    assertTrue(read.isDone());
    assertTrue(read.isCancelled());
    source.notifyRead();
    assertTrue(cache.isExpired());
  }

  @Test
  public void cancellingAfterSuccessfulLoadStopsReadButStillCachesSourceValue() {
    DeferredNotificationFuture<String> source = new DeferredNotificationFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> source);
    CompletableFuture<String> read = cache.getAsyncData();

    source.complete("loaded");
    assertFalse(read.isDone());
    assertTrue(read.cancel(false));
    assertTrue(read.isCancelled());

    source.notifyRead();
    assertEquals("loaded", source.join());
    assertThrows(CancellationException.class, read::join);
    assertFalse(cache.isExpired());
    assertEquals("loaded", cache.getAsyncData().join());
  }

  @Test
  public void cancellingAfterFailedLoadStopsReadBeforeFailureNotification() {
    DeferredNotificationFuture<String> source = new DeferredNotificationFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> source);
    CompletableFuture<String> read = cache.getAsyncData();

    IllegalStateException failure = new IllegalStateException("load failed");
    source.completeExceptionally(failure);
    assertFalse(read.isDone());
    assertTrue(read.cancel(false));
    assertTrue(read.isCancelled());

    source.notifyRead();
    assertSame(failure, assertThrows(CompletionException.class, source::join).getCause());
    assertThrows(CancellationException.class, read::join);
    assertTrue(cache.isExpired());
  }

  @Test
  public void readCanStillBeCancelledWhenSourceCompletesDuringCancellation() {
    DeferredNotificationFuture<String> source = new DeferredNotificationFuture<String>() {
      @Override
      public boolean cancel(boolean mayInterruptIfRunning) {
        complete("loaded");
        return false;
      }
    };
    Cache4Time<String> cache = Cache4Time.of(() -> source);
    CompletableFuture<String> read = cache.getAsyncData();

    assertTrue(read.cancel(true));
    assertTrue(read.isCancelled());

    source.notifyRead();
    assertFalse(cache.isExpired());
    assertEquals("loaded", cache.getAsyncData().join());
  }

  @Test
  public void supplierCancellationIsVisibleToCallerAndCanBeRetried() {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<String> source = new CompletableFuture<>();
    Cache4Time<String> cache = Cache4Time.of(
        () -> calls.getAndIncrement() == 0 ? source : CompletableFuture.completedFuture("retry"));
    CompletableFuture<String> read = cache.getAsyncData();

    assertTrue(source.cancel(false));
    assertTrue(read.isCancelled());
    assertThrows(CancellationException.class, read::join);
    assertTrue(cache.isExpired());
    assertEquals("retry", cache.getAsyncData().join());
    assertEquals(2, calls.get());
  }

  @Test
  public void manuallyCompletingReadLeavesSupplierAndCacheIndependent() {
    CompletableFuture<String> source = new CompletableFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> source);
    CompletableFuture<String> read = cache.getAsyncData();

    assertTrue(read.complete("caller"));
    assertFalse(source.isDone());
    assertTrue(cache.isExpired());
    source.complete("supplier");
    assertEquals("caller", read.join());
    assertEquals("supplier", cache.getAsyncData().join());
  }

  @Test
  public void manualExpirationForcesReloadWithPositiveAndZeroLifetime() {
    for (long lifeTime : new long[] {60_000, 0}) {
      AtomicInteger calls = new AtomicInteger();
      Cache4Time<Integer> cache = new Cache4Time<>(
          () -> CompletableFuture.completedFuture(calls.incrementAndGet()), lifeTime, () -> 1);

      assertEquals(1, cache.getAsyncData().join().intValue());
      assertSame(cache, cache.expired());
      assertTrue(cache.isExpired());
      assertEquals(0, cache.getLastTime());
      assertEquals(lifeTime, cache.getLifeTime());

      assertEquals(2, cache.getAsyncData().join().intValue());
      assertEquals(2, cache.getAsyncData().join().intValue());
      assertEquals(2, calls.get());
    }
  }

  @Test
  public void lateAsyncResultCannotOverwriteCacheAfterExpiration() {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<String> oldRequest = new CompletableFuture<>();
    CompletableFuture<String> newRequest = new CompletableFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> calls.getAndIncrement() == 0 ? oldRequest : newRequest);

    CompletableFuture<String> oldRead = cache.getAsyncData();
    cache.expired();
    CompletableFuture<String> newRead = cache.getAsyncData();
    assertEquals(2, calls.get());

    newRequest.complete("new");
    assertEquals("new", newRead.join());
    oldRequest.complete("old");
    assertEquals("old", oldRead.join());
    assertEquals("new", cache.getAsyncData().join());
    assertEquals(2, calls.get());
  }

  @Test
  public void successfulLoadCanWriteBackWhileAnotherLoadIsPending() {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<String> firstRequest = new CompletableFuture<>();
    CompletableFuture<String> secondRequest = new CompletableFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> calls.getAndIncrement() == 0 ? firstRequest : secondRequest);

    CompletableFuture<String> firstRead = cache.getAsyncData();
    CompletableFuture<String> secondRead = cache.getAsyncData();
    assertEquals(2, calls.get());

    firstRequest.complete("first");
    assertEquals("first", firstRead.join());
    assertFalse(cache.isExpired());
    assertEquals("first", cache.getAsyncData().join());
    assertEquals(2, calls.get());

    secondRequest.complete("second");
    assertEquals("second", secondRead.join());
    assertEquals("second", cache.getAsyncData().join());
    assertEquals(2, calls.get());
  }

  @Test
  public void syncReadForcesLoadAndPublishesFreshCache() {
    AtomicLong time = new AtomicLong();
    AtomicInteger calls = new AtomicInteger();
    Cache4Time<Integer> cache = new Cache4Time<>(
        () -> CompletableFuture.completedFuture(calls.incrementAndGet()), 60_000, time::get);

    assertEquals(1, cache.getData().intValue());
    assertEquals(1, cache.getAsyncData().join().intValue());

    time.set(100);
    assertEquals(2, cache.getData().intValue());
    assertEquals(100, cache.getLastTime());
    assertEquals(2, cache.getAsyncData().join().intValue());
    assertEquals(2, calls.get());
  }

  @Test
  public void interruptedSyncReadRestoresInterruptStatusAndPreservesCause() {
    Cache4Time<String> cache = Cache4Time.of(CompletableFuture::new);
    Thread.currentThread().interrupt();
    try {
      RuntimeException failure = assertThrows(RuntimeException.class, cache::getData);
      assertTrue(failure.getCause() instanceof InterruptedException);
      assertTrue(Thread.currentThread().isInterrupted());
      assertTrue(cache.isExpired());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void pendingSyncReadDoesNotBlockExpirationAndCannotOverwriteNewCache() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<Void> syncStarted = new CompletableFuture<>();
    CompletableFuture<String> oldRequest = new CompletableFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> {
      if (calls.getAndIncrement() == 0) {
        syncStarted.complete(null);
        return oldRequest;
      }
      return CompletableFuture.completedFuture("new");
    });

    CompletableFuture<String> oldRead = CompletableFuture.supplyAsync(cache::getData);
    try {
      syncStarted.get(5, TimeUnit.SECONDS);
      CompletableFuture<String> refreshed = CompletableFuture.supplyAsync(cache::expired)
          .thenCompose(Cache4Time::getAsyncData);
      assertEquals("new", refreshed.get(5, TimeUnit.SECONDS));
    } finally {
      oldRequest.complete("old");
    }
    assertEquals("old", oldRead.get(5, TimeUnit.SECONDS));
    assertEquals("new", cache.getAsyncData().join());
    assertEquals(2, calls.get());
  }

  @Test
  public void syncAndAsyncCallsSerializeSupplierInvocationWithoutBlockingExpiration() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<Void> firstEntered = new CompletableFuture<>();
    CompletableFuture<Void> allowFirstReturn = new CompletableFuture<>();
    CompletableFuture<Void> secondCalling = new CompletableFuture<>();
    CompletableFuture<Void> secondEntered = new CompletableFuture<>();
    CompletableFuture<String> oldRequest = new CompletableFuture<>();
    Cache4Time<String> cache = Cache4Time.of(() -> {
      if (calls.getAndIncrement() == 0) {
        firstEntered.complete(null);
        allowFirstReturn.join();
        return oldRequest;
      }
      secondEntered.complete(null);
      return CompletableFuture.completedFuture("new");
    });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      CompletableFuture<String> oldRead = CompletableFuture.supplyAsync(cache::getData, executor);
      firstEntered.get(5, TimeUnit.SECONDS);
      assertSame(cache, CompletableFuture.supplyAsync(cache::expired, executor).get(5, TimeUnit.SECONDS));

      CompletableFuture<String> newRead = CompletableFuture.supplyAsync(() -> {
        secondCalling.complete(null);
        return cache.getAsyncData();
      }, executor).thenCompose(read -> read);
      secondCalling.get(5, TimeUnit.SECONDS);
      assertThrows(TimeoutException.class, () -> secondEntered.get(250, TimeUnit.MILLISECONDS));

      allowFirstReturn.complete(null);
      assertEquals("new", newRead.get(5, TimeUnit.SECONDS));
      assertFalse(oldRead.isDone());
      oldRequest.complete("old");
      assertEquals("old", oldRead.get(5, TimeUnit.SECONDS));
      assertEquals("new", cache.getAsyncData().join());
      assertEquals(2, calls.get());
    } finally {
      allowFirstReturn.complete(null);
      oldRequest.complete("old");
      executor.shutdownNow();
    }
  }

  @Test
  public void failedAsyncLoadLeavesCacheExpiredAndNextReadRetries() {
    AtomicInteger calls = new AtomicInteger();
    CompletableFuture<Integer> failedRequest = new CompletableFuture<>();
    Cache4Time<Integer> cache = Cache4Time.of(
        () -> calls.getAndIncrement() == 0 ? failedRequest : CompletableFuture.completedFuture(42));

    CompletableFuture<Integer> failedRead = cache.getAsyncData();
    IllegalStateException failure = new IllegalStateException("load failed");
    failedRequest.completeExceptionally(failure);
    assertSame(failure, assertThrows(CompletionException.class, failedRead::join).getCause());
    assertSame(failure, failedRead.handle((value, error) -> error).join());
    assertTrue(cache.isExpired());
    assertEquals(42, cache.getAsyncData().join().intValue());
    assertEquals(2, calls.get());
  }

  @Test
  public void writebackFailureCompletesAsyncReadExceptionally() {
    AtomicInteger clockReads = new AtomicInteger();
    IllegalStateException failure = new IllegalStateException("clock failed");
    Cache4Time<Integer> cache = new Cache4Time<>(() -> CompletableFuture.completedFuture(42), 60_000, () -> {
      if (clockReads.getAndIncrement() == 0) {
        throw failure;
      }
      return 0;
    });

    CompletableFuture<Integer> read = cache.getAsyncData();
    assertTrue(read.isDone());
    assertSame(failure, assertThrows(CompletionException.class, read::join).getCause());
    assertTrue(cache.isExpired());
    assertEquals(42, cache.getAsyncData().join().intValue());
  }

  @Test
  public void nullIsCachedAndZeroTimestampIsValid() {
    AtomicInteger calls = new AtomicInteger();
    Cache4Time<String> cache = new Cache4Time<>(() -> {
      calls.incrementAndGet();
      return CompletableFuture.completedFuture(null);
    }, 60_000, () -> 0);

    assertNull(cache.getAsyncData().join());
    assertFalse(cache.isExpired());
    assertNull(cache.getAsyncData().join());
    assertEquals(1, calls.get());
  }

  @Test
  public void ttlUsesElapsedWholeMillisecondsAtNegativeTimestamps() {
    AtomicLong time = new AtomicLong(-10_000_000);
    AtomicInteger calls = new AtomicInteger();
    Cache4Time<Integer> cache = new Cache4Time<>(
        () -> CompletableFuture.completedFuture(calls.incrementAndGet()), 5, time::get);

    assertEquals(1, cache.getAsyncData().join().intValue());
    time.set(-4_000_001);
    assertFalse(cache.isExpired());
    assertEquals(1, cache.getAsyncData().join().intValue());
    assertEquals(-10_000_000, cache.getLastTime());
    time.set(-4_000_000);
    assertTrue(cache.isExpired());
    assertEquals(2, cache.getAsyncData().join().intValue());
  }

  @Test
  public void accessTimeModeExtendsLifetimeOnCacheHit() {
    AtomicLong time = new AtomicLong();
    AtomicInteger calls = new AtomicInteger();
    Cache4Time<Integer> cache = new Cache4Time<>(
        () -> CompletableFuture.completedFuture(calls.incrementAndGet()), 5, time::get);
    cache.setAccessTime(true);

    assertEquals(1, cache.getAsyncData().join().intValue());
    time.set(5_000_000);
    assertEquals(1, cache.getAsyncData().join().intValue());
    assertEquals(5_000_000, cache.getLastTime());
    time.set(10_000_000);
    assertFalse(cache.isExpired());
    time.set(11_000_000);
    assertTrue(cache.isExpired());
    assertEquals(2, cache.getAsyncData().join().intValue());
  }

  private static class DeferredNotificationFuture<T> extends CompletableFuture<T> {
    private final CompletableFuture<Runnable> notification = new CompletableFuture<>();

    @Override
    public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
      return super.whenCompleteAsync(action, notification::complete);
    }

    void notifyRead() {
      assertTrue(notification.isDone());
      notification.join().run();
    }
  }
}
