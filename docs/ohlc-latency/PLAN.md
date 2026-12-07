# `POST /v1/market-data/ohlc` Latency Audit & Optimization Plan

## 1. Empirical Baseline (Dev: `https://am-dev.asrax.in/market/v1/market-data/ohlc`)

| Test Case | Hit | HTTP Status | Latency | Count | `traceId` |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **2 Stocks** (`RELIANCE, TCS`) | Hit 1 | `200` | `6,762.6 ms` | `2` | `aa66da7b06de4b83b6285dea081da14f` |
| **2 Stocks** (`RELIANCE, TCS`) | Hit 2 | `200` | `9,167.2 ms` | `2` | `e7bc610c9b0442f7b9ca94f961272898` |
| **50 Stocks** (`NIFTY 50`) | Hit 1 | `200` | `36,420.3 ms` | `49` | `227804bed5794b0f840aa3c485d35f0e` |
| **50 Stocks** (`NIFTY 50`) | Hit 2 | `200` | `8,686.8 ms` | `49` | `7c36a43bfa644591bfd82774e4f839a6` |

*(Note: `TATAMOTORS` was filtered out as `[UNRESOLVED_SYMBOLS]`, returning 49/50.)*

---

## 2. Operation / Span-Count Histogram (`am-market-data-dev` Pod Logs)

From `am-market-data-dev-596bf54f87-jl5k4` (`am-apps-dev`):

| Operation / Logger | `50-Hit1` Count | `50-Hit2` Count | Observed Timing / Impact |
| :--- | :---: | :---: | :--- |
| `MongoTemplate: Saving Document` (`previous_close`) | **92x** | `0x` | `120–392 ms` **each** (synchronous per-doc save loop on Hit 1) |
| `MongoTemplate: findOne` (`UpstoxSymbolResolver`) | **49x** | `0x` | `196–502 ms` **each** on cold JVM cache; `0 ms` on Hit 2 (JVM cache hit) |
| `EquityLatestPriceMeasurementRepositoryImpl` (`-5d` InfluxDB) | **1x** | **1x** | **`11,396 ms`** (Hit 1) / **`7,524 ms`** (Hit 2) — **returned `0` results** |
| `MarketDataCacheService.getOHLCFromCache` (`timeFrame 5m`) | **1x** | **1x** | Returned **`0` stocks out of `49`** on **both** Hit 1 & Hit 2 |
| `UpstoxMarketDataProvider` (`timeFrame 1D` batch) | **1x** | **1x** | Batched Upstox REST call (fast, ~150–300 ms) |
| `InstrumentUtils` (`MongoTemplate.find $in`) | **2x** | **2x** | Batched `$in` query (`~223–624 ms`) |
| Background contention (`WriteRetriableErrorEvent` / `1-symbol` loops) | `5x` / `12x` (10m) | — | Ongoing InfluxDB write timeout retries & 1-symbol scheduler loops |

---

## 3. Parameter-by-Parameter Scorecard (`am-api-latency-optimization`)

| Parameter | Status | Audit Finding |
| :--- | :---: | :--- |
| **Phase 0: DB & Data Availability** | **PROBLEM** | InfluxDB `-5d` query (`findLatestPricesByTradingSymbolIn`) takes **7.5–11.4s** and returns **0 results**. Redis `getOHLCFromCache` (`5m`) returns **0/49** on both Hit 1 & Hit 2 because `OHLCDataRetriever` queries `5m` while Upstox fetches/caches `1D`. |
| **Phase 2: Trace Span Counts ($N+1$)** | **PROBLEM** | The baseline logged **49 `MongoTemplate.findOne`** calls with a cold JVM cache (exact caller and revision pending) (`200–500 ms` each). `MarketDataCacheService` executes **92 sequential `MongoTemplate.saveDocument`** calls (`120–392 ms` each). |
| **Phase 2: Static Metadata / JVM Cache** | **NO PROBLEM** | `UpstoxSymbolResolver` JVM cache works on warm hits (`0 ms` on Hit 2). |
| **Phase 3.1: DB Micro-Chunking** | **PARTIAL** | `InstrumentUtils` uses batched `$in` queries (**NO PROBLEM**). Current resolver batches trading symbols. Attribute residual `findOne` calls before changing it. The per-symbol previous-close save path still needs batching. |
| **Phase 3.2: Cache Resiliency & Fallback** | **PROBLEM** | Redis failures opened the circuit during repeat tests. Fallback returned HTTP 200, with 49 of 50 symbols in the original batch. |
| **Phase 3.3: Cache Stampede / Thundering Herd** | **PROBLEM** | No single-flight / mutex guard on cold cache misses; concurrent requests trigger duplicate InfluxDB + Upstox + MongoDB work. |
| **Phase 3.3: Stale Data & Memory Overhead** | **NO PROBLEM** | Response DTOs and key allocations are bounded (≤50 symbols/batch). |
| **Phase 3.4: Read-Path Write Pollution** | **PROBLEM** | `POST /v1/market-data/ohlc` (read path) triggers **92 synchronous MongoDB `saveDocument` writes** on Hit 1. |

