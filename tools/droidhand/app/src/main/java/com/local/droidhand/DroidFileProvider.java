package com.local.droidhand;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 零第三方依赖的只读 ContentProvider，用于向目标应用安全分享文件（/intent/share）。
 * 严格限制：
 * - 仅允许 "r" 只读打开模式（拒绝 "w"/"rw"/"wa"/"wt" 等）。
 * - 严格校验 canonical 路径落在 <filesDir>/shared 或 <cacheDir>/shared 内，拒绝路径穿越与符号链接。
 * - 自动清理超过 1 小时 TTL 或超出 64MB 总上限的旧分享文件；单文件上限 32MB。
 */
public class DroidFileProvider extends ContentProvider {

    public static final String AUTHORITY = "com.local.droidhand.fileprovider";
    public static final String SHARED_SUBDIR = "shared";
    public static final String SEGMENT_FILES = "shared";
    public static final String SEGMENT_CACHE = "cache";
    public static final long MAX_FILE_BYTES = 32L * 1024L * 1024L;
    public static final long MAX_DIR_BYTES = 64L * 1024L * 1024L;
    public static final long TTL_MS = 3600_000L;

    private static final String[] DEFAULT_COLUMNS = {
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = resolveContainedFile(getContext(), uri, false);
        } catch (FileNotFoundException e) {
            return new MatrixCursor(projection != null ? projection : DEFAULT_COLUMNS, 0);
        }

