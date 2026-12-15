"""Stage-scoped sliding-window throughput and rate formatting helpers."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass, field


@dataclass
class SlidingRateTracker:
    """Tracks recent throughput using a bounded time window with warmup and stall handling."""

    window_ms: int = 90_000
    min_post_warmup_ms: int = 5_000
    min_span_ms: int = 250
    min_stall_grace_ms: int = 5_000
    started_at_ms: int = 0
    start_count: int = 0
    _samples: deque[tuple[int, int]] = field(default_factory=deque)
    _pruned: bool = False

    def reset(self, now_ms: int, count: int = 0) -> None:
        self.started_at_ms = max(0, int(now_ms))
        self.start_count = max(0, int(count))
        self._samples.clear()
        self._pruned = False

    def ensure_started(self, now_ms: int, count: int = 0) -> None:
        if self.started_at_ms == 0:
            self.reset(now_ms, count)

    def record(self, now_ms: int, count: int) -> None:
        ts = max(0, int(now_ms))
        cnt = max(0, int(count))
        if self.started_at_ms == 0:
            self.started_at_ms = ts
            self.start_count = 0

        if self._samples:
            last_ts, last_cnt = self._samples[-1]
            if cnt < last_cnt:
                self.reset(ts, cnt)
                return
            if cnt == last_cnt:
                return
            ts = max(ts, last_ts)
            if ts == last_ts:
                self._samples[-1] = (ts, cnt)
            else:
                self._samples.append((ts, cnt))
        else:
            if cnt <= self.start_count:
                return
            ts = max(ts, self.started_at_ms)
            self._samples.append((ts, cnt))

        cutoff = ts - self.window_ms
        while len(self._samples) > 2 and self._samples[1][0] <= cutoff:
            self._samples.popleft()
            self._pruned = True

    def rate(self, now_ms: int, *, running: bool = True) -> float:
        if not self._samples:
            return 0.0

        newest_ts, newest_cnt = self._samples[-1]
        if self._pruned or (
            len(self._samples) >= 3
            and (newest_ts - self._samples[0][0]) >= self.min_post_warmup_ms
        ):
            base_ts, base_cnt = self._samples[0]
        else:
            base_ts, base_cnt = self.started_at_ms, self.start_count

        delta_cnt = newest_cnt - base_cnt
        if delta_cnt <= 0:
            return 0.0

        end_ts = float(newest_ts)
        if running and now_ms > newest_ts:
            if len(self._samples) >= 2:
                avg_gap_ms = (newest_ts - self._samples[0][0]) / float(len(self._samples) - 1)
            else:
                avg_gap_ms = float(max(0, newest_ts - self.started_at_ms))
            grace_ms = max(float(self.min_stall_grace_ms), 2.0 * avg_gap_ms)
            idle_ms = float(now_ms - newest_ts)
            if idle_ms > grace_ms:
                end_ts = float(now_ms) - grace_ms

        span_ms = end_ts - float(base_ts)
        if span_ms < float(self.min_span_ms):
            return 0.0
        return float(delta_cnt) / (span_ms / 1000.0)


def format_rate_value(rate: float) -> float:
    r = max(0.0, float(rate))
    if 0.0 < r < 0.1:
        return round(r, 3)
    return round(r, 2)
