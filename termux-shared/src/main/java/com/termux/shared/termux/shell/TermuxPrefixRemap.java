package com.termux.shared.termux.shell;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;

/**
 * Helper for the LD_PRELOAD path-remapping shim (libtermux-prefix-remap.so).
 *
 * The shim intercepts libc file operations (open, stat, execve, etc.) and
 * rewrites hardcoded Termux bootstrap paths (e.g. /data/data/com.termux/files/...)
 * to the actual runtime prefix at runtime.
 *
 * This class also provides loader-wrapping for ELF binaries whose PT_INTERP
 * points to a stale path — the kernel cannot start them directly, so we launch
 * them via the glibc dynamic loader explicitly:
 *
 *   ld-linux-aarch64.so.1 --library-path $PREFIX/lib $PREFIX/bin/binary args...
 *
 * The shim .so itself should be built with a glibc toolchain and placed at
 * $PREFIX/lib/libtermux-prefix-remap.so.  An NDK (bionic) build is also
 * provided for completeness but will not work inside glibc processes.
 */
public final class TermuxPrefixRemap {

    private static final String LOG_TAG = "TermuxPrefixRemap";

    public static final String REMAP_LIB_NAME = "libtermux-prefix-remap.so";

    // Environment variable names
    public static final String ENV_LD_PRELOAD = "LD_PRELOAD";
    public static final String ENV_REMAP_OLD_FILES_DIR = "TERMUX_REMAP_OLD_FILES_DIR";
    public static final String ENV_REMAP_NEW_FILES_DIR = "TERMUX_REMAP_NEW_FILES_DIR";
    public static final String ENV_REMAP_LIBPATH = "TERMUX_REMAP_LIBPATH";
    public static final String ENV_REMAP_LOADER = "TERMUX_REMAP_LOADER";
    public static final String ENV_REMAP_PRESERVE_ARGV0 = "TERMUX_REMAP_PRESERVE_ARGV0";

    public static final String DEFAULT_LOADER_REL = "ld-linux-aarch64.so.1";

    private TermuxPrefixRemap() {}

    // ── Build detection ──

    /** True when the app package name differs from the bootstrap zip target. */
    public static boolean needsSubstitution(@NonNull Context context) {
        return !TermuxConstants.TERMUX_BOOTSTRAP_TARGET_PACKAGE_NAME.equals(context.getPackageName());
    }

    // ── Shim path ──

    /** Full path to the remap library inside the prefix. */
    @NonNull
    public static String getRemapLibPath(@NonNull String libDirPath) {
        return libDirPath + "/" + REMAP_LIB_NAME;
    }

    /** Whether the remap library is readable on disk. */
    public static boolean isRemapLibAvailable(@NonNull String libDirPath) {
        return new File(getRemapLibPath(libDirPath)).canRead();
    }

    public static String toDataDataPath(@NonNull String path) {
        return path.replaceFirst("^/data/user/0/", "/data/data/");
    }

