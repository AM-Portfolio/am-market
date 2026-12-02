# Delivery checklist

- [x] Verify repository, service, branch and deployed dev image.
- [x] Correlate API benchmark with server logs and Tempo.
- [ ] Review PLAN.md and architecture.drawio.
- [ ] Verify Movers effective cache flag, breaker, key alignment and read-after-write.
- [x] Implement bounded Heatmap previous-close lookups with an optional batch for remaining bare aliases.
- [ ] Verify the Heatmap batch operation count and latency on dev after rollout.
- [ ] Select and implement the evidence-backed Movers fix.
- [ ] Run focused tests and the seven-range contract and latency benchmark.
- [ ] Review before rollout and capture measured results.
