package com.ls.luava.common.cache;


import com.google.common.base.Preconditions;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 通过同步或异步加载维护单个值的缓存，可按加载时间或访问时间过期。
 * 多线程可共享实例。同一实例串行调用 supplier，返回的加载任务可以同时在途。
 */
public class Cache4Time<T> {
  /**
   * 默认缓存周期，单位毫秒
   */
  static final long DEFAULT_LIFE_TIME = 60*60*1000;
  private volatile long lastTime = 0;
  private final Supplier<CompletableFuture<T>> supplier;
  private final Object supplierLock = new Object();
  private final LongSupplier nanoTime;
  /**
   * 缓存时间，单位毫秒
   */
  private volatile long lifeTime = DEFAULT_LIFE_TIME;
  private T data = null;
  private boolean valid;
  private long expirationVersion;

  /**
   * 是否使用访问时间模式
   */
  private volatile boolean accessTime = false;

  /**
   *
   * @param supplier 数据获取接口
   */
  public Cache4Time(Supplier<CompletableFuture<T>> supplier) {
    this(supplier,DEFAULT_LIFE_TIME);
  }

  /**
   *
   * @param supplier 数据获取接口
   * @param lifeTime 缓存时间，单位毫秒
   */
  public Cache4Time(Supplier<CompletableFuture<T>> supplier, long lifeTime) {
    this(supplier, lifeTime, System::nanoTime);
  }

  Cache4Time(Supplier<CompletableFuture<T>> supplier, long lifeTime, LongSupplier nanoTime) {
    Preconditions.checkNotNull(supplier);
    this.supplier = supplier;
    this.lifeTime = lifeTime;
    this.nanoTime = nanoTime;
  }

  /**
   * 是否使用访问时间模式
   */
  public boolean isAccessTime() {
    return accessTime;
  }

  /**
   * 设置是否使用访问时间模式
   * @param accessTime 是否使用访问时间模式
   */
  public Cache4Time setAccessTime(boolean accessTime) {
    this.accessTime = accessTime;
    return this;
  }

  /**
   * 缓存时间，单位毫秒
   * @return
   */
  public long getLifeTime() {
    return lifeTime;
  }


  /**
   * 缓存时间，单位毫秒
   * @param ms 缓存时间，单位毫秒
   */
  public void setLifeTime(long ms) {
    this.lifeTime = ms;
  }

  /**
   * 强制加载并等待结果。加载期间发生手动失效时，结果只返回给本次调用方。
   */
  public T getData() {
    long version;
    synchronized (this) {
      version = expirationVersion;
    }
    try {
      T result = startLoad().get();
      cacheIfCurrent(version, result);
      return result;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(e);
    } catch (ExecutionException e) {
      throw new RuntimeException(e.getCause());
    }
  }

  /**
   * 命中时返回缓存值，过期时发起异步加载。
   * 加载结果在缓存写回判定后才交给调用方。
   * 源任务未完成时转发取消请求，源任务已结束时仍可取消尚未完成的读取。
   */
  public CompletableFuture<T> getAsyncData() {
    long version;
    synchronized (this) {
      if (!isExpired()) {
        if (accessTime) {
          lastTime = nanoTime.getAsLong();
        }
        return CompletableFuture.completedFuture(data);
      }
      version = expirationVersion;
    }
    CompletableFuture<T> source = startLoad();
    CompletableFuture<T> read = createReadFuture(source);
    source.whenComplete((value, failure) -> {
      if (failure != null) {
        read.completeExceptionally(failure);
        return;
      }
      try {
        cacheIfCurrent(version, value);
      } catch (Throwable cacheFailure) {
        read.completeExceptionally(cacheFailure);
        return;
      }
      read.complete(value);
    });
    return read;
  }

  private CompletableFuture<T> startLoad() {
    // 维持同一实例对 supplier 的串行调用，失效和缓存命中仍可独立执行。
    synchronized (supplierLock) {
      return supplier.get();
    }
  }

  private static <T> CompletableFuture<T> createReadFuture(CompletableFuture<T> source) {
    return new CompletableFuture<T>() {
      @Override
      public boolean cancel(boolean mayInterruptIfRunning) {
        if (isDone()) {
          return isCancelled();
        }
        if (source.isDone()) {
          return super.cancel(mayInterruptIfRunning);
        }
        boolean sourceCancelled = source.cancel(mayInterruptIfRunning);
        // 源任务也可能在取消期间完成，此时读取仍可单独取消。
        return (sourceCancelled || source.isDone()) && super.cancel(mayInterruptIfRunning);
      }
    };
  }

  /**
   * 立即使缓存失效，并作废已开始加载的请求的写回资格。
   */
  public synchronized Cache4Time<T> expired() {
    expirationVersion++;
    valid = false;
    lastTime = 0;
    return this;
  }

  private synchronized void cacheIfCurrent(long version, T result) {
    // 校验和写回需要与 expired() 串行，否则失效前的结果可能重新写入缓存。
    if (version == expirationVersion) {
      long loadedAt = nanoTime.getAsLong();
      data = result;
      lastTime = loadedAt;
      valid = true;
    }
  }

  /**
   * 获取数据获取或访问的nano时间戳
   * @return
   */
  public long getLastTime() {
    return lastTime;
  }

  /**
   * 判断是否尚未加载、已手动失效或超过缓存时长。
   */
  public synchronized boolean isExpired() {
    if (!valid) {
      return true;
    }
    long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - lastTime);
    return elapsedMillis < 0 || elapsedMillis > lifeTime;
  }


  /**
   *
   * @param supplier 异步获取数据接口
   */
  public static <T> Cache4Time<T> of(Supplier<CompletableFuture<T>> supplier){
    return of(supplier, DEFAULT_LIFE_TIME);
  }

  /**
   *
   * @param supplier 异步获取数据接口
   * @param lifeTime 缓存时间，单位毫秒
   */
  public static <T> Cache4Time<T> of(Supplier<CompletableFuture<T>> supplier, long lifeTime){
    return new Cache4Time<T>(supplier, lifeTime);
  }


}
