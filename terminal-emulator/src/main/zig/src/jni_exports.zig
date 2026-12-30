const std = @import("std");
const ghostty_log = @import("android_log.zig");
const crash_reporter = @import("crash_reporter.zig");
const ghostty = @import("ghostty");
const core = @import("termux_ghostty.zig");
const renderer_contract = @import("renderer/contract.zig");
const ssh = @import("ssh_native_session.zig");
const ssh_shell_exit = @import("ssh_shell_exit.zig");

/// Route Zig panics (including safety panics in Ghostty core) to the Termux
/// crash log through the native crash reporter instead of only stderr.
pub const panic: type = std.debug.FullPanic(crash_reporter.panic);
// Shared C module (ssh_c): one translated copy, so JNIEnv/JavaVM/etc. passed
// to ssh are the same type here and there.
const c = ssh.c;

// Android Scudo rejects the 8-byte pointers returned by c_allocator's posix_memalign path.
const native_allocator = std.heap.c_allocator;

extern "c" fn pthread_cond_init(cond: *std.c.pthread_cond_t, attr: ?*const anyopaque) c_int;
extern "c" fn pthread_cond_wait(cond: *std.c.pthread_cond_t, mutex: *std.c.pthread_mutex_t) c_int;
extern "c" fn pthread_cond_broadcast(cond: *std.c.pthread_cond_t) c_int;

const jint = c.jint;
const jlong = c.jlong;
const jboolean = c.jboolean;
const jfloat = c.jfloat;

/// Opaque JNI handles are (slot, generation) pairs, never raw pointers.
/// The registry validates stale handles and keeps a session alive until every
/// in-flight JNI call releases its lease, so a concurrent destroy cannot free
/// memory still in use.
const SessionRegistry = struct {
    const Entry = struct {
        generation: u32 = 0,
        active: u32 = 0,
        destroying: bool = false,
        ptr: ?*core.Session = null,
    };

    const Mutex = struct {
        inner: std.c.pthread_mutex_t = .{},

        fn lock(self: *Mutex) void {
            _ = std.c.pthread_mutex_lock(&self.inner);
        }

        fn unlock(self: *Mutex) void {
            _ = std.c.pthread_mutex_unlock(&self.inner);
        }
    };

    mutex: Mutex = .{},
    entries: std.ArrayListUnmanaged(Entry) = .empty,

    fn encode(slot: usize, generation: u32) jlong {
        const raw: u64 = (@as(u64, generation) << 32) | @as(u64, @intCast(slot + 1));
        return @bitCast(raw);
    }

    fn decode(handle: jlong) ?struct { slot: usize, generation: u32 } {
        const raw: u64 = @bitCast(handle);
        const low: u32 = @truncate(raw);
        const generation: u32 = @truncate(raw >> 32);
        if (low == 0 or generation == 0) return null;
        return .{ .slot = low - 1, .generation = generation };
    }

    fn add(self: *SessionRegistry, session: *core.Session) ?jlong {
        self.mutex.lock();
        defer self.mutex.unlock();

        var slot: ?usize = null;
        for (self.entries.items, 0..) |entry, index| {
            if (entry.ptr == null and !entry.destroying and entry.active == 0) {
                slot = index;
                break;
            }
        }
        if (slot == null) {
            const index = self.entries.items.len;
            self.entries.append(native_allocator, .{}) catch return null;
            slot = index;
        }
        const index = slot.?;
        var entry = &self.entries.items[index];
        entry.generation +%= 1;
        if (entry.generation == 0) entry.generation = 1;
        entry.active = 0;
        entry.destroying = false;
        entry.ptr = session;
        return encode(index, entry.generation);
    }

    fn handleForSession(self: *SessionRegistry, session: *core.Session) ?jlong {
        self.mutex.lock();
        defer self.mutex.unlock();
        for (self.entries.items, 0..) |entry, index| {
            if (entry.ptr == session and !entry.destroying and entry.generation != 0) {
                return encode(index, entry.generation);
            }
        }
        return null;
    }

    fn acquire(self: *SessionRegistry, handle: jlong) ?SessionLease {
        const decoded = decode(handle) orelse return null;
        self.mutex.lock();
        defer self.mutex.unlock();
        if (decoded.slot >= self.entries.items.len) return null;
        const entry = &self.entries.items[decoded.slot];
        const session = entry.ptr orelse return null;
        if (entry.destroying or entry.generation != decoded.generation) return null;
        entry.active +%= 1;
        if (entry.active == 0) {
            entry.active -= 1;
            return null;
        }
        return .{
            .session = session,
            .slot = decoded.slot,
            .generation = decoded.generation,
        };
    }

    fn release(self: *SessionRegistry, slot: usize, generation: u32) void {
        self.mutex.lock();
        defer self.mutex.unlock();
        if (slot >= self.entries.items.len) return;
        const entry = &self.entries.items[slot];
        if (entry.generation != generation or entry.active == 0) return;
        entry.active -= 1;
    }

    fn takeForDestroy(self: *SessionRegistry, handle: jlong) ?*core.Session {
        const decoded = decode(handle) orelse return null;
        self.mutex.lock();
        if (decoded.slot >= self.entries.items.len) {
            self.mutex.unlock();
            return null;
        }
        var entry = &self.entries.items[decoded.slot];
        if (entry.generation != decoded.generation or entry.ptr == null or entry.destroying) {
            self.mutex.unlock();
            return null;
        }
        const session = entry.ptr.?;
        entry.destroying = true;
        self.mutex.unlock();

        while (true) {
            self.mutex.lock();
            entry = &self.entries.items[decoded.slot];
            if (entry.active == 0) {
                entry.ptr = null;
                entry.destroying = false;
                self.mutex.unlock();
                return session;
            }
            self.mutex.unlock();
        }
    }
};

const SessionLease = struct {
    session: *core.Session,
    slot: usize,
    generation: u32,

    fn release(self: *SessionLease) void {
        session_registry.release(self.slot, self.generation);
    }
};

var session_registry: SessionRegistry = .{};
var scene_registry: SceneRegistry = .{};

/// S4: maps a session handle to its attached presenter so the UI hot path can
/// acquire/release scene slots without touching the worker session mutex.
const SceneRegistry = struct {
    const Entry = struct {
        session: jlong = 0,
        presenter: ?*ghostty.renderer_bridge.Presenter = null,
        active: u32 = 0,
        removing: bool = false,
        serial: u64 = 0,
    };

    mutex: SessionRegistry.Mutex = .{},
    entries: std.ArrayListUnmanaged(Entry) = .empty,
    next_serial: u64 = 0,
    cond: std.c.pthread_cond_t = std.mem.zeroes(std.c.pthread_cond_t),
    cond_inited: bool = false,

    fn ensureCondLocked(self: *SceneRegistry) void {
        if (!self.cond_inited) {
            _ = pthread_cond_init(&self.cond, null);
            self.cond_inited = true;
        }
    }

    fn add(self: *SceneRegistry, session: jlong, presenter: *ghostty.renderer_bridge.Presenter) bool {
        self.mutex.lock();
        defer self.mutex.unlock();
        self.next_serial +%= 1;
        if (self.next_serial == 0) self.next_serial = 1;
        for (self.entries.items) |*entry| {
            if (entry.presenter == null and !entry.removing) {
                entry.session = session;
                entry.presenter = presenter;
                entry.active = 0;
                entry.removing = false;
                entry.serial = self.next_serial;
                return true;
            }
        }
        self.entries.append(native_allocator, .{
            .session = session,
            .presenter = presenter,
            .serial = self.next_serial,
        }) catch return false;
        return true;
    }

    fn acquire(self: *SceneRegistry, session: jlong) ?struct { index: usize, presenter: *ghostty.renderer_bridge.Presenter } {
        self.mutex.lock();
        defer self.mutex.unlock();
        for (self.entries.items, 0..) |*entry, index| {
            if (entry.session == session and entry.presenter != null and !entry.removing) {
                entry.active +%= 1;
                if (entry.active == 0) {
                    entry.active -= 1;
                    return null;
                }
                return .{ .index = index, .presenter = entry.presenter.? };
            }
        }
        return null;
    }

    fn release(self: *SceneRegistry, index: usize) void {
        self.mutex.lock();
        defer self.mutex.unlock();
        if (index >= self.entries.items.len) return;
        const entry = &self.entries.items[index];
        if (entry.active > 0) entry.active -= 1;
        if (entry.active == 0 and entry.removing and self.cond_inited) {
            _ = pthread_cond_broadcast(&self.cond);
        }
    }

    fn removeForSession(self: *SceneRegistry, session: jlong) void {
        self.mutex.lock();
        defer self.mutex.unlock();
        while (true) {
            var found_index: ?usize = null;
            for (self.entries.items, 0..) |*entry, index| {
                if (entry.session == session and entry.presenter != null) {
                    found_index = index;
                    break;
                }
            }
            const index = found_index orelse return;
            const serial = self.entries.items[index].serial;
            var entry = &self.entries.items[index];
            entry.removing = true;
            while (entry.active != 0) {
                self.ensureCondLocked();
                _ = pthread_cond_wait(&self.cond, &self.mutex.inner);
                entry = &self.entries.items[index];
                if (entry.serial != serial) break;
            }
            if (entry.serial == serial and entry.session == session and entry.presenter != null) {
                entry.presenter = null;
                entry.session = 0;
                entry.removing = false;
            }
        }
    }
};