---

## 4. Proposed Solutions

### Option A (Recommended — Low Risk, High Impact)
1. **Fix `5m` vs `1D` Cache Key Mismatch & Skip Empty InfluxDB `-5d` Scan:**
   - Resolve the requested timeframe once and pass it to Redis read, the provider, Redis write, and Kafka. Use the actual provider interval and verify 5m bars before writing a 5m key. Independently verify the Influx equity writer, bucket, measurement and symbol tags before choosing a bounded DB fallback.
2. **Bulk MongoDB Persistence (`bulkOps`):**
   - Replace individual `previousCloseRepository.save(doc)` / `saveDocument` loops (`92x`) with `MongoTemplate.bulkOps(BulkMode.UNORDERED, ...)` chunked at `100–200` docs.
3. **Batch `UpstoxSymbolResolver` (`$in`):**
   - Current resolver already batches trading symbols. Attribute the observed 49 calls to a concrete caller and deployed revision before changing this path.
4. **Batch `scheduled-task-1` (`HistoricalDataRetriever`):**
   - Pass symbol batches (`50–100` symbols per call) instead of `1` symbol at a time.

### Option B (Full Async + Stampede Protection)
- Everything in **Option A**, plus:
  - Bounded `@Async` write-behind for MongoDB persistence (zero read-path write blocking).
  - Single-flight (`ConcurrentHashMap<String, CompletableFuture<...>>`) stampede guard for cold provider fetches.

---

## 5. Target
- Warm p95 (`POST /v1/market-data/ohlc`, 2–50 stocks): **`< 500 ms`**
- Cold hit: **`< 2,000 ms`**
- Zero `1-symbol` background scheduler loops, zero `findOne` symbol loops, and zero synchronous per-doc `saveDocument` calls.

## 6. Market Depth Cache and Snapshot Requirements

- **Coverage.** Track all unique equity constituents across configured indices. Deduplicate by exchange and instrument ID. Map the top five valid bid and ask levels from Upstox WebSocket full-feed messages. Preserve the last valid depth when a price-only update arrives.
- **Cold and warm OHLC requests.** A first request with missing cache entries may take longer while a batch fetch fills those entries. Store each result under the correct timeframe and session. Repeat requests with a usable cache should serve price and depth through bulk Redis reads without calling Upstox or Influx. Fetch only missing or unusable symbols on a partial hit. Keep the warm latency target of under 500 ms and measure it on Dev.
- **Cache lifetime.** Keep one latest depth snapshot per unique constituent during active sessions. Preserve the final snapshot through the next trading session, including weekends and holidays. Use the depth feed timestamp to check freshness independently of Redis TTL. Label after-hours depth as a last snapshot with its timestamp.
- **Influx recovery and history.** In the existing bucket, use a separate measurement for stock snapshots with price, traded volume, depth, and their source timestamps. Every five minutes, batch-write the latest changed snapshots and flush at session close. Keep these writes off the OHLC request path. If Redis is unavailable or cleared, Influx can supply the last saved snapshot. During an active session, use a fresh stream or provider snapshot before presenting recovered depth as live.
- **Dev acceptance.** Verify healthy Redis first. Run the same 5m and 1D batches twice with exact trace correlation. Confirm the first request fills the matching timeframe key and the second returns all usable cached rows without provider or Influx calls. Also verify overlapping constituents, a price-only update, partial cache hits, Redis loss and recovery, and after-hours snapshot labeling.

### Decisions and regression gates

- **Depth lookup.** Serve a cached valid price immediately even when depth is missing or stale. During a depth-capable exchange session, coalesce a batch refresh for the affected instruments. Return depth as unavailable until a valid update arrives. Keep depth timeframe-independent and join it by exchange and instrument ID in bulk.
- **Ordering and retention.** Store price and depth source timestamps independently. Accept newer depth-bearing messages only. Price-only messages leave depth intact. Apply the same status and freshness policy to OHLC and quotes. Use exchange session state, including applicable closing sessions and holidays, to select live depth or the labeled last snapshot.
- **Checkpoint failures.** Keep the latest changed stock snapshots in bounded, Redis-independent state for the configured universe. The batch writer acknowledges a version only after a successful write, preserving any newer update that arrived during the flush. Retry failed versions on the next run, with a final flush at session close. Use the original snapshot timestamp for retry-safe writes.
- **Benchmark.** Record Dev image, Redis health, session state, request sizes and trace IDs. Measure cold and warm separately for 2 and 50 stocks while streaming the full deduplicated universe. Warm acceptance requires p95 under 500 ms, usable cached rows, and zero request-path provider or Influx calls. Confirm mixed valid and unresolved symbols, partial cache hits, out-of-order depth, close/weekend behavior and Redis recovery. Earlier timings are baseline samples. No post-change benchmark has run.
