package com.local.droidhand;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.os.Build;
import android.os.Handler;
import android.os.PersistableBundle;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 剪贴板安全工具：
 * - 统一限制最大 64KB（65536 字符），避免 Binder TransactionTooLargeException；
 * - Android 13+（API 33+）写入敏感标记 EXTRA_IS_SENSITIVE，防止进入输入法/系统剪贴板历史；
 * - 使用单调递增序号 clipboardSeq 保护延时自动清理，防止误清并发新写入内容；
 * - 支持盲贴前备份与延时安全还原/清理（绝不日志输出剪贴板内容）。
 */
final class ClipboardHelper {

    static final int MAX_CLIPBOARD_CHARS = 65536;
    static final long DEFAULT_CLEAR_DELAY_MS = 400L;

    private static final AtomicLong CLIPBOARD_SEQ = new AtomicLong(0L);
    private static final Object CLIPBOARD_LOCK = new Object();

    static final class Backup {
        final long seq;
        final ClipData previousClip;
        final boolean hasBackup;

        Backup(long seq, ClipData previousClip, boolean hasBackup) {
            this.seq = seq;
            this.previousClip = previousClip;
            this.hasBackup = hasBackup;
        }
    }

    private ClipboardHelper() {
    }

    static boolean isTooLarge(String text) {
        return text != null && text.length() > MAX_CLIPBOARD_CHARS;
    }

    static long currentSeq() {
        return CLIPBOARD_SEQ.get();
    }

    static long setSensitiveClipboard(ClipboardManager clipboard, String label, String text) {
        if (clipboard == null) {
            return -1L;
        }
        ClipData clip = buildSensitiveClip(label, text);
        synchronized (CLIPBOARD_LOCK) {
            long seq = CLIPBOARD_SEQ.incrementAndGet();
            clipboard.setPrimaryClip(clip);
            return seq;
        }
    }

    static Backup backupAndSetSensitive(ClipboardManager clipboard, String text) {
        return backupAndSetSensitive(clipboard, "DroidHand", text);
    }

    static Backup backupAndSetSensitive(ClipboardManager clipboard, String label, String text) {
        if (clipboard == null || isTooLarge(text)) {
            return new Backup(-1L, null, false);
        }
        ClipData clip = buildSensitiveClip(label, text);
        synchronized (CLIPBOARD_LOCK) {
            ClipData previous = null;
            boolean hasPrev = false;
            try {
                if (clipboard.hasPrimaryClip()) {
                    previous = clipboard.getPrimaryClip();
                    hasPrev = (previous != null);
                }
            } catch (Throwable ignored) {
                previous = null;
                hasPrev = false;
            }
            long seq = CLIPBOARD_SEQ.incrementAndGet();
            clipboard.setPrimaryClip(clip);
            return new Backup(seq, previous, hasPrev);
        }
    }

    static boolean clearIfUnchanged(ClipboardManager clipboard, long expectedSeq) {
        if (clipboard == null || expectedSeq <= 0L) {
            return false;
        }
        synchronized (CLIPBOARD_LOCK) {
            if (CLIPBOARD_SEQ.get() != expectedSeq) {
                return false;
            }
            CLIPBOARD_SEQ.incrementAndGet();
            return clearPrimaryClipInternal(clipboard);
        }
    }

    static boolean restoreOrClearIfUnchanged(ClipboardManager clipboard, Backup backup) {
        if (backup == null) {
            return false;
        }
        return restoreOrClearIfUnchanged(clipboard, backup.seq,
                backup.hasBackup ? backup.previousClip : null);
    }

    static boolean restoreOrClearIfUnchanged(ClipboardManager clipboard, long expectedSeq,
                                             ClipData previousClip) {
        if (clipboard == null || expectedSeq <= 0L) {
            return false;
        }
        synchronized (CLIPBOARD_LOCK) {
            if (CLIPBOARD_SEQ.get() != expectedSeq) {
                return false;
            }
            CLIPBOARD_SEQ.incrementAndGet();
            if (previousClip != null) {
                try {
                    clipboard.setPrimaryClip(previousClip);
                    return true;
                } catch (Throwable ignored) {
                }
            }
            return clearPrimaryClipInternal(clipboard);
        }
    }