var scene_notify_mutex: SessionRegistry.Mutex = .{};
var scene_java_vm: ?*c.JavaVM = null;
var scene_native_class: ?c.jclass = null;
var scene_published_mid: c.jmethodID = null;
var scene_dropped_mid: c.jmethodID = null;
var scene_notify_ready: bool = false;

fn sceneInitNotify(env: *c.JNIEnv) bool {
    scene_notify_mutex.lock();
    defer scene_notify_mutex.unlock();
    if (scene_notify_ready) return true;
    var vm: ?*c.JavaVM = null;
    if (env.*.*.GetJavaVM.?(env, &vm) != 0 or vm == null) return false;
    const cls = env.*.*.FindClass.?(env, "com/termux/terminal/GhosttyNative") orelse return false;
    defer env.*.*.DeleteLocalRef.?(env, cls);
    const mid = env.*.*.GetStaticMethodID.?(env, cls, "onNativeScenePublished", "(JIIII)V") orelse return false;
    const dropped_mid = env.*.*.GetStaticMethodID.?(env, cls, "onNativeSceneDropped", "(J)V") orelse return false;
    const global = env.*.*.NewGlobalRef.?(env, cls) orelse return false;
    scene_java_vm = vm;
    scene_native_class = global;
    scene_published_mid = mid;
    scene_dropped_mid = dropped_mid;
    scene_notify_ready = true;
    return true;
}

fn scenePublishedCallback(ctx: ?*anyopaque, damage: ghostty.frame.SceneDamage) void {
    const session: *core.Session = @ptrCast(@alignCast(ctx orelse return));
    const handle = session_registry.handleForSession(session) orelse return;
    const vm = scene_java_vm orelse return;
    const cls = scene_native_class orelse return;
    var jni_env: ?*c.JNIEnv = null;
    if (vm.*.*.AttachCurrentThreadAsDaemon.?(vm, @ptrCast(&jni_env), null) != 0) return;
    const env = jni_env orelse return;
    env.*.*.CallStaticVoidMethod.?(
        env,
        cls,
        scene_published_mid,
        handle,
        @as(c.jint, @intCast(damage.left)),
        @as(c.jint, @intCast(damage.top)),
        @as(c.jint, @intCast(damage.right)),
        @as(c.jint, @intCast(damage.bottom)),
    );
    if (env.*.*.ExceptionCheck.?(env) != 0) {
        env.*.*.ExceptionClear.?(env);
    }
}

fn sceneDroppedCallback(ctx: ?*anyopaque) void {
    const session: *core.Session = @ptrCast(@alignCast(ctx orelse return));
    const handle = session_registry.handleForSession(session) orelse return;
    const vm = scene_java_vm orelse return;
    const cls = scene_native_class orelse return;
    var jni_env: ?*c.JNIEnv = null;
    if (vm.*.*.AttachCurrentThreadAsDaemon.?(vm, @ptrCast(&jni_env), null) != 0) return;
    const env = jni_env orelse return;
    env.*.*.CallStaticVoidMethod.?(env, cls, scene_dropped_mid, handle);
    if (env.*.*.ExceptionCheck.?(env) != 0) {
        env.*.*.ExceptionClear.?(env);
    }
}

fn acquireSession(native_handle: jlong) ?SessionLease {
    return session_registry.acquire(native_handle);
}

