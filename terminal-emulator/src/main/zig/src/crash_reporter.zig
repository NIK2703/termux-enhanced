const std = @import("std");

// Native crash reporting for libtermux-ghostty.so.
//
// The Java crash handler only sees Java exceptions. Fatal signals and Zig
// panics kill the whole process before the Java handler can run, so they have
// to be written to the same crash log file from native code. The file is then
// picked up by TermuxCrashUtils.notifyAppCrashFromCrashLogFile() on the next
// app start and shown as a regular crash notification.

const max_path_len = 4096;
const alt_stack_size = 64 * 1024;

extern "c" fn open(path: [*:0]const u8, flags: c_int, mode: c_uint) c_int;
extern "c" fn write(fd: c_int, buf: [*]const u8, count: usize) isize;
fn sysWrite(fd: c_int, buf: [*]const u8, count: usize) isize {
    return write(fd, buf, count);
}
extern "c" fn close(fd: c_int) c_int;
extern "c" fn raise(sig: c_int) c_int;
extern "c" fn getpid() c_int;

var g_path_buf: [max_path_len]u8 = undefined;
var g_path_len: usize = 0;

var g_installed: u8 = 0;
var g_report_claimed: u8 = 0;

var g_alt_stack: [alt_stack_size]u8 align(16) = undefined;

/// Store the Java-side crash log path and install the native crash handlers.
/// The caller passes {@code null} when only installing the handlers.
pub fn setLogPath(path: ?[]const u8) void {
    @atomicStore(usize, &g_path_len, 0, .release);
    if (path) |p| {
        if (p.len > 0 and p.len < max_path_len) {
            @memcpy(g_path_buf[0..p.len], p);
            g_path_buf[p.len] = 0;
            @atomicStore(usize, &g_path_len, p.len, .release);
        }
    }
    install();
}

/// Install alternate signal stack and fatal signal handlers. Safe to call
/// more than once.
pub fn install() void {
    if (@cmpxchgStrong(u8, &g_installed, 0, 1, .acq_rel, .monotonic) != null) {
        return;
    }

    var ss: std.posix.stack_t = .{
        .sp = &g_alt_stack,
        .size = g_alt_stack.len,
        .flags = 0,
    };
    std.posix.sigaltstack(&ss, null) catch {};

    installSignalHandler(.SEGV);
    installSignalHandler(.BUS);
    installSignalHandler(.ILL);
    installSignalHandler(.FPE);
    installSignalHandler(.ABRT);
}

fn installSignalHandler(sig: std.posix.SIG) void {
    var sa: std.posix.Sigaction = .{
        .handler = .{ .sigaction = crashSignalHandler },
        .mask = std.posix.sigemptyset(),
        .flags = std.posix.SA.SIGINFO | std.posix.SA.ONSTACK | std.posix.SA.NODEFER,
    };
    std.posix.sigaction(sig, &sa, null);
}

fn restoreDefaultSignalHandler(sig: std.posix.SIG) void {
    var sa: std.posix.Sigaction = .{
        .handler = .{ .handler = std.posix.SIG.DFL },
        .mask = std.posix.sigemptyset(),
        .flags = 0,
    };
    std.posix.sigaction(sig, &sa, null);
}

fn restoreAllDefaultSignalHandlers() void {
    restoreDefaultSignalHandler(.SEGV);
    restoreDefaultSignalHandler(.BUS);
    restoreDefaultSignalHandler(.ILL);
    restoreDefaultSignalHandler(.FPE);
    restoreDefaultSignalHandler(.ABRT);
}

fn claimReport() bool {
    return @cmpxchgStrong(u8, &g_report_claimed, 0, 1, .acquire, .monotonic) == null;
}

/// Zig panic handler. Replaces the default panic printing for the JNI root
/// module so panics in Ghostty core are written to the Termux crash log.
pub fn panic(msg: []const u8, first_trace_addr: ?usize) noreturn {
    @branchHint(.cold);

    if (claimReport()) {
        writePanicReport(msg, first_trace_addr);
        restoreAllDefaultSignalHandlers();
    }
    std.process.abort();
}