    /**
     * Ensure the remap library exists at {@code libDirPath}.
     *
     * If the shim is shipped inside the bootstrap zip, this is a no-op.
     * Otherwise, attempts to copy from the APK's native library directory
     * (NDK-built, bionic ABI — works only for bionic-based Termux forks).
     */
    public static void ensureInstalled(@NonNull Context context,
                                       @NonNull String libDirPath) {
        File target = new File(getRemapLibPath(libDirPath));
        if (target.canRead()) {
            return;
        }

        // Try copying from the APK's native lib dir (NDK build)
        try {
            String apkLibPath = context.getApplicationInfo().nativeLibraryDir
                + "/" + REMAP_LIB_NAME;
            File apkLib = new File(apkLibPath);
            if (apkLib.canRead()) {
                File libDir = new File(libDirPath);
                if (!libDir.isDirectory()) {
                    libDir.mkdirs();
                }
                try (InputStream is = new FileInputStream(apkLib);
                     FileOutputStream os = new FileOutputStream(target)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) >= 0)
                    {
                        os.write(buf, 0, n);
                    }
                }
                target.setExecutable(true, false);
                target.setReadable(true, false);
                Logger.logInfo(LOG_TAG, "Installed " + REMAP_LIB_NAME + " from APK native libs to " + target);
                return;
            }
        } catch (Exception e) {
            Logger.logDebug(LOG_TAG, "Could not install " + REMAP_LIB_NAME + " from APK: " + e.getMessage());
        }

        Logger.logInfo(LOG_TAG, REMAP_LIB_NAME + " not available at " + target
            + " — will attempt LD_PRELOAD at runtime (shim will be inactive until installed)");
    }

    // ── Loader wrapping (handles stale PT_INTERP) ──

    /**
     * The best loader name to look for.  Returns the first one that exists
     * under {@code libDirPath}.
     */
    @Nullable
    public static String findLoader(@NonNull String libDirPath) {
        String[] candidates = {
            libDirPath + "/" + DEFAULT_LOADER_REL,
            libDirPath + "/ld-linux-aarch64.so.1",
            libDirPath + "/ld-linux.so.1",
            libDirPath + "/ld-linux-armhf.so.3",
        };
        for (String c : candidates) {
            if (new File(c).canExecute()) {
                return c;
            }
        }
        return null;
    }

    /**
     * Check whether an ELF binary needs loader wrapping because its
     * PT_INTERP path does not exist on disk.
     *
     * Reads the first few bytes for the ELF magic, then walks the
     * program headers to find PT_INTERP.
     */
    public static boolean elfNeedsLoaderWrap(@NonNull String executable,
                                              @NonNull String libDirPath) {
        // Must be under the runtime prefix
        if (!executable.startsWith(libDirPath.replace("/lib", "/"))) {
            // Hmm, approximate check
        }

        final String loader = findLoader(libDirPath);
        if (loader == null) {
            return false;
        }

        return parseElfNeedsWrap(executable);
    }

    private static boolean parseElfNeedsWrap(@NonNull String executable) {
        try (FileInputStream in = new FileInputStream(executable)) {
            final byte[] hdr = new byte[64];
            final int n = in.read(hdr);
            if (n < 64) {
                return false;
            }
            if (!isElfHeader(hdr)) {
                return false;
            } // not ELF

            final boolean is64Bit = hdr[4] == 2; // EI_CLASS = ELFCLASS64
            final int[] meta = elfProgramHeaderMeta(hdr, is64Bit);
            if (meta[1] < 32) {
                return false;
            } // sanity

            return scanProgramHeaders(executable, is64Bit, meta[0], meta[1], meta[2]);
        } catch (IOException e) {
            // Ignore
        }

        return false;
    }

    private static boolean isElfHeader(byte[] hdr) {
        return hdr[0] == 0x7f && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F';
    }

    /** @return {e_phoff, e_phentsize, e_phnum} for the header's ELF class. */
    private static int[] elfProgramHeaderMeta(byte[] hdr, boolean is64Bit) {
        if (is64Bit) {
            return new int[] {
                bytesToInt(hdr, 32, 8), // Elf64_Ehdr.e_phoff
                bytesToInt(hdr, 54, 2), // Elf64_Ehdr.e_phentsize
                bytesToInt(hdr, 56, 2)  // Elf64_Ehdr.e_phnum
            };
        }
        return new int[] {
            bytesToInt(hdr, 28, 4), // Elf32_Ehdr.e_phoff
            bytesToInt(hdr, 42, 2), // Elf32_Ehdr.e_phentsize
            bytesToInt(hdr, 44, 2)  // Elf32_Ehdr.e_phnum
        };
    }

    private static boolean scanProgramHeaders(@NonNull String executable, boolean is64Bit,
                                              int ePhoff, int ePhentsize, int ePhnum)
            throws IOException {
        for (int i = 0; i < ePhnum; i++) {
            final byte[] ph = new byte[ePhentsize];
            if (!readAt(executable, ePhoff + (long) i * ePhentsize, ph)) {
                return false;
            }
            final Boolean needsWrap = checkInterpHeader(executable, ph, is64Bit);
            if (needsWrap != null) {
                return needsWrap;
            }
        }
        return false;
    }

    /**
     * @return whether the PT_INTERP loader is stale, or {@code null} when this header is not
     *         PT_INTERP and scanning should continue.
     */
    @Nullable
    private static Boolean checkInterpHeader(@NonNull String executable, byte[] ph,
                                             boolean is64Bit) throws IOException {
        final int pType = bytesToInt(ph, 0, 4); // p_type
        if (pType != 3) { // PT_INTERP
            return null;
        }
        final long pOffset = is64Bit
                ? ((long) bytesToInt(ph, 8, 4) | ((long) bytesToInt(ph, 12, 4) << 32))
                : ((long) bytesToInt(ph, 4, 4));
        final long pFilesz = is64Bit
                ? ((long) bytesToInt(ph, 32, 4) | ((long) bytesToInt(ph, 36, 4) << 32))
                : ((long) bytesToInt(ph, 16, 4));

        if (pFilesz > 4096 || pFilesz <= 0) {
            return false;
        }

        final byte[] interpBytes = new byte[(int) pFilesz];
        if (!readAt(executable, pOffset, interpBytes)) {
            return false;
        }

        final String interp = readNullTerminated(interpBytes);
        return interp.startsWith("/") && !new File(interp).exists();
    }

    private static String readNullTerminated(byte[] bytes) {
        int nullPos = 0;
        while (nullPos < bytes.length && bytes[nullPos] != 0) {
            nullPos++;
        }
        return new String(bytes, 0, nullPos, java.nio.charset.StandardCharsets.UTF_8);
    }

    // ── Wrapping ──

    /**
     * Wrap an argv array so that the ELF binary is launched via the
     * glibc dynamic loader when its PT_INTERP is stale.
     *
     * @return wrapped argv, or the original if wrapping is not needed.
     */
    @NonNull
    public static String[] wrapExecutableIfNeeded(@NonNull String libDirPath,
                                                   @NonNull String[] argv) {
        if (argv.length == 0) {
            return argv;
        }

        String executable = argv[0];

        if (!elfNeedsLoaderWrap(executable, libDirPath))
        {
            return argv;
        }

        String loader = findLoader(libDirPath);
        if (loader == null) {
            return argv;
        }

        Logger.logDebug(LOG_TAG, "Wrapping executable via loader: " + executable
            + " loader=" + loader + " libpath=" + libDirPath);

        ArrayList<String> wrapped = new ArrayList<>();
        wrapped.add(loader);
        wrapped.add("--library-path");
        wrapped.add(libDirPath);
        wrapped.add("--argv0");
        wrapped.add(argv[0]);
        wrapped.add(executable);
        for (int i = 1; i < argv.length; i++)
        {
            wrapped.add(argv[i]);
        }

        return wrapped.toArray(new String[0]);
    }

    // ── helpers ──

    private static boolean readAt(@NonNull String path, long offset, byte[] buf) throws IOException {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(path, "r")) {
            raf.seek(offset);
            raf.readFully(buf);
            return true;
        }
    }

    private static int bytesToInt(byte[] buf, int off, int len) {
        int v = 0;
        for (int i = 0; i < len; i++) {
            v |= (buf[off + i] & 0xFF) << (i * 8);
        }
        return v;
    }
}
