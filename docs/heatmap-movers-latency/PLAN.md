# Heatmap and Movers latency

Bugfix plan for `am-market/am-market-data` on `hotfix/streaming-enrichment`. Source is the dev benchmark and correlated Tempo audit in this conversation. Repo README, service README, release identity and current Java call paths were checked locally. Dev is the diagnostic baseline, with local verification and preprod validation after implementation approval.

## Evidence and scope

Dev image `46880228384` returned non-empty HTTP 200 for both endpoints across 1D, 1W, 1M, 3M, 6M, 1Y and 5Y. NIFTY 50 Heatmap returned 50 stocks through 1Y and 49 at 5Y. Movers returned five per side. These measurements were taken after Influx recovered.

| Path | Observed server evidence | Planned work |
|---|---|---|
| Heatmap 1D | 37 sequential previous-close calls took 1,679 ms in a 2,452 ms server trace. Repeat took 189 ms across the same 37 calls. | Batch just the unresolved previous-close candidates. |
| Movers 1D | 37 symbols reloaded from historical storage on both calls, taking 549–550 ms. | Verify whether session-valid snapshots become visible to the next request and address the proven gap. |
| Movers 1Y | Both requests resolved 50 baselines, taking 442–481 ms. Historical cache reported zero successful batches. | Verify effective flag, breaker and read-after-write key alignment before selecting an implementation. |

Fresh HTTPS setup measured 294–401 ms. Keep network setup and application cache state independent. Six Tempo traces contained 1,450 spans. Security and calendar checks were negligible in the sampled traces. API payload shape, sign filtering, coverage rules, timeframe interpretation and requested symbol keys remain contractual.

## Heatmap implementation

1. In `AnalysisService.java`, resolve the existing quote aliases and collect valid-LTP symbols whose previous close is missing, invalid or equals LTP under the existing tolerance. Submit one batch request and calculate returns with the same fallback precedence, rounding, output keys and historical recovery.
2. Add a narrow batch entry point in `MarketDataService.java` and implement it in `MarketDataCacheService.java`. Reuse the existing session-date and alias validation and repository batch access. The OHLC overlay batch currently handles zero previous close and accepts different snapshot freshness rules, so verify parity against the single-symbol method before reuse.
3. Keep Redis reads bounded, batch Mongo for unresolved symbols when applicable, preserve source precedence, and keep cache failure best-effort. Keep exchange/session identity for hot entries and preserve the current retry behavior for unresolved symbols. Leave other single-symbol callers on their current path.

Review coverage must include the scalar method's index metadata and provider fallbacks, in addition to its hot-cache, Redis and Mongo paths. Preserve qualified-symbol precedence before the optional bare-symbol batch. Extend the existing `AnalysisServiceHeatmapTest.java` and `MarketDataCacheServiceHistoricalBatchTest.java` for batch-versus-scalar parity and Redis failure coverage.

## Movers diagnosis and implementation decision

Dev recheck on image `46880228384` confirmed that historical Redis pipeline writes returned `RedisPipelineException: Pipeline contained one or more invalid commands`. The same deployment logs record the `historical-write` circuit opening and cache calls temporarily bypassing Redis. The exact Redis command rejection is still unverified. Keep the fix gated on identifying that rejection and proving a session-valid read after an ordinary application write. Do not add another baseline cache based on this evidence alone.

1. For dev 1D and 1Y, correlate two identical requests and inspect effective Redis flag, circuit state, pipeline outcome, normalized writer/reader keys and TTL. Use read-only inspection after the application's normal writes. Compare symbol form, exchange, expected trade date, date window and interval. Check the ranked-response cache separately from the candle cache.
2. Follow `MarketDataCacheService.java` through `StockCacheService.java`, `StockCacheHistoricalService.java` and `StockRedisCache.java`. Zero successful batches can mean a disabled flag, open circuit, no queued writes or a write exception. Verify the deployed image before interpreting the checked-out implementation.
3. Select the smallest evidence-backed fix. If configuration or connectivity is responsible, correct the affected dev setting through its owner. If writer and reader disagree, fix the proven key or pipeline path with compatibility for existing entries. If the cache works but the baseline is recomputed, reuse validated references in `SmartStockService.java`, keyed by instrument identity and effective trading session for 1D or exact baseline date and interval for longer ranges. Keep live quotes independent from baseline reuse. Leave `MarketAnalyticsService.java` untouched unless its own response-cache path is proven defective.
4. Keep the current Influx fallback when Redis is unavailable. Only reuse validated historical references. A stale cache, missing reference or partial Influx chunk must follow existing coverage and omission behavior. Reuse existing coordination if concurrent misses duplicate work. Consider new locking or chunk changes only if the post-fix trace shows a need.

## Verification and release

| Case | Expected check |
|---|---|
| Valid close, zero close, equal LTP, aliases | Heatmap matches existing values and keys. Batch receives only fallback candidates. |
| Stale snapshot, market rollover, weekend, Redis unavailable | Correct trading-session date and fallback precedence. No stale substitution or fabricated return. |
| Partial data or failed Influx chunk | Existing omission and minimum-coverage rules remain in effect. Successful chunks remain usable. |
| Movers repeat, concurrent miss, next session, forced refresh | Valid historical reuse on repeat where cache is available. Fresh quotes still affect ranking. Miss and reconnect paths recover without persisting invalid references. |
| Dashboard contract | NIFTY 50 all seven ranges, plus NIFTY BANK and MIDCAP 100 representative ranges. Compare response keys, coverage, movers ordering and values against equivalent quote snapshots. |

Run focused analysis, snapshot and historical-cache tests first. Use the configured Postman workspace for contract regression and correlated network timing for the benchmark. Re-run fresh/reused connection pairs with cache hit and miss verified independently, use multiple samples per comparable scenario and report sample count, median and tail observations. Capture the server root spans, historical batch counts, previous-close lookup counts and cache outcomes. Expect the 37 scalar reads to become a bounded batch, and require measured reduction in repeated historical work before calling Movers optimized. Do not set a latency SLO from the single-run baseline.

Roll back the application change or the targeted configuration independently if response parity or coverage regresses. The plan requires no data deletion or migration. Implementation, rollout and new performance claims await review and verified regression results.