    static boolean restoreOrClearIfUnchanged(ClipboardManager clipboard, long expectedSeq,
                                             String previousText, boolean previousSensitive) {
        if (clipboard == null || expectedSeq <= 0L) {
            return false;
        }
        synchronized (CLIPBOARD_LOCK) {
            if (CLIPBOARD_SEQ.get() != expectedSeq) {
                return false;
            }
            CLIPBOARD_SEQ.incrementAndGet();
            if (previousText != null && !isTooLarge(previousText)) {
                try {
                    ClipData clip = previousSensitive
                            ? buildSensitiveClip("DroidHand", previousText)
                            : ClipData.newPlainText("DroidHand", previousText);
                    clipboard.setPrimaryClip(clip);
                    return true;
                } catch (Throwable ignored) {
                }
            }
            return clearPrimaryClipInternal(clipboard);
        }
    }

    static boolean clearImmediately(ClipboardManager clipboard) {
        if (clipboard == null) {
            return false;
        }
        synchronized (CLIPBOARD_LOCK) {
            CLIPBOARD_SEQ.incrementAndGet();
            return clearPrimaryClipInternal(clipboard);
        }
    }

    static void scheduleClearIfUnchanged(Handler handler, ClipboardManager clipboard, long seq) {
        scheduleClearIfUnchanged(handler, clipboard, seq, DEFAULT_CLEAR_DELAY_MS);
    }

    static void scheduleClearIfUnchanged(Handler handler, ClipboardManager clipboard,
                                         long seq, long delayMs) {
        if (handler == null || clipboard == null || seq <= 0L) {
            return;
        }
        handler.postDelayed(() -> clearIfUnchanged(clipboard, seq), Math.max(0L, delayMs));
    }

    static void scheduleRestoreOrClear(Handler handler, ClipboardManager clipboard, Backup backup) {
        scheduleRestoreOrClear(handler, clipboard, backup, DEFAULT_CLEAR_DELAY_MS);
    }

    static void scheduleRestoreOrClear(Handler handler, ClipboardManager clipboard,
                                       Backup backup, long delayMs) {
        if (handler == null || clipboard == null || backup == null || backup.seq <= 0L) {
            return;
        }
        handler.postDelayed(() -> restoreOrClearIfUnchanged(clipboard, backup),
                Math.max(0L, delayMs));
    }

    static void scheduleRestoreOrClear(Handler handler, ClipboardManager clipboard,
                                       long seq, ClipData previousClip, long delayMs) {
        if (handler == null || clipboard == null || seq <= 0L) {
            return;
        }
        handler.postDelayed(() -> restoreOrClearIfUnchanged(clipboard, seq, previousClip),
                Math.max(0L, delayMs));
    }

    static void scheduleRestoreOrClear(Handler handler, ClipboardManager clipboard,
                                       long seq, String previousText,
                                       boolean previousSensitive, long delayMs) {
        if (handler == null || clipboard == null || seq <= 0L) {
            return;
        }
        handler.postDelayed(
                () -> restoreOrClearIfUnchanged(clipboard, seq, previousText, previousSensitive),
                Math.max(0L, delayMs));
    }

    private static ClipData buildSensitiveClip(String label, String text) {
        String clipLabel = (label == null || label.isEmpty()) ? "DroidHand" : label;
        String clipText = text == null ? "" : text;
        ClipData clip = ClipData.newPlainText(clipLabel, clipText);
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        return clip;
    }

    private static boolean clearPrimaryClipInternal(ClipboardManager clipboard) {
        try {
            clipboard.clearPrimaryClip();
            return true;
        } catch (Throwable ignored) {
        }
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