const transcript_flag_join_lines: jint = 1;
const transcript_flag_trim: jint = 1 << 1;

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetCrashLogFilePath(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    path: c.jstring,
) void {
    _ = clazz;

    const jni = env orelse {
        crash_reporter.install();
        return;
    };
    if (path == null) {
        crash_reporter.setLogPath(null);
        return;
    }
    const chars = jni.*.*.GetStringUTFChars.?(jni, path, null) orelse {
        crash_reporter.install();
        return;
    };
    defer jni.*.*.ReleaseStringUTFChars.?(jni, path, chars);
    crash_reporter.setLogPath(std.mem.span(chars));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeCreate(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    columns: jint,
    rows: jint,
    transcript_rows: jint,
    cell_width_pixels: jint,
    cell_height_pixels: jint,
) jlong {
    _ = env;
    _ = clazz;

    const session = core.termux_ghostty_session_create(columns, rows, transcript_rows, cell_width_pixels, cell_height_pixels) orelse {
        ghostty_log.err("jni nativeCreate failed cols={} rows={} transcript={} cellWidth={} cellHeight={}", .{ columns, rows, transcript_rows, cell_width_pixels, cell_height_pixels });
        return 0;
    };
    const handle: jlong = session_registry.add(session) orelse {
        core.termux_ghostty_session_destroy(session);
        ghostty_log.err("jni nativeCreate handle registry full", .{});
        return 0;
    };
    ghostty_log.info("jni nativeCreate cols={} rows={} transcript={} cellWidth={} cellHeight={} handle=0x{x}", .{ columns, rows, transcript_rows, cell_width_pixels, cell_height_pixels, @as(u64, @bitCast(handle)) });
    return handle;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeDestroy(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    ghostty_log.info("jni nativeDestroy handle=0x{x}", .{native_handle});
    scene_registry.removeForSession(native_handle);
    const session = session_registry.takeForDestroy(native_handle) orelse {
        ghostty_log.err("jni nativeDestroy invalid or stale handle=0x{x}", .{native_handle});
        return;
    };
    core.termux_ghostty_session_destroy(session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeRendererInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const availability = renderer_contract.availability();
    _ = availability;
    return newJStringFromUtf8(jni, "native-renderer: available (canvas scene)");
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetLayout(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    generation: jlong,
    columns: jint,
    rows: jint,
    text_size_px: jint,
    density: jfloat,
    natural_cell_width_px: jfloat,
    natural_row_height_px: jint,
    ascent_px: jint,
    line_spacing_and_ascent_px: jint,
    view_width_px: jint,
    view_height_px: jint,
    visual_cell_width_px: jfloat,
    visual_row_height_px: jfloat,
    grid_origin_x_px: jfloat,
    grid_origin_y_px: jfloat,
    scale_x: jfloat,
    scale_y: jfloat,
    baseline_offset_px: jfloat,
    stretched: jboolean,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();

    if (generation < 0 or columns <= 0 or rows <= 0 or text_size_px <= 0 or
        natural_row_height_px < 0 or view_width_px <= 0 or view_height_px <= 0)
    {
        return -1;
    }
    const layout: ghostty.renderer_bridge.layout.Layout = .{
        .generation = @intCast(generation),
        .columns = @intCast(columns),
        .rows = @intCast(rows),
        .text_size_px = @intCast(text_size_px),
        .density = density,
        .natural_cell_width_px = natural_cell_width_px,
        .natural_row_height_px = @intCast(natural_row_height_px),
        .ascent_px = ascent_px,
        .line_spacing_and_ascent_px = line_spacing_and_ascent_px,
        .view_width_px = @intCast(view_width_px),
        .view_height_px = @intCast(view_height_px),
        .visual_cell_width_px = visual_cell_width_px,
        .visual_row_height_px = visual_row_height_px,
        .grid_origin_x_px = grid_origin_x_px,
        .grid_origin_y_px = grid_origin_y_px,
        .scale_x = scale_x,
        .scale_y = scale_y,
        .baseline_offset_px = baseline_offset_px,
        .stretched = stretched != 0,
    };
    return core.termux_ghostty_session_set_layout(lease.session, layout);
}

const ParsedFontDescs = struct {
    descs: []ghostty.renderer_bridge.FontDesc = &.{},
    owned_paths: [][]u8 = &.{},

    fn deinit(self: *ParsedFontDescs) void {
        for (self.owned_paths) |p| {
            if (p.len != 0) native_allocator.free(p);
        }
        if (self.owned_paths.len != 0) native_allocator.free(self.owned_paths);
        if (self.descs.len != 0) native_allocator.free(self.descs);
    }
};

const ParseFontError = error{InvalidFonts, OutOfMemory};

fn parseFontDescs(
    jni: *c.JNIEnv,
    paths: c.jobjectArray,
    metadata: c.jintArray,
) ParseFontError!ParsedFontDescs {
    if (paths == null or metadata == null) return error.InvalidFonts;
    const count_i = jni.*.*.GetArrayLength.?(jni, paths);
    if (count_i < 0) return error.InvalidFonts;
    const count: usize = @intCast(count_i);
    const meta_len_i = jni.*.*.GetArrayLength.?(jni, metadata);
    if (meta_len_i < 0) return error.InvalidFonts;
    const meta_len: usize = @intCast(meta_len_i);
    if (meta_len != count * 7) return error.InvalidFonts;

    const meta = native_allocator.alloc(jint, meta_len) catch return error.OutOfMemory;
    defer native_allocator.free(meta);
    if (meta_len > 0) {
        jni.*.*.GetIntArrayRegion.?(jni, metadata, 0, @intCast(meta_len), meta.ptr);
    }

    var result = ParsedFontDescs{};
    result.owned_paths = native_allocator.alloc([]u8, count) catch return error.OutOfMemory;
    errdefer result.deinit();
    for (result.owned_paths) |*p| p.* = &.{};
    result.descs = native_allocator.alloc(ghostty.renderer_bridge.FontDesc, count) catch return error.OutOfMemory;

    for (0..count) |i| {
        const base = i * 7;
        const face_index = meta[base + 0];
        const style_raw = meta[base + 1];
        const fallback_raw = meta[base + 2];
        const order = meta[base + 3];
        const weight = meta[base + 4];
        const italic_raw = meta[base + 5];
        const source_raw = meta[base + 6];
        if (face_index < 0 or order < 0 or weight < 1 or weight > 1000) return error.InvalidFonts;
        if (style_raw < 0 or style_raw > 3) return error.InvalidFonts;
        if (source_raw != 0 and source_raw != 1) return error.InvalidFonts;
        if (fallback_raw != 0 and fallback_raw != 1) return error.InvalidFonts;
        if (italic_raw != 0 and italic_raw != 1) return error.InvalidFonts;

        const obj = jni.*.*.GetObjectArrayElement.?(jni, paths, @intCast(i));
        if (obj == null) return error.InvalidFonts;
        defer jni.*.*.DeleteLocalRef.?(jni, obj);
        const jstr: c.jstring = @ptrCast(obj);
        const chars = jni.*.*.GetStringUTFChars.?(jni, jstr, null);
        defer jni.*.*.ReleaseStringUTFChars.?(jni, jstr, chars);
        const path_slice = std.mem.span(chars);
        if (path_slice.len == 0) return error.InvalidFonts;
        result.owned_paths[i] = native_allocator.dupe(u8, path_slice) catch return error.OutOfMemory;

        result.descs[i] = .{
            .path = result.owned_paths[i],
            .face_index = face_index,
            .style = switch (style_raw) {
                0 => .regular,
                1 => .bold,
                2 => .italic,
                3 => .bold_italic,
                else => unreachable,
            },
            .fallback = fallback_raw != 0,
            .order = order,
            .weight = @intCast(weight),
            .italic = italic_raw != 0,
            .source = if (source_raw == 0) .user else .system,
        };
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetFonts(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    revision: jlong,
    pixel_size: jint,
    paths: c.jobjectArray,
    metadata: c.jintArray,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();

    if (revision < 0 or pixel_size <= 0) return -1;
    var fonts = parseFontDescs(jni, paths, metadata) catch |err| return switch (err) {
        error.InvalidFonts => -1,
        error.OutOfMemory => -2,
    };
    defer fonts.deinit();

    return core.termux_ghostty_session_set_fonts(
        lease.session,
        fonts.descs,
        @intCast(pixel_size),
        @intCast(revision),
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeRendererDebugInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    var buf: [256]u8 = undefined;
    const info = core.termux_ghostty_session_renderer_debug_info(lease.session, &buf);
    return newJStringFromUtf8(jni, info);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetRendererConfig(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    generation: jlong,
    background_alpha: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    if (generation < 0 or background_alpha < 0 or background_alpha > 255) return -1;
    return core.termux_ghostty_session_set_config(
        lease.session,
        @intCast(generation),
        @intCast(background_alpha),
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetPaused(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    paused: jboolean,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_set_paused(lease.session, paused != c.JNI_FALSE);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetCursorBlinkingEnabled(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    enabled: jboolean,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_set_cursor_blinking_enabled(lease.session, enabled != c.JNI_FALSE);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetCursorBlinkState(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    visible: jboolean,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_set_cursor_blink_state(lease.session, visible != c.JNI_FALSE);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeFrameDebugInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    var buf: [256]u8 = undefined;
    const info = core.termux_ghostty_session_frame_debug_info(lease.session, &buf);
    return newJStringFromUtf8(jni, info);
}

fn extractDirectBuffers(
    jni: *c.JNIEnv,
    buffers: c.jobjectArray,
    addrs: *[3]?[*]u8,
    sizes: *[3]usize,
) ?usize {
    if (buffers == null) return null;
    const count_i = jni.*.*.GetArrayLength.?(jni, buffers);
    if (count_i <= 0 or count_i > 3) return null;
    const count: usize = @intCast(count_i);
    for (0..count) |i| {
        const obj = jni.*.*.GetObjectArrayElement.?(jni, buffers, @intCast(i));
        if (obj == null) return null;
        defer jni.*.*.DeleteLocalRef.?(jni, obj);
        const addr = jni.*.*.GetDirectBufferAddress.?(jni, obj) orelse return null;
        const cap = jni.*.*.GetDirectBufferCapacity.?(jni, obj);
        if (cap <= 0) return null;
        addrs[i] = @ptrCast(addr);
        sizes[i] = @intCast(cap);
    }
    return count;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneAttach(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    buffers: c.jobjectArray,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    var addrs: [3]?[*]u8 = .{ null, null, null };
    var sizes: [3]usize = .{ 0, 0, 0 };
    const count = extractDirectBuffers(jni, buffers, &addrs, &sizes) orelse return -1;
    if (!sceneInitNotify(jni)) return -3;

    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    scene_registry.removeForSession(native_handle);
    const rc = core.termux_ghostty_session_set_scene_buffers(lease.session, addrs[0..count], sizes[0..count]);
    if (rc != 0) return rc;
    const presenter = core.termux_ghostty_session_scene_presenter(lease.session) orelse return -2;
    core.termux_ghostty_session_set_scene_notify(
        lease.session,
        @ptrCast(lease.session),
        scenePublishedCallback,
    );
    core.termux_ghostty_session_set_scene_drop_notify(
        lease.session,
        @ptrCast(lease.session),
        sceneDroppedCallback,
    );
    if (!scene_registry.add(native_handle, presenter)) return -2;
    return 0;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneDetach(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    scene_registry.removeForSession(native_handle);
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_set_scene_notify(lease.session, null, null);
    core.termux_ghostty_session_set_scene_drop_notify(lease.session, null, null);
    core.termux_ghostty_session_detach_scene(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeScenePrepareFrame(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return core.termux_ghostty_session_prepare_scene_frame(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneRequestFrame(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return core.termux_ghostty_session_request_scene_frame(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneAcquire(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    const entry = scene_registry.acquire(native_handle) orelse return -1;
    defer scene_registry.release(entry.index);
    return entry.presenter.acquireScene();
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneRelease(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    slot: jint,
) void {
    _ = env;
    _ = clazz;
    const entry = scene_registry.acquire(native_handle) orelse return;
    defer scene_registry.release(entry.index);
    entry.presenter.releaseScene(slot);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneBitmapInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    kind: jint,
    id: jlong,
    generation: jint,
) jlong {
    _ = env;
    _ = clazz;
    const entry = scene_registry.acquire(native_handle) orelse return 0;
    defer scene_registry.release(entry.index);
    const gen_u32: u32 = @bitCast(generation);
    const packed_dims = entry.presenter.bitmapSourceInfo(kind, @bitCast(id), gen_u32);
    return @bitCast(packed_dims);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneCopyBitmap(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    kind: jint,
    id: jlong,
    generation: jint,
    dst_buffer: c.jobject,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    if (dst_buffer == null) return 0;
    const addr = jni.*.*.GetDirectBufferAddress.?(jni, dst_buffer) orelse return 0;
    const cap = jni.*.*.GetDirectBufferCapacity.?(jni, dst_buffer);
    if (cap <= 0) return 0;
    const entry = scene_registry.acquire(native_handle) orelse return 0;
    defer scene_registry.release(entry.index);
    var w: u32 = 0;
    var h: u32 = 0;
    const dst: []u8 = @as([*]u8, @ptrCast(addr))[0..@intCast(cap)];
    const gen_u32: u32 = @bitCast(generation);
    const status = entry.presenter.copyBitmapSource(kind, @bitCast(id), gen_u32, dst, &w, &h);
    if (status == ghostty.renderer_bridge.bitmap_copy_busy) return -1;
    if (status != ghostty.renderer_bridge.bitmap_copy_ok) return 0;
    return @bitCast((@as(u64, w) << 32) | h);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSceneDebugInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    var buf: [1024]u8 = undefined;
    const info = core.termux_ghostty_session_scene_debug_info(lease.session, &buf);
    return newJStringFromUtf8(jni, info);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewAttach(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    buffers: c.jobjectArray,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    var addrs: [3]?[*]u8 = .{ null, null, null };
    var sizes: [3]usize = .{ 0, 0, 0 };
    const count = extractDirectBuffers(jni, buffers, &addrs, &sizes) orelse return -1;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return core.termux_ghostty_session_preview_set_buffers(lease.session, addrs[0..count], sizes[0..count]);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewSetLayout(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    generation: jlong,
    columns: jint,
    rows: jint,
    text_size_px: jint,
    density: jfloat,
    natural_cell_width_px: jfloat,
    natural_row_height_px: jint,
    ascent_px: jint,
    line_spacing_and_ascent_px: jint,
    view_width_px: jint,
    view_height_px: jint,
    visual_cell_width_px: jfloat,
    visual_row_height_px: jfloat,
    grid_origin_x_px: jfloat,
    grid_origin_y_px: jfloat,
    scale_x: jfloat,
    scale_y: jfloat,
    baseline_offset_px: jfloat,
    stretched: jboolean,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    if (generation < 0 or columns <= 0 or rows <= 0 or text_size_px <= 0 or
        natural_row_height_px < 0 or view_width_px <= 0 or view_height_px <= 0)
    {
        return -1;
    }
    const layout: ghostty.renderer_bridge.layout.Layout = .{
        .generation = @intCast(generation),
        .columns = @intCast(columns),
        .rows = @intCast(rows),
        .text_size_px = @intCast(text_size_px),
        .density = density,
        .natural_cell_width_px = natural_cell_width_px,
        .natural_row_height_px = @intCast(natural_row_height_px),
        .ascent_px = ascent_px,
        .line_spacing_and_ascent_px = line_spacing_and_ascent_px,
        .view_width_px = @intCast(view_width_px),
        .view_height_px = @intCast(view_height_px),
        .visual_cell_width_px = visual_cell_width_px,
        .visual_row_height_px = visual_row_height_px,
        .grid_origin_x_px = grid_origin_x_px,
        .grid_origin_y_px = grid_origin_y_px,
        .scale_x = scale_x,
        .scale_y = scale_y,
        .baseline_offset_px = baseline_offset_px,
        .stretched = stretched != 0,
    };
    return core.termux_ghostty_session_preview_set_layout(lease.session, layout);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewSetFonts(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    revision: jlong,
    pixel_size: jint,
    paths: c.jobjectArray,
    metadata: c.jintArray,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    if (revision < 0 or pixel_size <= 0) return -1;
    var fonts = parseFontDescs(jni, paths, metadata) catch |err| return switch (err) {
        error.InvalidFonts => -1,
        error.OutOfMemory => -2,
    };
    defer fonts.deinit();
    return core.termux_ghostty_session_preview_set_fonts(
        lease.session,
        fonts.descs,
        @intCast(pixel_size),
        @intCast(revision),
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewSetConfig(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    generation: jlong,
    background_alpha: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    if (generation < 0 or background_alpha < 0 or background_alpha > 255) return -1;
    return core.termux_ghostty_session_preview_set_config(
        lease.session,
        @intCast(generation),
        @intCast(background_alpha),
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewRender(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    top_row: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return core.termux_ghostty_session_preview_render(lease.session, top_row);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewRelease(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    slot: jint,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_preview_release(lease.session, slot);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewBitmapInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    kind: jint,
    id: jlong,
    generation: jint,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    const gen_u32: u32 = @bitCast(generation);
    return @bitCast(core.termux_ghostty_session_preview_bitmap_info(
        lease.session,
        kind,
        @bitCast(id),
        gen_u32,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewCopyBitmap(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    kind: jint,
    id: jlong,
    generation: jint,
    dst_buffer: c.jobject,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    if (dst_buffer == null) return 0;
    const addr = jni.*.*.GetDirectBufferAddress.?(jni, dst_buffer) orelse return 0;
    const cap = jni.*.*.GetDirectBufferCapacity.?(jni, dst_buffer);
    if (cap <= 0) return 0;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    var w: u32 = 0;
    var h: u32 = 0;
    const dst: []u8 = @as([*]u8, @ptrCast(addr))[0..@intCast(cap)];
    const gen_u32: u32 = @bitCast(generation);
    const status = core.termux_ghostty_session_preview_copy_bitmap(
        lease.session,
        kind,
        @bitCast(id),
        gen_u32,
        dst,
        &w,
        &h,
    );
    if (status == ghostty.renderer_bridge.bitmap_copy_busy) return -1;
    if (status != ghostty.renderer_bridge.bitmap_copy_ok) return 0;
    return @bitCast((@as(u64, w) << 32) | h);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativePreviewDebugInfo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    var buf: [512]u8 = undefined;
    const info = core.termux_ghostty_session_preview_debug_info(lease.session, &buf);
    return newJStringFromUtf8(jni, info);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeReset(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    ghostty_log.debug("jni nativeReset handle=0x{x}", .{native_handle});
    core.termux_ghostty_session_reset(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetColorScheme(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    colors: c.jintArray,
) jint {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();

    const jni = env orelse {
        ghostty_log.err("jni nativeSetColorScheme missing env handle=0x{x}", .{native_handle});
        return -1;
    };
    const handle = lease.session;

    const color_count = jni.*.*.GetArrayLength.?(jni, colors);
    if (color_count < 259) {
        ghostty_log.err("jni nativeSetColorScheme invalid color count handle=0x{x} count={}", .{ native_handle, color_count });
        return -1;
    }

    var color_buffer: [259]jint = undefined;
    jni.*.*.GetIntArrayRegion.?(jni, colors, 0, 259, &color_buffer);
    const colors_ptr: [*]const i32 = @ptrCast(color_buffer[0..].ptr);
    return @intCast(core.termux_ghostty_session_set_color_scheme(handle, colors_ptr, color_buffer.len));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeResize(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    columns: jint,
    rows: jint,
    cell_width_pixels: jint,
    cell_height_pixels: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    const result = core.termux_ghostty_session_resize(lease.session, columns, rows, cell_width_pixels, cell_height_pixels);
    if (result != 0) {
        ghostty_log.err("jni nativeResize failed handle=0x{x} cols={} rows={} cellWidth={} cellHeight={} result={}", .{ native_handle, columns, rows, cell_width_pixels, cell_height_pixels, result });
    } else {
        ghostty_log.debug("jni nativeResize handle=0x{x} cols={} rows={} cellWidth={} cellHeight={}", .{ native_handle, columns, rows, cell_width_pixels, cell_height_pixels });
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeQueueMouseEvent(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    action: jint,
    button: jint,
    modifiers: jint,
    surface_x: jfloat,
    surface_y: jfloat,
    screen_width_px: jint,
    screen_height_px: jint,
    cell_width_px: jint,
    cell_height_px: jint,
    padding_top_px: jint,
    padding_right_px: jint,
    padding_bottom_px: jint,
    padding_left_px: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();

    const result = core.termux_ghostty_session_queue_mouse_event(
        lease.session,
        action,
        button,
        modifiers,
        surface_x,
        surface_y,
        screen_width_px,
        screen_height_px,
        cell_width_px,
        cell_height_px,
        padding_top_px,
        padding_right_px,
        padding_bottom_px,
        padding_left_px,
    );
    if (result < 0) {
        ghostty_log.err("jni nativeQueueMouseEvent failed handle=0x{x} action={} button={} result={}", .{ native_handle, action, button, result });
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetFocus(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    focused: jboolean,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_set_focus(
        lease.session,
        focused != c.JNI_FALSE,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeAppend(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    data: c.jbyteArray,
    offset: jint,
    length: jint,
) jint {
    _ = clazz;

    const jni = env orelse return 0;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    const handle = lease.session;
    if (data == null or length <= 0 or offset < 0) {
        return 0;
    }

    const count = std.math.cast(usize, length) orelse return 0;
    const offset_u = std.math.cast(usize, offset) orelse return 0;

    const raw_ptr = jni.*.*.GetPrimitiveArrayCritical.?(jni, data, null) orelse return 0;
    defer jni.*.*.ReleasePrimitiveArrayCritical.?(jni, data, raw_ptr, c.JNI_ABORT);

    const bytes_ptr: [*]const u8 = @ptrCast(raw_ptr);
    const bytes = bytes_ptr[offset_u .. offset_u + count];
    return @intCast(core.termux_ghostty_session_append(handle, bytes.ptr, bytes.len));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCompressionActivity(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @bitCast(core.termux_ghostty_session_compression_activity(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeCompressScrollback(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_compress_scrollback(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeCaptureStateSnapshot(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jbyteArray {
    _ = clazz;
    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    const handle = lease.session;

    var snapshot_len: usize = 0;
    const snapshot = core.termux_ghostty_session_capture_state_snapshot(handle, &snapshot_len) orelse return null;
    defer core.termux_ghostty_session_free_state_snapshot(snapshot, snapshot_len);

    const java_len = std.math.cast(jint, snapshot_len) orelse {
        ghostty_log.err("jni state snapshot too large handle=0x{x} bytes={}", .{ native_handle, snapshot_len });
        return null;
    };
    const result = jni.*.*.NewByteArray.?(jni, java_len) orelse return null;
    jni.*.*.SetByteArrayRegion.?(jni, result, 0, java_len, @ptrCast(snapshot));
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeRestoreStateSnapshot(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    snapshot: c.jbyteArray,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    const handle = lease.session;
    if (snapshot == null) return -1;

    const java_len = jni.*.*.GetArrayLength.?(jni, snapshot);
    const snapshot_len = std.math.cast(usize, java_len) orelse return -1;
    if (snapshot_len == 0) return -1;

    const bytes = native_allocator.alloc(u8, snapshot_len) catch return -1;
    defer native_allocator.free(bytes);
    jni.*.*.GetByteArrayRegion.?(jni, snapshot, 0, java_len, @ptrCast(bytes.ptr));
    return core.termux_ghostty_session_restore_state_snapshot(handle, bytes.ptr, bytes.len);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeDrainPendingOutput(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    buffer: c.jbyteArray,
    offset: jint,
    length: jint,
) jint {
    _ = clazz;

    const jni = env orelse return 0;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    const handle = lease.session;
    if (buffer == null or length <= 0 or offset < 0) {
        return 0;
    }

    const count = std.math.cast(usize, length) orelse return 0;
    const offset_u = std.math.cast(usize, offset) orelse return 0;

    const raw_ptr = jni.*.*.GetPrimitiveArrayCritical.?(jni, buffer, null) orelse return 0;
    defer jni.*.*.ReleasePrimitiveArrayCritical.?(jni, buffer, raw_ptr, 0);

    const bytes_ptr: [*]u8 = @ptrCast(raw_ptr);
    const out = bytes_ptr[offset_u .. offset_u + count];

    const written = core.termux_ghostty_session_drain_pending_output(handle, out.ptr, out.len);
    if (written > 0) {
        ghostty_log.debug("jni nativeDrainPendingOutput handle=0x{x} wrote={}", .{ native_handle, written });
    }
    return @intCast(written);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetViewportTopRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    top_row: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_set_viewport_top_row(lease.session, top_row);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetViewportTopRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_viewport_top_row(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeRequestFullFrameRefresh(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_request_full_frame_refresh(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeInvalidateImagePayload(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    image_id: jint,
    image_generation: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    if (image_id < 0) return;
    core.termux_ghostty_session_invalidate_image_payload(
        lease.session,
        @intCast(image_id),
        @bitCast(image_generation),
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeResetImagePayloads(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_reset_image_payloads(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeAnimationTick(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    now_ms: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    const now: u64 = if (now_ms < 0) 0 else @intCast(now_ms);
    return core.termux_ghostty_session_animation_tick(lease.session, now);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetPromptStartRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_prompt_start_row(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeFillPromptRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    out: c.jintArray,
    capacity: jint,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    const handle = lease.session;
    if (out == null or capacity < 0) return -1;

    const array_length = jni.*.*.GetArrayLength.?(jni, out);
    if (capacity > array_length) return -1;

    const raw_ptr = jni.*.*.GetPrimitiveArrayCritical.?(jni, out, null) orelse return -1;
    defer jni.*.*.ReleasePrimitiveArrayCritical.?(jni, out, raw_ptr, 0);

    const rows: [*]i32 = @ptrCast(@alignCast(raw_ptr));
    const total = core.termux_ghostty_session_fill_prompt_rows(
        handle,
        rows,
        @intCast(capacity),
    );
    return std.math.cast(jint, total) orelse std.math.maxInt(jint);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetPromptRowsGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @bitCast(core.termux_ghostty_session_prompt_rows_generation(
        lease.session,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetPromptLabelText(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    external_row: jint,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    const owned = core.termux_ghostty_session_get_prompt_label_text(
        lease.session,
        external_row,
    ) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeTryPromptClick(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    external_row: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_try_prompt_click(
        lease.session,
        column,
        external_row,
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeScrollToPrompt(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    delta: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_scroll_to_prompt(lease.session, delta);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandExitCode(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_last_command_exit_code(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_last_command_generation(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsCommandRunning(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    return toJBoolean(core.termux_ghostty_session_is_command_running(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCommandStartGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_command_start_generation(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCommandStartTimeMillis(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_command_start_time_millis(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandHadStart(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    return toJBoolean(core.termux_ghostty_session_last_command_had_start(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandLine(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_last_command_line(lease.session) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandError(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_last_command_error(lease.session) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeFillLiveState(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    buffer: c.jobject,
    capacity: jint,
) jint {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();

    const jni = env orelse return -1;
    if (capacity <= 0) return -1;
    const address = jni.*.*.GetDirectBufferAddress.?(jni, buffer) orelse return -1;
    const count = std.math.cast(usize, capacity) orelse return -1;
    const result = core.termux_ghostty_session_fill_live_state(lease.session, @ptrCast(address), count);
    if (result < 0) {
        ghostty_log.err("jni nativeFillLiveState failed handle=0x{x} capacity={} result={}", .{ native_handle, capacity, result });
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeFillViewportLinks(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    buffer: c.jobject,
    capacity: jint,
) jint {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();

    const jni = env orelse {
        ghostty_log.err("jni nativeFillViewportLinks missing env handle=0x{x}", .{native_handle});
        return -1;
    };
    const handle = lease.session;
    if (capacity <= 0) {
        ghostty_log.err("jni nativeFillViewportLinks invalid capacity handle=0x{x} capacity={}", .{ native_handle, capacity });
        return -1;
    }

    const address = jni.*.*.GetDirectBufferAddress.?(jni, buffer) orelse {
        ghostty_log.err("jni nativeFillViewportLinks missing direct buffer address handle=0x{x}", .{native_handle});
        return -1;
    };
    const count = std.math.cast(usize, capacity) orelse return -1;
    const result = core.termux_ghostty_session_fill_viewport_links(handle, @ptrCast(address), count);
    if (result < 0) {
        ghostty_log.err("jni nativeFillViewportLinks failed handle=0x{x} capacity={} result={}", .{ native_handle, capacity, result });
    } else if (result > capacity) {
        ghostty_log.warn("jni nativeFillViewportLinks buffer too small handle=0x{x} required={} capacity={}", .{ native_handle, result, capacity });
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeTitle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_consume_title(lease.session) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeClipboardText(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_consume_clipboard_text(lease.session) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeReportedPwd(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_consume_pwd(lease.session) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeNotificationTitle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned_ptr = core.termux_ghostty_session_consume_notification_title(lease.session) orelse return null;
    const owned_slice = std.mem.span(owned_ptr);
    const owned_sentinel_slice = owned_ptr[0..owned_slice.len :0];
    defer native_allocator.free(owned_sentinel_slice);
    return newJStringFromUtf8(jni, owned_slice);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeNotificationBody(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned_ptr = core.termux_ghostty_session_consume_notification_body(lease.session) orelse return null;
    const owned_slice = std.mem.span(owned_ptr);
    const owned_sentinel_slice = owned_ptr[0..owned_slice.len :0];
    defer native_allocator.free(owned_sentinel_slice);
    return newJStringFromUtf8(jni, owned_slice);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeProgramStatusSnapshot(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned_ptr = core.termux_ghostty_session_program_status_snapshot(lease.session) orelse return null;
    const owned_slice = std.mem.span(owned_ptr);
    const owned_sentinel_slice = owned_ptr[0..owned_slice.len :0];
    defer native_allocator.free(owned_sentinel_slice);
    return newJStringFromUtf8(jni, owned_slice);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeProgramStatusProcessEnded(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_program_status_process_ended(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetProgressState(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_progress_state(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetProgressValue(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_progress_value(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetProgressGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_get_progress_generation(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeClearProgress(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_clear_progress(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetColumns(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_columns(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_rows(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetActiveRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_active_rows(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetActiveTranscriptRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_active_transcript_rows(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetModeBits(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_get_mode_bits(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeClearSynchronizedOutput(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_clear_synchronized_output(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeTakeSynchronizedOutputSet(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    return toJBoolean(core.termux_ghostty_session_take_synchronized_output_set(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_cursor_row(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorCol(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_cursor_col(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorStyle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return core.termux_ghostty_session_get_cursor_style(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetDefaultCursorStyle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    style: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return core.termux_ghostty_session_set_default_cursor_style(lease.session, style);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetDefaultCursorBlink(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    blink: jboolean,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return core.termux_ghostty_session_set_default_cursor_blink(lease.session, blink != 0);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsCursorVisible(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    return toJBoolean(core.termux_ghostty_session_is_cursor_visible(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsReverseVideo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    return toJBoolean(core.termux_ghostty_session_is_reverse_video(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorOverrideColor(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @bitCast(core.termux_ghostty_session_get_cursor_override_color(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsAlternateBufferActive(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    return toJBoolean(core.termux_ghostty_session_is_alternate_buffer_active(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetSelectedText(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    start_column: jint,
    start_row: jint,
    end_column: jint,
    end_row: jint,
    flags: jint,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    _ = flags;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_get_selected_text(
        lease.session,
        start_column,
        start_row,
        end_column,
        end_row,
        false,
    ) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetWordAtLocation(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    row: jint,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_get_word_at_location(lease.session, column, row) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionRevision(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    return @bitCast(core.termux_ghostty_session_selection_revision(lease.session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionPress(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    external_row: jint,
    xpos: f64,
    ypos: f64,
    has_time: jboolean,
    time_nanos: jlong,
    max_distance: f64,
    repeat_interval: jlong,
    behavior0: jint,
    behavior1: jint,
    behavior2: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_selection_press(
        lease.session,
        column,
        external_row,
        xpos,
        ypos,
        has_time != c.JNI_FALSE,
        @bitCast(time_nanos),
        max_distance,
        @bitCast(repeat_interval),
        behavior0,
        behavior1,
        behavior2,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionDrag(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    external_row: jint,
    xpos: f64,
    ypos: f64,
    rectangle: jboolean,
    columns: jint,
    cell_width: jint,
    padding_left: jint,
    screen_height: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_selection_drag(
        lease.session,
        column,
        external_row,
        xpos,
        ypos,
        rectangle != c.JNI_FALSE,
        @intCast(@max(0, columns)),
        @intCast(@max(0, cell_width)),
        @intCast(@max(0, padding_left)),
        @intCast(@max(0, screen_height)),
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionAutoscrollTick(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    viewport_x: jint,
    viewport_y: jint,
    xpos: f64,
    ypos: f64,
    rectangle: jboolean,
    columns: jint,
    cell_width: jint,
    padding_left: jint,
    screen_height: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_selection_autoscroll_tick(
        lease.session,
        @intCast(@max(0, viewport_x)),
        @intCast(@max(0, viewport_y)),
        xpos,
        ypos,
        rectangle != c.JNI_FALSE,
        @intCast(@max(0, columns)),
        @intCast(@max(0, cell_width)),
        @intCast(@max(0, padding_left)),
        @intCast(@max(0, screen_height)),
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionRelease(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    has_pin: jboolean,
    column: jint,
    external_row: jint,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_selection_release(
        lease.session,
        has_pin != c.JNI_FALSE,
        column,
        external_row,
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionClear(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_selection_clear(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionResetGesture(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return;
    defer lease.release();
    core.termux_ghostty_session_selection_reset_gesture(lease.session);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionSetEndpoint(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    which: jint,
    column: jint,
    external_row: jint,
    edge: jint,
) jint {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return -1;
    defer lease.release();
    return @intCast(core.termux_ghostty_session_selection_set_endpoint(
        lease.session,
        which,
        column,
        external_row,
        edge,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionFormat(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    flags: jint,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();
    const owned = core.termux_ghostty_session_selection_format(
        lease.session,
        @bitCast(flags),
    ) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetTranscriptText(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    flags: jint,
) c.jstring {
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return null;
    defer lease.release();

    const jni = env orelse return null;
    const join_lines = (flags & transcript_flag_join_lines) != 0;
    const trim = (flags & transcript_flag_trim) != 0;
    const owned = core.termux_ghostty_session_get_transcript_text(
        lease.session,
        join_lines,
        trim,
    ) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

fn toJBoolean(value: bool) jboolean {
    return if (value) c.JNI_TRUE else c.JNI_FALSE;
}

fn newJStringFromUtf8(env: *c.JNIEnv, utf8: []const u8) c.jstring {
    var units: std.ArrayListUnmanaged(c.jchar) = .empty;
    defer units.deinit(native_allocator);

    var i: usize = 0;
    while (i < utf8.len) {
        const seq_len = std.unicode.utf8ByteSequenceLength(utf8[i]) catch {
            units.append(native_allocator, 0xFFFD) catch return null;
            i += 1;
            continue;
        };
        if (i + seq_len > utf8.len) {
            units.append(native_allocator, 0xFFFD) catch return null;
            break;
        }
        const codepoint = std.unicode.utf8Decode(utf8[i .. i + seq_len]) catch {
            units.append(native_allocator, 0xFFFD) catch return null;
            i += 1;
            continue;
        };
        i += seq_len;

        if (codepoint <= 0xFFFF) {
            units.append(native_allocator, @intCast(codepoint)) catch return null;
            continue;
        }

        const scalar: u32 = codepoint - 0x10000;
        units.append(native_allocator, @intCast(0xD800 + (scalar >> 10))) catch return null;
        units.append(native_allocator, @intCast(0xDC00 + (scalar & 0x3FF))) catch return null;
    }

    return env.*.*.NewString.?(env, if (units.items.len == 0) null else units.items.ptr, @intCast(units.items.len));
}

fn throwJavaRuntimeException(env: *c.JNIEnv, message: []const u8) void {
    const exception_class = env.*.*.FindClass.?(env, "java/lang/IllegalStateException") orelse return;
    defer env.*.*.DeleteLocalRef.?(env, exception_class);
    const message_c = native_allocator.dupeSentinel(u8, message, 0) catch return;
    defer native_allocator.free(message_c);
    _ = env.*.*.ThrowNew.?(env, exception_class, message_c.ptr);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshInit(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    socket_fd: jint,
    username: c.jstring,
    password_or_key: c.jstring,
    is_password: jboolean,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    if (username == null or password_or_key == null) return 0;

    const username_chars = jni.*.*.GetStringUTFChars.?(jni, username, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, username, username_chars);
    const username_slice = std.mem.span(username_chars);

    const pass_key_chars = jni.*.*.GetStringUTFChars.?(jni, password_or_key, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, password_or_key, pass_key_chars);
    const pass_key_slice = std.mem.span(pass_key_chars);

    const is_pass = (is_password != c.JNI_FALSE);

    var java_vm: ?*c.JavaVM = null;
    _ = jni.*.*.GetJavaVM.?(jni, &java_vm);

    const session = ssh.SshNativeSession.init(
        native_allocator,
        socket_fd,
        username_slice,
        pass_key_slice,
        is_pass,
        java_vm,
    ) catch |err| {
        ghostty_log.err("nativeSshInit failed: {}", .{err});
        return 0;
    };

    return @intCast(@intFromPtr(session));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStart(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    if (session_handle <= 0) return;
    const session = @as(*ssh.SshNativeSession, @ptrFromInt(@as(usize, @intCast(session_handle))));
    session.start() catch |err| {
        ghostty_log.err("nativeSshStart failed: {}", .{err});
    };
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshIsConnected(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    const session = sshSessionFromHandle(session_handle) orelse return c.JNI_FALSE;
    return toJBoolean(session.running.load(.acquire));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshDeinit(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
) void {
    _ = clazz;
    if (session_handle <= 0) return;
    const session = @as(*ssh.SshNativeSession, @ptrFromInt(@as(usize, @intCast(session_handle))));
    session.deinit(env);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshWrite(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
    data: c.jbyteArray,
    offset: jint,
    length: jint,
) void {
    _ = clazz;
    const jni = env orelse return;
    if (data == null or length <= 0 or offset < 0) return;
    const shell = shellFromHandle(shell_handle) orelse return;

    const count = std.math.cast(usize, length) orelse return;
    const offset_u = std.math.cast(usize, offset) orelse return;

    const raw_ptr = jni.*.*.GetPrimitiveArrayCritical.?(jni, data, null) orelse return;
    defer jni.*.*.ReleasePrimitiveArrayCritical.?(jni, data, raw_ptr, c.JNI_ABORT);

    const bytes_ptr: [*]const u8 = @ptrCast(raw_ptr);
    const bytes = bytes_ptr[offset_u .. offset_u + count];
    shell.writeKeystrokes(bytes);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetKittyKeyboardFlags(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c_int {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return 0;
    defer lease.release();
    const session = lease.session;
    const screens = &session.terminal.screens;
    // OR primary + alternate so kitty is considered active whenever either
    // screen has it (the alternate screen may be created fresh by a full-screen
    // app such as tmux without inheriting the default we push at init).
    var flags: u5 = screens.get(.primary).?.kitty_keyboard.current().int();
    if (screens.get(.alternate)) |alt_screen| {
        flags |= alt_screen.kitty_keyboard.current().int();
    }
    return @intCast(flags);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsKittyKeyboardExplicit(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    var lease = acquireSession(native_handle) orelse return c.JNI_FALSE;
    defer lease.release();
    const session = lease.session;
    return toJBoolean(session.kitty_keyboard_explicit);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeEncodeKey(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    key_code: jint,
    key_modifiers: jint,
    action: jint,
    unshifted_codepoint: jint,
    key_text: c.jbyteArray,
    cursor_application: jboolean,
    keypad_application: jboolean,
    kitty_flags: jint,
) c.jbyteArray {
    _ = clazz;
    const jni = env orelse return null;

    // Copy the key text out before encoding. The array is at most one
    // grapheme (Java builds it from a single codepoint), and a critical
    // section must not span the NewByteArray call below.
    var text_storage: [64]u8 = undefined;
    var text: []const u8 = &.{};
    if (key_text != null) {
        const length = jni.*.*.GetArrayLength.?(jni, key_text);
        if (length < 0 or length > text_storage.len) return null;
        if (length > 0) {
            jni.*.*.GetByteArrayRegion.?(jni, key_text, 0, length, @ptrCast(&text_storage));
        }
        text = text_storage[0..@intCast(length)];
    }

    var buffer: [512]u8 = undefined;
    const written = core.termux_ghostty_encode_key(
        key_code,
        key_modifiers,
        action,
        unshifted_codepoint,
        text,
        cursor_application != c.JNI_FALSE,
        keypad_application != c.JNI_FALSE,
        kitty_flags,
        &buffer,
    );
    if (written < 0) return null;

    const length: jint = @intCast(written);
    const result = jni.*.*.NewByteArray.?(jni, length) orelse return null;
    if (length > 0) {
        jni.*.*.SetByteArrayRegion.?(jni, result, 0, length, @ptrCast(&buffer));
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshSetOutputCallback(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
    callback: c.jobject,
) void {
    _ = clazz;
    const jni = env orelse return;
    const shell = shellFromHandle(shell_handle) orelse return;
    shell.setOutputCallback(jni, callback);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshResize(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
    cols: jint,
    rows: jint,
) void {
    _ = env;
    _ = clazz;
    const shell = shellFromHandle(shell_handle) orelse return;
    shell.resize(cols, rows);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshIsRunning(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    const shell = shellFromHandle(shell_handle) orelse return c.JNI_FALSE;
    return toJBoolean(shell.isRunning());
}

fn shellFromHandle(shell_handle: jlong) ?*ssh.SshNativeSession.ShellChannel {
    if (shell_handle <= 0) return null;
    return @as(*ssh.SshNativeSession.ShellChannel, @ptrFromInt(@as(usize, @intCast(shell_handle))));
}

/// How the remote shell ended, from `ssh_shell_exit.State`: 0 running, 1 exited (see the code), 2 signaled
/// (see the signal name), 3 ended with no exit evidence, 4 transport lost. -1 when the handle is invalid.
/// Valid only while the shell handle is live: the JVM must query before it closes the shell.
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshShellExitState(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    const shell = shellFromHandle(shell_handle) orelse return -1;
    shell.exit_lock.lock();
    defer shell.exit_lock.unlock();
    return @backingInt(shell.exit.state);
}

/// The server's exit status. Meaningful only when the state is 1 (exited).
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshShellExitCode(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    const shell = shellFromHandle(shell_handle) orelse return 0;
    shell.exit_lock.lock();
    defer shell.exit_lock.unlock();
    return shell.exit.code;
}

/// The signal name without SIG, when the state is 2 (signaled). Null otherwise.
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshShellExitSignal(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    shell_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const shell = shellFromHandle(shell_handle) orelse return null;
    var buffer: [ssh_shell_exit.signal_name_capacity + 1]u8 = undefined;
    shell.exit_lock.lock();
    if (shell.exit.state != .signaled) {
        shell.exit_lock.unlock();
        return null;
    }
    const name = shell.exit.signalName();
    @memcpy(buffer[0..name.len], name);
    shell.exit_lock.unlock();
    buffer[name.len] = 0;
    return jni.*.*.NewStringUTF.?(jni, buffer[0..].ptr);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshCloseShell(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    shell_handle: jlong,
) void {
    _ = clazz;
    const session = sshSessionFromHandle(session_handle) orelse return;
    const shell = shellFromHandle(shell_handle) orelse return;
    session.closeShell(shell, env);
}

// --- SSH channel operations (shell, exec, SFTP) ---
// The native loop opens these channels one step at a time. The JVM starts an op, waits with
// bounded timeouts, takes the result, and releases the op.

/// Returned by the start calls when an admission limit is reached. The JVM may retry.
const start_refused_busy: jlong = -1;

/// Start refusals as JNI handles: -1 when busy (retryable), 0 when the session is not running or the input was refused.
fn startFailureHandle(err: ssh.SshNativeSession.StartError) jlong {
    return switch (err) {
        error.TooManyPending => start_refused_busy,
        error.NotRunning, error.InvalidPath, error.OutOfMemory => 0,
    };
}

fn channelOpFromHandle(op_handle: jlong) ?*ssh.SshNativeSession.ChannelOp {
    if (op_handle <= 0) return null;
    return @as(*ssh.SshNativeSession.ChannelOp, @ptrFromInt(@as(usize, @intCast(op_handle))));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStartShell(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    term_type: c.jstring,
    cols: jint,
    rows: jint,
    command: c.jstring,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    const session = sshSessionFromHandle(session_handle) orelse return 0;
    if (term_type == null) return 0;

    const term_chars = jni.*.*.GetStringUTFChars.?(jni, term_type, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, term_type, term_chars);
    const command_chars = if (command != null) jni.*.*.GetStringUTFChars.?(jni, command, null) else null;
    defer if (command_chars) |chars| jni.*.*.ReleaseStringUTFChars.?(jni, command, chars);

    const op = session.openShellOp(
        std.mem.span(term_chars),
        cols,
        rows,
        if (command_chars) |chars| std.mem.span(chars) else null,
    ) catch |err| return startFailureHandle(err);
    return @intCast(@intFromPtr(op));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStartExec(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    command: c.jstring,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    const session = sshSessionFromHandle(session_handle) orelse return 0;
    if (command == null) return 0;

    const chars = jni.*.*.GetStringUTFChars.?(jni, command, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, command, chars);
    const op = session.execOp(std.mem.span(chars)) catch |err| return startFailureHandle(err);
    return @intCast(@intFromPtr(op));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStartSftp(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    const session = sshSessionFromHandle(session_handle) orelse return 0;
    const op = session.sftpOp() catch |err| return startFailureHandle(err);
    return @intCast(@intFromPtr(op));
}

/// Waits up to `timeout_ms`. Returns 1 when the op is done, 2 when an exec command is running and `until_done`
/// is false, 0 while still waiting, and -2 when it failed.
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpAwait(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
    timeout_ms: jint,
    until_done: jboolean,
) jint {
    _ = env;
    _ = clazz;
    const op = channelOpFromHandle(op_handle) orelse return stream_status_failed;
    return op.awaitResult(timeout_ms, until_done != c.JNI_FALSE);
}

/// Moves the shell to the JVM. Returns 0 when there is none to take.
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpTakeShell(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    const op = channelOpFromHandle(op_handle) orelse return 0;
    const shell = op.takeShell() orelse return 0;
    return @intCast(@intFromPtr(shell));
}

/// Moves the SFTP handle to the JVM. Returns 0 when there is none to take.
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpTakeSftp(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    const op = channelOpFromHandle(op_handle) orelse return 0;
    const handle = op.takeSftp() orelse return 0;
    return @intCast(@intFromPtr(handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpExitStatus(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    const op = channelOpFromHandle(op_handle) orelse return -1;
    return op.exitStatus();
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpOutput(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const op = channelOpFromHandle(op_handle) orelse return null;
    op.mutex.lock();
    defer op.mutex.unlock();
    return newJStringFromUtf8(jni, op.stdout.items);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpErrorOutput(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const op = channelOpFromHandle(op_handle) orelse return null;
    op.mutex.lock();
    defer op.mutex.unlock();
    return newJStringFromUtf8(jni, op.stderr.items);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpDetail(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const op = channelOpFromHandle(op_handle) orelse return null;
    var detail: [ssh.SshNativeSession.ChannelOp.detail_capacity + 1]u8 = undefined;
    _ = op.copyDetail(&detail);
    return jni.*.*.NewStringUTF.?(jni, detail[0..].ptr);
}

/// The JVM is done with the op. Releasing an untaken shell or SFTP handle is the loop's job.
pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpRelease(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    op_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    const op = channelOpFromHandle(op_handle) orelse return;
    op.release();
}

// --- SSH Unix-socket streams ---
// Status codes shared with GhosttyNative.java.
//   read:  >0 bytes, 0 nothing arrived in time, -1 EOF or closed, -2 failed
//   write: >=0 bytes accepted, 0 no room in time, -1 closed, -2 failed
//   await: 1 open, 0 still opening, -1 closed, -2 failed
const stream_status_closed: jint = -1;
const stream_status_failed: jint = -2;
const max_stream_path_bytes: jint = 4096;

fn streamFromHandle(stream_handle: jlong) ?*ssh.SshNativeSession.StreamChannel {
    if (stream_handle <= 0) return null;
    return @as(*ssh.SshNativeSession.StreamChannel, @ptrFromInt(@as(usize, @intCast(stream_handle))));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshOpenStreamLocal(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    socket_path: c.jbyteArray,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    const session = sshSessionFromHandle(session_handle) orelse return 0;
    if (socket_path == null) return 0;
    const length = jni.*.*.GetArrayLength.?(jni, socket_path);
    if (length <= 0 or length > max_stream_path_bytes) return 0;

    // Raw UTF-8 bytes. GetStringUTFChars returns modified UTF-8, which turns NUL into C0 80.
    const path = native_allocator.alloc(u8, @intCast(length)) catch return 0;
    defer native_allocator.free(path);
    jni.*.*.GetByteArrayRegion.?(jni, socket_path, 0, length, @ptrCast(path.ptr));

    const stream = session.openStreamLocal(path) catch |err| return startFailureHandle(err);
    return @intCast(@intFromPtr(stream));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamAwaitOpen(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
    timeout_ms: jint,
) jint {
    _ = env;
    _ = clazz;
    const stream = streamFromHandle(stream_handle) orelse return stream_status_failed;
    return stream.awaitOpen(timeout_ms);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamRead(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
    buffer: c.jbyteArray,
    offset: jint,
    length: jint,
    timeout_ms: jint,
) jint {
    _ = clazz;
    const jni = env orelse return stream_status_failed;
    const stream = streamFromHandle(stream_handle) orelse return stream_status_closed;
    if (buffer == null or offset < 0 or length <= 0) return 0;

    // Wait with no JNI array pointer held, then copy what arrived.
    const chunk_bytes = ssh.SshNativeSession.stream_jni_chunk_bytes;
    var chunk: [chunk_bytes]u8 = undefined;
    const capacity: usize = @min(@as(usize, @intCast(length)), chunk_bytes);
    const count = stream.read(chunk[0..capacity], timeout_ms);
    if (count <= 0) return count;
    jni.*.*.SetByteArrayRegion.?(jni, buffer, offset, count, @ptrCast(chunk[0..].ptr));
    return count;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamWrite(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
    data: c.jbyteArray,
    offset: jint,
    length: jint,
    timeout_ms: jint,
) jint {
    _ = clazz;
    const jni = env orelse return stream_status_failed;
    const stream = streamFromHandle(stream_handle) orelse return stream_status_closed;
    if (data == null or offset < 0 or length <= 0) return 0;

    const chunk_bytes = ssh.SshNativeSession.stream_jni_chunk_bytes;
    var chunk: [chunk_bytes]u8 = undefined;
    const count: usize = @min(@as(usize, @intCast(length)), chunk_bytes);
    jni.*.*.GetByteArrayRegion.?(jni, data, offset, @intCast(count), @ptrCast(chunk[0..].ptr));
    return stream.write(chunk[0..count], timeout_ms);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamFlush(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
    timeout_ms: jint,
) jint {
    _ = env;
    _ = clazz;
    const stream = streamFromHandle(stream_handle) orelse return stream_status_closed;
    return stream.flush(timeout_ms);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamClose(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    const stream = streamFromHandle(stream_handle) orelse return;
    stream.close();
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamRelease(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    const stream = streamFromHandle(stream_handle) orelse return;
    stream.release();
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamFailure(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    const stream = streamFromHandle(stream_handle) orelse return 0;
    return stream.failureCode();
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSshStreamDetail(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    stream_handle: jlong,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const stream = streamFromHandle(stream_handle) orelse return null;
    var detail: [ssh.SshNativeSession.StreamChannel.detail_capacity + 1]u8 = undefined;
    _ = stream.copyDetail(&detail);
    return jni.*.*.NewStringUTF.?(jni, detail[0..].ptr);
}

// --- SSH Exec & SFTP Support ---

fn sshSessionFromHandle(session_handle: jlong) ?*ssh.SshNativeSession {
    if (session_handle <= 0) return null;
    return @as(*ssh.SshNativeSession, @ptrFromInt(@as(usize, @intCast(session_handle))));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpClose(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    sftp_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    const session = sshSessionFromHandle(session_handle) orelse return;
    if (sftp_handle <= 0) return;
    session.sftpClose(@ptrFromInt(@as(usize, @intCast(sftp_handle))));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpListFiles(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    sftp_handle: jlong,
    path: c.jstring,
) c.jstring {
    _ = clazz;
    const jni = env orelse return null;
    const session = sshSessionFromHandle(session_handle) orelse return null;
    if (sftp_handle <= 0 or path == null) return null;
    const chars = jni.*.*.GetStringUTFChars.?(jni, path, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, path, chars);
    var output: std.ArrayList(u8) = .empty;
    defer output.deinit(native_allocator);
    const handle: *anyopaque = @ptrFromInt(@as(usize, @intCast(sftp_handle)));
    if (!session.sftpListFiles(handle, std.mem.span(chars), &output)) return null;
    return newJStringFromUtf8(jni, output.items);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpMkdir(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    sftp_handle: jlong,
    path: c.jstring,
    permissions: jint,
) jboolean {
    _ = clazz;
    const jni = env orelse return c.JNI_FALSE;
    const session = sshSessionFromHandle(session_handle) orelse return c.JNI_FALSE;
    if (sftp_handle <= 0 or path == null) return c.JNI_FALSE;
    const chars = jni.*.*.GetStringUTFChars.?(jni, path, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, path, chars);
    const handle: *anyopaque = @ptrFromInt(@as(usize, @intCast(sftp_handle)));
    return if (session.sftpMkdir(handle, std.mem.span(chars), permissions)) c.JNI_TRUE else c.JNI_FALSE;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpDelete(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    sftp_handle: jlong,
    path: c.jstring,
) jboolean {
    _ = clazz;
    const jni = env orelse return c.JNI_FALSE;
    const session = sshSessionFromHandle(session_handle) orelse return c.JNI_FALSE;
    if (sftp_handle <= 0 or path == null) return c.JNI_FALSE;
    const chars = jni.*.*.GetStringUTFChars.?(jni, path, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, path, chars);
    const handle: *anyopaque = @ptrFromInt(@as(usize, @intCast(sftp_handle)));
    return if (session.sftpDelete(handle, std.mem.span(chars))) c.JNI_TRUE else c.JNI_FALSE;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpRename(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    sftp_handle: jlong,
    old_path: c.jstring,
    new_path: c.jstring,
) jboolean {
    _ = clazz;
    const jni = env orelse return c.JNI_FALSE;
    const session = sshSessionFromHandle(session_handle) orelse return c.JNI_FALSE;
    if (sftp_handle <= 0 or old_path == null or new_path == null) return c.JNI_FALSE;
    const old_chars = jni.*.*.GetStringUTFChars.?(jni, old_path, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, old_path, old_chars);
    const new_chars = jni.*.*.GetStringUTFChars.?(jni, new_path, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, new_path, new_chars);
    const handle: *anyopaque = @ptrFromInt(@as(usize, @intCast(sftp_handle)));
    return if (session.sftpRename(handle, std.mem.span(old_chars), std.mem.span(new_chars))) c.JNI_TRUE else c.JNI_FALSE;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpFileOpen(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    sftp_handle: jlong,
    path: c.jstring,
    flags: jint,
    mode: jint,
) jlong {
    _ = clazz;
    const jni = env orelse return 0;
    const session = sshSessionFromHandle(session_handle) orelse return 0;
    if (sftp_handle <= 0 or path == null) return 0;
    const chars = jni.*.*.GetStringUTFChars.?(jni, path, null);
    defer jni.*.*.ReleaseStringUTFChars.?(jni, path, chars);
    const sftp: *anyopaque = @ptrFromInt(@as(usize, @intCast(sftp_handle)));
    const handle = session.sftpFileOpen(sftp, std.mem.span(chars), flags, mode) orelse return 0;
    return @intCast(@intFromPtr(handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpFileClose(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    file_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    const session = sshSessionFromHandle(session_handle) orelse return;
    if (file_handle <= 0) return;
    session.sftpFileClose(@ptrFromInt(@as(usize, @intCast(file_handle))));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpFileRead(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    file_handle: jlong,
    buffer: c.jbyteArray,
    offset: jint,
    length: jint,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    const session = sshSessionFromHandle(session_handle) orelse return -1;
    if (file_handle <= 0 or buffer == null or length <= 0 or offset < 0) return 0;

    const count = std.math.cast(usize, length) orelse return -1;
    const offset_u = std.math.cast(usize, offset) orelse return -1;

    const raw_ptr = jni.*.*.GetPrimitiveArrayCritical.?(jni, buffer, null) orelse return -1;
    defer jni.*.*.ReleasePrimitiveArrayCritical.?(jni, buffer, raw_ptr, 0);

    const bytes_ptr: [*]u8 = @ptrCast(raw_ptr);
    const bytes = bytes_ptr[offset_u .. offset_u + count];

    const file: *anyopaque = @ptrFromInt(@as(usize, @intCast(file_handle)));
    const result = session.sftpFileRead(file, bytes);
    return @intCast(result);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSftpFileWrite(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    session_handle: jlong,
    file_handle: jlong,
    buffer: c.jbyteArray,
    offset: jint,
    length: jint,
) jint {
    _ = clazz;
    const jni = env orelse return -1;
    const session = sshSessionFromHandle(session_handle) orelse return -1;
    if (file_handle <= 0 or buffer == null or length <= 0 or offset < 0) return 0;

    const count = std.math.cast(usize, length) orelse return -1;
    const offset_u = std.math.cast(usize, offset) orelse return -1;

    const raw_ptr = jni.*.*.GetPrimitiveArrayCritical.?(jni, buffer, null) orelse return -1;
    defer jni.*.*.ReleasePrimitiveArrayCritical.?(jni, buffer, raw_ptr, c.JNI_ABORT);

    const bytes_ptr: [*]const u8 = @ptrCast(raw_ptr);
    const bytes = bytes_ptr[offset_u .. offset_u + count];

    const file: *anyopaque = @ptrFromInt(@as(usize, @intCast(file_handle)));
    return @intCast(session.sftpFileWrite(file, bytes));
}