fn crashSignalHandler(
    sig: std.posix.SIG,
    info: *const std.posix.siginfo_t,
    context: ?*anyopaque,
) callconv(.c) void {
    _ = context;

    if (claimReport()) {
        writeSignalReport(sig, info);
    }

    const raw_sig: c_int = @intCast(@intFromEnum(sig));
    restoreDefaultSignalHandler(sig);
    _ = raise(raw_sig);
    std.c._exit(128 + @as(c_int, @intCast(raw_sig)));
}

fn openReportFile() c_int {
    const len = @atomicLoad(usize, &g_path_len, .acquire);
    if (len == 0 or len >= max_path_len) {
        return 2;
    }
    const path: [*:0]const u8 = @ptrCast(&g_path_buf);
    const flags: c_int = @bitCast(std.posix.O{
        .ACCMODE = .WRONLY,
        .CREAT = true,
        .TRUNC = true,
        .CLOEXEC = true,
    });
    const fd = open(path, flags, 0o600);
    if (fd >= 0) {
        return fd;
    }
    return 2;
}

fn writePanicReport(msg: []const u8, first_trace_addr: ?usize) void {
    const fd = openReportFile();
    defer if (fd != 2) {
        _ = close(fd);
    };

    var writer = ReportWriter{ .fd = fd };
    writer.writeHeader();
    writer.writeMessageBlock(msg);

    writer.write("### Native Crash\n\n");
    writer.write("**Crash Type**: `Ghostty native panic`  \n");
    writer.write("**Native Library**: `libtermux-ghostty.so`  \n");
    if (first_trace_addr) |addr| {
        writer.write("**Return Address**: `0x");
        writer.writeHex(addr);
        writer.write("`  \n");
    }
    writer.write("\n");
    writer.flush();
}

fn writeSignalReport(sig: std.posix.SIG, info: *const std.posix.siginfo_t) void {
    const fd = openReportFile();
    defer if (fd != 2) {
        _ = close(fd);
    };

    var writer = ReportWriter{ .fd = fd };
    writer.writeHeader();

    writer.write("**Crash Message**:\n```\nNative crash: ");
    writer.write(signalName(sig));
    writer.write("\n```\n\n");

    writer.write("### Native Crash\n\n");
    writer.write("**Crash Type**: `Ghostty native fatal signal`  \n");
    writer.write("**Crash Signal**: `");
    writer.write(signalName(sig));
    writer.write(" (");
    writer.writeUnsigned(@intFromEnum(sig));
    writer.write(")`  \n");
    writer.write("**Native Library**: `libtermux-ghostty.so signal handler`  \n");
    switch (sig) {
        .SEGV, .BUS, .ILL, .FPE => {
            const addr = @intFromPtr(info.fields.sigfault.addr);
            writer.write("**Fault Address**: `0x");
            writer.writeHex(addr);
            writer.write("`  \n");
        },
        else => {},
    }
    writer.write("\n");
    writer.flush();
}

