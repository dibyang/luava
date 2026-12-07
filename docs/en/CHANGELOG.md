# Changelog

[中文](../../CHANGELOG.md)

## 0.22.1

- Fixed `Cache4Time` skipping loads on the first asynchronous read and after explicit invalidation. Successful synchronous loads update the cache timestamp, and loads started before invalidation cannot write back to the current cache.
- Asynchronous reads report success after the cache writeback decision. They return a separate future. A read can be cancelled while its result is pending after the supplier future completes.
- Interrupted synchronous reads restore the thread interrupt flag and preserve the exception type and cause. Each cache instance serializes `supplier.get()` invocations. Futures returned by the supplier can remain in flight concurrently.
- Within an invalidation cycle, results update the cache in writeback order. A zero TTL can still produce a cache hit within the same millisecond.

See the [0.22.1 release notes](release-notes/0.22.1.md) for upgrade details.
