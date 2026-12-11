package com.local.droidhand;

import android.os.SystemClock;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 线程安全且可即时中止的树遍历守卫：限制最大深度、最大访问节点数与截止时间。
 * 当调用 cancel()、线程被中断或超时时，throwIfCancelled() / checkAndEnter()
 * 立即抛出 TraversalAbortedException，避免递归继续消耗 Binder 与主线程/工作线程资源。
 */
final class TraversalGuard {

    static final int DEFAULT_MAX_DEPTH = 48;
    static final int DEFAULT_MAX_VISITED = 4000;
    static final int DEFAULT_RAW_MAX_VISITED = 8000;

    static final class TraversalAbortedException extends RuntimeException {
        private final String reason;

        TraversalAbortedException(String reason) {
            super(reason);
            this.reason = reason == null ? "aborted" : reason;
        }

        String getReason() {
            return reason;
        }
    }

    private final int maxDepth;
    private final int maxVisited;
    private final long deadlineMs;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean truncated = new AtomicBoolean(false);
    private final AtomicInteger visited = new AtomicInteger(0);

    /**
     * @param maxDepth   最大允许递归深度（< 0 表示不限制）
     * @param maxVisited 最大允许访问节点数（<= 0 表示不限制）
     * @param deadlineMs 基于 SystemClock.elapsedRealtime() 的截止时间戳（<= 0 表示无超时）
     */
    TraversalGuard(int maxDepth, int maxVisited, long deadlineMs) {
        this.maxDepth = maxDepth;
        this.maxVisited = maxVisited;
        this.deadlineMs = deadlineMs;
    }

    static TraversalGuard withTimeout(int maxDepth, int maxVisited, long timeoutMs) {
        long deadline = timeoutMs > 0L ? SystemClock.elapsedRealtime() + timeoutMs : 0L;
        return new TraversalGuard(maxDepth, maxVisited, deadline);
    }

    static TraversalGuard withDeadline(int maxDepth, int maxVisited, long deadlineElapsedMs) {
        return new TraversalGuard(maxDepth, maxVisited, deadlineElapsedMs);
    }

    void cancel() {
        cancelled.set(true);
    }

    boolean isCancelled() {
        return cancelled.get() || Thread.currentThread().isInterrupted();
    }

    boolean isTimedOut() {
        return deadlineMs > 0L && SystemClock.elapsedRealtime() > deadlineMs;
    }

    boolean isTruncated() {
        return truncated.get();
    }

    int visitedCount() {
        return visited.get();
    }

    int maxDepth() {
        return maxDepth;
    }

    int maxVisited() {
        return maxVisited;
    }

    long remainingMs() {
        if (deadlineMs <= 0L) {
            return Long.MAX_VALUE;
        }
        return Math.max(0L, deadlineMs - SystemClock.elapsedRealtime());
    }

    void throwIfCancelled() {
        if (cancelled.get()) {
            throw new TraversalAbortedException("cancelled");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new TraversalAbortedException("interrupted");
        }
        if (isTimedOut()) {
            throw new TraversalAbortedException("timeout");
        }
    }

    /**
     * 校验取消/超时状态，并尝试进入深度为 {@code depth} 的节点。
     *
     * @return true 表示允许访问该节点；false 表示触达 maxDepth 或 maxVisited 上限（已标记 truncated）。
     * @throws TraversalAbortedException 当遍历被取消、线程中断或超过 deadlineMs 时立即抛出。
     */
    boolean checkAndEnter(int depth) {
        throwIfCancelled();
        if (depth < 0) {
            return false;
        }
        if (maxDepth >= 0 && depth > maxDepth) {
            truncated.set(true);
            return false;
        }
        if (maxVisited > 0) {
            while (true) {
                int current = visited.get();
                if (current >= maxVisited) {
                    truncated.set(true);
                    return false;
                }
                if (visited.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }
        visited.incrementAndGet();
        return true;
    }

    boolean enterNode(int depth) {
        return checkAndEnter(depth);
    }
}