        String[] cols = (projection != null && projection.length > 0) ? projection : DEFAULT_COLUMNS;
        String[] resultCols = new String[cols.length];
        Object[] values = new Object[cols.length];
        int i = 0;
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                resultCols[i] = OpenableColumns.DISPLAY_NAME;
                values[i] = file.getName();
                i++;
            } else if (OpenableColumns.SIZE.equals(col)) {
                resultCols[i] = OpenableColumns.SIZE;
                values[i] = file.length();
                i++;
            }
        }
        String[] finalCols = new String[i];
        Object[] finalValues = new Object[i];
        System.arraycopy(resultCols, 0, finalCols, 0, i);
        System.arraycopy(values, 0, finalValues, 0, i);
        MatrixCursor cursor = new MatrixCursor(finalCols, 1);
        cursor.addRow(finalValues);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        if (uri == null) {
            return "application/octet-stream";
        }
        String name = uri.getLastPathSegment();
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < name.length()) {
                String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (mime != null && !mime.isEmpty()) {
                    return mime;
                }
            }
        }
        return "application/octet-stream";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        enforceReadOnlyMode(mode);
        File file = resolveContainedFile(getContext(), uri, true);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        ParcelFileDescriptor pfd = openFile(uri, mode);
        return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("DroidFileProvider is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("DroidFileProvider is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("DroidFileProvider is read-only");
    }

    static void enforceReadOnlyMode(String mode) {
        if (!"r".equals(mode)) {
            throw new SecurityException("Read-only provider rejects mode: " + mode);
        }
    }

    static File getSharedDir(Context ctx) {
        return new File(ctx.getFilesDir(), SHARED_SUBDIR);
    }

    static File getCacheSharedDir(Context ctx) {
        return new File(ctx.getCacheDir(), SHARED_SUBDIR);
    }

    static File resolveContainedFile(Context ctx, Uri uri, boolean requireExists)
            throws FileNotFoundException {
        if (ctx == null || uri == null) {
            throw new SecurityException("Missing context or URI");
        }
        if (!"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())) {
            throw new SecurityException("Invalid URI authority: " + uri);
        }
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 2) {
            throw new SecurityException("Invalid URI path: " + uri);
        }
        String rootSeg = segments.get(0);
        String fileSeg = segments.get(1);
        if (fileSeg == null || fileSeg.isEmpty()
                || ".".equals(fileSeg) || "..".equals(fileSeg)
                || fileSeg.indexOf('/') >= 0 || fileSeg.indexOf('\\') >= 0
                || fileSeg.indexOf('\0') >= 0) {
            throw new SecurityException("Invalid file segment: " + fileSeg);
        }

        File baseDir;
        if (SEGMENT_FILES.equals(rootSeg)) {
            baseDir = getSharedDir(ctx);
        } else if (SEGMENT_CACHE.equals(rootSeg)) {
            baseDir = getCacheSharedDir(ctx);
        } else {
            throw new SecurityException("Unknown URI root segment: " + rootSeg);
        }

        try {
            File canonicalBase = baseDir.getCanonicalFile();
            File candidate = new File(baseDir, fileSeg);
            if (Files.isSymbolicLink(candidate.toPath())) {
                throw new SecurityException("Symlinks are forbidden: " + fileSeg);
            }
            File canonicalTarget = candidate.getCanonicalFile();
            String basePrefix = canonicalBase.getPath();
            if (!basePrefix.endsWith(File.separator)) {
                basePrefix = basePrefix + File.separator;
            }
            if (!canonicalTarget.getPath().startsWith(basePrefix)) {
                throw new SecurityException("Path escapes shared root");
            }
            if (requireExists) {
                if (!canonicalTarget.exists() || !canonicalTarget.isFile()) {
                    throw new FileNotFoundException("Shared file not found: " + fileSeg);
                }
            } else if (!canonicalTarget.exists() || !canonicalTarget.isFile()) {
                throw new FileNotFoundException("Shared file not found: " + fileSeg);
            }
            return canonicalTarget;
        } catch (FileNotFoundException e) {
            throw e;
        } catch (SecurityException e) {
            throw e;
        } catch (IOException e) {
            throw new SecurityException("Failed to canonicalize path", e);
        }
    }

    public static Uri getUriForFile(Context ctx, File file) throws IOException {
        if (ctx == null || file == null) {
            throw new IllegalArgumentException("Context and file must not be null");
        }
        File canonicalTarget = file.getCanonicalFile();
        if (Files.isSymbolicLink(file.toPath())) {
            throw new SecurityException("Symlinks are forbidden");
        }

        File filesRoot = getSharedDir(ctx).getCanonicalFile();
        String filesPrefix = ensureTrailingSep(filesRoot.getPath());
        if (canonicalTarget.getPath().startsWith(filesPrefix)) {
            String rel = canonicalTarget.getPath().substring(filesPrefix.length());
            if (rel.indexOf('/') >= 0 || rel.indexOf('\\') >= 0) {
                throw new SecurityException("Nested subdirectories are not allowed");
            }
            return new Uri.Builder()
                    .scheme("content")
                    .authority(AUTHORITY)
                    .appendPath(SEGMENT_FILES)
                    .appendPath(rel)
                    .build();
        }

        File cacheRoot = getCacheSharedDir(ctx).getCanonicalFile();
        String cachePrefix = ensureTrailingSep(cacheRoot.getPath());
        if (canonicalTarget.getPath().startsWith(cachePrefix)) {
            String rel = canonicalTarget.getPath().substring(cachePrefix.length());
            if (rel.indexOf('/') >= 0 || rel.indexOf('\\') >= 0) {
                throw new SecurityException("Nested subdirectories are not allowed");
            }
            return new Uri.Builder()
                    .scheme("content")
                    .authority(AUTHORITY)
                    .appendPath(SEGMENT_CACHE)
                    .appendPath(rel)
                    .build();
        }

        throw new SecurityException("File is outside DroidFileProvider shared directories");
    }

    public static Uri prepareSharedFile(Context ctx, String sourcePath, byte[] rawBytes,
                                        String filename) throws IOException {
        if (ctx == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        cleanupSharedDir(ctx);

        File sharedDir = getSharedDir(ctx);
        if (!sharedDir.exists() && !sharedDir.mkdirs()) {
            throw new IOException("Failed to create shared directory");
        }

        String safeName = sanitizeFilename(filename, sourcePath);
        String uniqueName = UUID.randomUUID().toString().substring(0, 8) + "_" + safeName;
        File destFile = new File(sharedDir, uniqueName);

        if (sourcePath != null && !sourcePath.isEmpty()) {
            File src = new File(sourcePath);
            if (Files.isSymbolicLink(src.toPath())) {
                throw new SecurityException("Symlink source file rejected");
            }
            File canonicalSrc = src.getCanonicalFile();
            if (isInsideOwnDataDir(ctx, src, canonicalSrc)) {
                throw new SecurityException("Access to app private dataDir is forbidden");
            }
            if (!canonicalSrc.exists() || !canonicalSrc.isFile()) {
                throw new FileNotFoundException("Source file is not a regular file");
            }
            if (canonicalSrc.length() > MAX_FILE_BYTES) {
                throw new IOException("File exceeds 32MB limit");
            }
            copyBounded(canonicalSrc, destFile, MAX_FILE_BYTES);
        } else if (rawBytes != null) {
            if (rawBytes.length > MAX_FILE_BYTES) {
                throw new IOException("Payload exceeds 32MB limit");
            }
            try (FileOutputStream fos = new FileOutputStream(destFile)) {
                fos.write(rawBytes);
            }
        } else {
            throw new IllegalArgumentException("Either sourcePath or rawBytes is required");
        }

        return getUriForFile(ctx, destFile);
    }

    public static Uri prepareSharedBase64(Context ctx, String base64Data, String filename)
            throws IOException {
        if (base64Data == null || base64Data.isEmpty()) {
            throw new IllegalArgumentException("Empty base64 payload");
        }
        // Quick upper-bound check before decode (~4/3 expansion)
        if (base64Data.length() > (MAX_FILE_BYTES * 4L / 3L) + 1024L) {
            throw new IOException("Base64 payload exceeds 32MB limit");
        }
        byte[] decoded = Base64.decode(base64Data, Base64.DEFAULT);
        return prepareSharedFile(ctx, null, decoded, filename);
    }

    public static void cleanupSharedDir(Context ctx) {
        if (ctx == null) {
            return;
        }
        long now = System.currentTimeMillis();
        cleanupDir(getSharedDir(ctx), now);
        cleanupDir(getCacheSharedDir(ctx), now);
    }

    private static void cleanupDir(File dir, long now) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        List<File> retained = new ArrayList<>();
        long totalBytes = 0L;
        for (File f : files) {
            try {
                if (Files.isSymbolicLink(f.toPath()) || !f.isFile()) {
                    deleteRecursively(f);
                    continue;
                }
                if (now - f.lastModified() > TTL_MS) {
                    f.delete();
                    continue;
                }
                retained.add(f);
                totalBytes += f.length();
            } catch (Throwable ignored) {
            }
        }
        if (totalBytes > MAX_DIR_BYTES) {
            Collections.sort(retained, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            });
            for (File f : retained) {
                if (totalBytes <= MAX_DIR_BYTES) {
                    break;
                }
                long len = f.length();
                if (f.delete()) {
                    totalBytes -= len;
                }
            }
        }
    }

    private static void deleteRecursively(File f) {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        f.delete();
    }

    private static boolean isInsideOwnDataDir(Context ctx, File rawFile, File canonicalFile)
            throws IOException {
        List<File> forbiddenRoots = new ArrayList<>();
        ApplicationInfo info = ctx.getApplicationInfo();
        if (info != null && info.dataDir != null && !info.dataDir.isEmpty()) {
            forbiddenRoots.add(new File(info.dataDir));
        }
        File filesParent = ctx.getFilesDir() != null ? ctx.getFilesDir().getParentFile() : null;
        if (filesParent != null) {
            forbiddenRoots.add(filesParent);
        }
        String pkg = ctx.getPackageName();
        if (pkg != null && !pkg.isEmpty()) {
            forbiddenRoots.add(new File("/data/data/" + pkg));
            forbiddenRoots.add(new File("/data/user_de/0/" + pkg));
        }

        String rawNormalized = rawFile.toPath().toAbsolutePath().normalize().toString();
        String canonicalPath = canonicalFile.getPath();

        for (File root : forbiddenRoots) {
            String rawRoot = root.toPath().toAbsolutePath().normalize().toString();
            if (isSameOrUnder(rawNormalized, rawRoot) || isSameOrUnder(canonicalPath, rawRoot)) {
                return true;
            }
            try {
                String canonicalRoot = root.getCanonicalFile().getPath();
                if (isSameOrUnder(rawNormalized, canonicalRoot)
                        || isSameOrUnder(canonicalPath, canonicalRoot)) {
                    return true;
                }
            } catch (IOException ignored) {
            }
        }
        return false;
    }

    private static boolean isSameOrUnder(String path, String rootPath) {
        if (path == null || rootPath == null || rootPath.isEmpty()) {
            return false;
        }
        return path.equals(rootPath) || path.startsWith(ensureTrailingSep(rootPath));
    }

    private static void copyBounded(File src, File dst, long maxBytes) throws IOException {
        long copied = 0L;
        byte[] buf = new byte[16384];
        boolean success = false;
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                copied += n;
                if (copied > maxBytes) {
                    throw new IOException("File exceeds 32MB limit");
                }
                out.write(buf, 0, n);
            }
            success = true;
        } finally {
            if (!success && dst.exists()) {
                dst.delete();
            }
        }
    }

    private static String sanitizeFilename(String filename, String sourcePath) {
        String candidate = filename;
        if ((candidate == null || candidate.trim().isEmpty()) && sourcePath != null) {
            candidate = new File(sourcePath).getName();
        }
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = "shared.bin";
        }
        candidate = new File(candidate).getName();
        candidate = candidate.replaceAll("[^a-zA-Z0-9._-]", "_");
        while (candidate.startsWith(".")) {
            candidate = candidate.substring(1);
        }
        if (candidate.isEmpty()) {
            candidate = "shared.bin";
        }
        if (candidate.length() > 80) {
            int dot = candidate.lastIndexOf('.');
            if (dot > 0 && candidate.length() - dot <= 12) {
                String ext = candidate.substring(dot);
                candidate = candidate.substring(0, 80 - ext.length()) + ext;
            } else {
                candidate = candidate.substring(0, 80);
            }
        }
        return candidate;
    }

    private static String ensureTrailingSep(String path) {
        return path.endsWith(File.separator) ? path : path + File.separator;
    }
}