const ReportWriter = struct {
    fd: c_int,
    buf: [1024]u8 = undefined,
    len: usize = 0,

    fn flush(self: *ReportWriter) void {
        @setRuntimeSafety(false);
        var offset: usize = 0;
        while (offset < self.len) {
            const rc = sysWrite(self.fd, self.buf[offset..].ptr, self.len - offset);
            if (rc > 0) {
                offset += @intCast(rc);
                continue;
            }
            if (rc < 0 and std.posix.errno(rc) == .INTR) {
                continue;
            }
            break;
        }
        self.len = 0;
    }

    fn write(self: *ReportWriter, data: []const u8) void {
        @setRuntimeSafety(false);
        var offset: usize = 0;
        while (offset < data.len) {
            if (self.len == self.buf.len) {
                self.flush();
            }
            const available = self.buf.len - self.len;
            const remaining = data.len - offset;
            const count = if (available < remaining) available else remaining;
            @memcpy(self.buf[self.len..self.len + count], data[offset..offset + count]);
            self.len += count;
            offset += count;
        }
    }

    fn writeUnsigned(self: *ReportWriter, value: u64) void {
        @setRuntimeSafety(false);
        var digits: [20]u8 = undefined;
        var index: usize = digits.len;
        var remaining = value;
        if (remaining == 0) {
            self.write("0");
            return;
        }
        while (remaining > 0 and index > 0) {
            index -= 1;
            digits[index] = @intCast('0' + (remaining % 10));
            remaining /= 10;
        }
        self.write(digits[index..]);
    }

    fn writePaddedUnsigned(self: *ReportWriter, value: u64, width: usize) void {
        @setRuntimeSafety(false);
        var digits: [20]u8 = undefined;
        var index: usize = digits.len;
        var remaining = value;
        while (remaining > 0 and index > 0) {
            index -= 1;
            digits[index] = @intCast('0' + (remaining % 10));
            remaining /= 10;
        }
        const count = digits.len - index;
        if (count < width) {
            var pad = width - count;
            while (pad > 0) : (pad -= 1) {
                self.write("0");
            }
        }
        self.write(digits[index..]);
    }

    fn writeHex(self: *ReportWriter, value: usize) void {
        @setRuntimeSafety(false);
        const hex = "0123456789abcdef";
        var shift: usize = @bitSizeOf(usize);
        while (shift > 0) {
            shift -= 4;
            const nibble: usize = (value >> @intCast(shift)) & 0xf;
            self.write(hex[nibble .. nibble + 1]);
        }
    }

    fn writeHeader(self: *ReportWriter) void {
        self.write("## Crash Details\n\n");
        self.write("**Crash Thread**: `");
        self.write("TermuxGhostty native thread (pid=");
        self.writeUnsigned(@intCast(getpid()));
        self.write(", tid=");
        self.writeUnsigned(@intCast(std.os.linux.gettid()));
        self.write(")`  \n");
        self.write("**Crash Timestamp**: `");
        self.writeUtcTimestamp();
        self.write("`  \n\n");
    }

    fn writeMessageBlock(self: *ReportWriter, msg: []const u8) void {
        self.write("**Crash Message**:\n```\n");
        self.write(msg);
        self.write("\n```\n\n");
    }

    fn writeUtcTimestamp(self: *ReportWriter) void {
        @setRuntimeSafety(false);
        var ts: std.c.timespec = undefined;
        if (std.c.clock_gettime(.REALTIME, &ts) != 0) {
            self.write("unknown");
            return;
        }

        const secs: i64 = @intCast(ts.sec);
        const nanos: i64 = @intCast(ts.nsec);
        const days = @divFloor(secs, 86_400);
        const day_secs = @mod(secs, 86_400);
        const hour = @divTrunc(day_secs, 3_600);
        const minute = @divTrunc(@mod(day_secs, 3_600), 60);
        const second = @mod(day_secs, 60);
        const millis = @divTrunc(nanos, 1_000_000);

        const civil = civilFromDays(days);
        self.writePaddedUnsigned(civil.year, 4);
        self.write("-");
        self.writePaddedUnsigned(civil.month, 2);
        self.write("-");
        self.writePaddedUnsigned(civil.day, 2);
        self.write(" ");
        self.writePaddedUnsigned(@intCast(hour), 2);
        self.write(":");
        self.writePaddedUnsigned(@intCast(minute), 2);
        self.write(":");
        self.writePaddedUnsigned(@intCast(second), 2);
        self.write(".");
        self.writePaddedUnsigned(@intCast(millis), 3);
        self.write(" UTC");
    }
};

const CivilDate = struct {
    year: u64,
    month: u64,
    day: u64,
};

/// Convert days since 1970-01-01 to a proleptic Gregorian UTC date.
fn civilFromDays(days: i64) CivilDate {
    @setRuntimeSafety(false);
    const z = days + 719_468;
    const era = @divFloor(z, 146_097);
    const doe = z - era * 146_097;
    const yoe = @divTrunc(doe - @divTrunc(doe, 1_460) + @divTrunc(doe, 36_524) - @divTrunc(doe, 146_096), 365);
    var year = yoe + era * 400;
    const doy = doe - (365 * yoe + @divTrunc(yoe, 4) - @divTrunc(yoe, 100));
    const mp = @divTrunc(5 * doy + 2, 153);
    const day = doy - @divTrunc(153 * mp + 2, 5) + 1;
    const month = mp + if (mp < 10) @as(i64, 3) else -9;
    if (month <= 2) year += 1;
    return .{
        .year = @intCast(year),
        .month = @intCast(month),
        .day = @intCast(day),
    };
}

fn signalName(sig: std.posix.SIG) []const u8 {
    return switch (sig) {
        .SEGV => "SIGSEGV",
        .BUS => "SIGBUS",
        .ILL => "SIGILL",
        .FPE => "SIGFPE",
        .ABRT => "SIGABRT",
        else => "SIG",
    };
}
