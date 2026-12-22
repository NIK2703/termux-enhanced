const std = @import("std");
const ghostty_log = @import("android_log.zig");
const core = @import("termux_ghostty.zig");
const ssh = @import("ssh_native_session.zig");
const ssh_shell_exit = @import("ssh_shell_exit.zig");
// Shared C module (ssh_c): one translated copy, so JNIEnv/JavaVM/etc. passed
// to ssh are the same type here and there.
const c = ssh.c;

// Android Scudo rejects the 8-byte pointers returned by c_allocator's posix_memalign path.
const native_allocator = std.heap.c_allocator;

const jint = c.jint;
const jlong = c.jlong;
const jboolean = c.jboolean;
const jfloat = c.jfloat;

/// JNI handles are opaque. Preserve every pointer bit, including Android heap
/// tags, instead of range-checking a tagged 64-bit address into a signed long.
fn handleFromPtr(ptr: anytype) jlong {
    const address = @intFromPtr(ptr);
    return if (comptime @bitSizeOf(usize) == @bitSizeOf(jlong))
        @bitCast(address)
    else
        @intCast(address);
}

fn ptrFromHandle(handle: jlong) usize {
    return if (comptime @bitSizeOf(usize) == @bitSizeOf(jlong))
        @bitCast(handle)
    else
        @intCast(handle);
}

const transcript_flag_join_lines: jint = 1;
const transcript_flag_trim: jint = 1 << 1;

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
    const handle: jlong = handleFromPtr(session);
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
    core.termux_ghostty_session_destroy(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeReset(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    ghostty_log.debug("jni nativeReset handle=0x{x}", .{native_handle});
    core.termux_ghostty_session_reset(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSetColorScheme(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    colors: c.jintArray,
) jint {
    _ = clazz;

    const jni = env orelse {
        ghostty_log.err("jni nativeSetColorScheme missing env handle=0x{x}", .{native_handle});
        return -1;
    };
    const handle = sessionFromHandle(native_handle) orelse {
        ghostty_log.err("jni nativeSetColorScheme invalid handle=0x{x}", .{native_handle});
        return -1;
    };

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
    const result = core.termux_ghostty_session_resize(sessionFromHandle(native_handle), columns, rows, cell_width_pixels, cell_height_pixels);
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

    const result = core.termux_ghostty_session_queue_mouse_event(
        sessionFromHandle(native_handle),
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
    return @intCast(core.termux_ghostty_session_set_focus(
        sessionFromHandle(native_handle),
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
    const handle = sessionFromHandle(native_handle) orelse return 0;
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
    return @bitCast(core.termux_ghostty_session_compression_activity(sessionFromHandle(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeCompressScrollback(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_compress_scrollback(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeCaptureStateSnapshot(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jbyteArray {
    _ = clazz;
    const jni = env orelse return null;
    const handle = sessionFromHandle(native_handle) orelse return null;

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
    const handle = sessionFromHandle(native_handle) orelse return -1;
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
    const handle = sessionFromHandle(native_handle) orelse return 0;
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
    return core.termux_ghostty_session_set_viewport_top_row(sessionFromHandle(native_handle), top_row);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetViewportTopRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_viewport_top_row(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeRequestFullSnapshotRefresh(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    core.termux_ghostty_session_request_full_snapshot_refresh(sessionFromHandle(native_handle));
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
    if (image_id < 0) return;
    core.termux_ghostty_session_invalidate_image_payload(
        sessionFromHandle(native_handle),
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
    core.termux_ghostty_session_reset_image_payloads(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeAnimationTick(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    now_ms: jlong,
) jlong {
    _ = env;
    _ = clazz;
    const now: u64 = if (now_ms < 0) 0 else @intCast(now_ms);
    return core.termux_ghostty_session_animation_tick(sessionFromHandle(native_handle), now);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetPromptStartRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_prompt_start_row(sessionFromHandleConst(native_handle));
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
    const handle = sessionFromHandle(native_handle) orelse return -1;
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
    return @intCast(core.termux_ghostty_session_prompt_rows_generation(
        sessionFromHandleConst(native_handle),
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
    const owned = core.termux_ghostty_session_get_prompt_label_text(
        sessionFromHandle(native_handle),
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
    return core.termux_ghostty_session_try_prompt_click(
        sessionFromHandle(native_handle),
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
    return core.termux_ghostty_session_scroll_to_prompt(sessionFromHandle(native_handle), delta);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandExitCode(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_last_command_exit_code(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_last_command_generation(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsCommandRunning(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    return toJBoolean(core.termux_ghostty_session_is_command_running(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCommandStartGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_command_start_generation(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCommandStartTimeMillis(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_command_start_time_millis(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandHadStart(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    return toJBoolean(core.termux_ghostty_session_last_command_had_start(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandLine(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_last_command_line(sessionFromHandle(native_handle)) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetLastCommandError(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_last_command_error(sessionFromHandle(native_handle)) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeFillSnapshotCurrentViewport(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    buffer: c.jobject,
    capacity: jint,
) jint {
    _ = clazz;

    const jni = env orelse {
        ghostty_log.err("jni nativeFillSnapshotCurrentViewport missing env handle=0x{x}", .{native_handle});
        return -1;
    };
    const handle = sessionFromHandle(native_handle) orelse {
        ghostty_log.err("jni nativeFillSnapshotCurrentViewport invalid handle=0x{x}", .{native_handle});
        return -1;
    };
    if (capacity <= 0) {
        ghostty_log.err("jni nativeFillSnapshotCurrentViewport invalid capacity handle=0x{x} capacity={}", .{ native_handle, capacity });
        return -1;
    }

    const address = jni.*.*.GetDirectBufferAddress.?(jni, buffer) orelse {
        ghostty_log.err("jni nativeFillSnapshotCurrentViewport missing direct buffer address handle=0x{x}", .{native_handle});
        return -1;
    };
    const count = std.math.cast(usize, capacity) orelse return -1;
    const result = core.termux_ghostty_session_fill_snapshot_current_viewport(handle, @ptrCast(address), count);
    if (result < 0) {
        ghostty_log.err("jni nativeFillSnapshotCurrentViewport failed handle=0x{x} capacity={} result={}", .{ native_handle, capacity, result });
    } else if (result > capacity) {
        ghostty_log.warn("jni nativeFillSnapshotCurrentViewport buffer too small handle=0x{x} required={} capacity={}", .{ native_handle, result, capacity });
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

    const jni = env orelse {
        ghostty_log.err("jni nativeFillViewportLinks missing env handle=0x{x}", .{native_handle});
        return -1;
    };
    const handle = sessionFromHandle(native_handle) orelse {
        ghostty_log.err("jni nativeFillViewportLinks invalid handle=0x{x}", .{native_handle});
        return -1;
    };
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

pub export fn Java_com_termux_terminal_GhosttyNative_nativeFillSnapshot(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    top_row: jint,
    buffer: c.jobject,
    capacity: jint,
) jint {
    _ = clazz;

    const jni = env orelse {
        ghostty_log.err("jni nativeFillSnapshot missing env handle=0x{x}", .{native_handle});
        return -1;
    };
    const handle = sessionFromHandle(native_handle) orelse {
        ghostty_log.err("jni nativeFillSnapshot invalid handle=0x{x}", .{native_handle});
        return -1;
    };
    if (capacity <= 0) {
        ghostty_log.err("jni nativeFillSnapshot invalid capacity handle=0x{x} capacity={}", .{ native_handle, capacity });
        return -1;
    }

    const address = jni.*.*.GetDirectBufferAddress.?(jni, buffer) orelse {
        ghostty_log.err("jni nativeFillSnapshot missing direct buffer address handle=0x{x}", .{native_handle});
        return -1;
    };
    const count = std.math.cast(usize, capacity) orelse return -1;
    const result = core.termux_ghostty_session_fill_snapshot(handle, top_row, @ptrCast(address), count);
    if (result < 0) {
        ghostty_log.err("jni nativeFillSnapshot failed handle=0x{x} topRow={} capacity={} result={}", .{ native_handle, top_row, capacity, result });
    } else if (result > capacity) {
        ghostty_log.warn("jni nativeFillSnapshot buffer too small handle=0x{x} topRow={} required={} capacity={}", .{ native_handle, top_row, result, capacity });
    }
    return result;
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeTitle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_consume_title(sessionFromHandle(native_handle)) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeClipboardText(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_consume_clipboard_text(sessionFromHandle(native_handle)) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeReportedPwd(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_consume_pwd(sessionFromHandle(native_handle)) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeConsumeNotificationTitle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) c.jstring {
    _ = clazz;

    const jni = env orelse return null;
    const owned_ptr = core.termux_ghostty_session_consume_notification_title(sessionFromHandle(native_handle)) orelse return null;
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

    const jni = env orelse return null;
    const owned_ptr = core.termux_ghostty_session_consume_notification_body(sessionFromHandle(native_handle)) orelse return null;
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

    const jni = env orelse return null;
    const owned_ptr = core.termux_ghostty_session_program_status_snapshot(sessionFromHandle(native_handle)) orelse return null;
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
    core.termux_ghostty_session_program_status_process_ended(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetProgressState(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_progress_state(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetProgressValue(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_progress_value(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetProgressGeneration(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jlong {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_get_progress_generation(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeClearProgress(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    core.termux_ghostty_session_clear_progress(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetColumns(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_columns(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_rows(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetActiveRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_active_rows(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetActiveTranscriptRows(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_active_transcript_rows(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetModeBits(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_get_mode_bits(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeClearSynchronizedOutput(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    core.termux_ghostty_session_clear_synchronized_output(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeTakeSynchronizedOutputSet(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    return toJBoolean(core.termux_ghostty_session_take_synchronized_output_set(sessionFromHandle(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorRow(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_cursor_row(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorCol(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_cursor_col(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorStyle(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return core.termux_ghostty_session_get_cursor_style(sessionFromHandleConst(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsCursorVisible(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    return toJBoolean(core.termux_ghostty_session_is_cursor_visible(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsReverseVideo(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    return toJBoolean(core.termux_ghostty_session_is_reverse_video(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeGetCursorOverrideColor(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return @bitCast(core.termux_ghostty_session_get_cursor_override_color(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeIsAlternateBufferActive(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jboolean {
    _ = env;
    _ = clazz;
    return toJBoolean(core.termux_ghostty_session_is_alternate_buffer_active(sessionFromHandleConst(native_handle)));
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
    _ = flags;

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_get_selected_text(
        sessionFromHandle(native_handle),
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

    const jni = env orelse return null;
    const owned = core.termux_ghostty_session_get_word_at_location(sessionFromHandle(native_handle), column, row) orelse return null;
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
    return @bitCast(core.termux_ghostty_session_selection_revision(sessionFromHandleConst(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionState(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return @bitCast(core.termux_ghostty_session_selection_state(sessionFromHandleConst(native_handle)));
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
    return @intCast(core.termux_ghostty_session_selection_press(
        sessionFromHandle(native_handle),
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
    return @intCast(core.termux_ghostty_session_selection_drag(
        sessionFromHandle(native_handle),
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
    return @intCast(core.termux_ghostty_session_selection_autoscroll_tick(
        sessionFromHandle(native_handle),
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
    core.termux_ghostty_session_selection_release(
        sessionFromHandle(native_handle),
        has_pin != c.JNI_FALSE,
        column,
        external_row,
    );
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionDeepPress(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_selection_deep_press(sessionFromHandle(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionClear(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    core.termux_ghostty_session_selection_clear(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionResetGesture(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) void {
    _ = env;
    _ = clazz;
    core.termux_ghostty_session_selection_reset_gesture(sessionFromHandle(native_handle));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionSelectWord(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    external_row: jint,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_selection_select_word(
        sessionFromHandle(native_handle),
        column,
        external_row,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionSelectLine(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    external_row: jint,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_selection_select_line(
        sessionFromHandle(native_handle),
        column,
        external_row,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionSelectAll(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_selection_select_all(sessionFromHandle(native_handle)));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionSelectOutput(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    column: jint,
    external_row: jint,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_selection_select_output(
        sessionFromHandle(native_handle),
        column,
        external_row,
    ));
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
    return @intCast(core.termux_ghostty_session_selection_set_endpoint(
        sessionFromHandle(native_handle),
        which,
        column,
        external_row,
        edge,
    ));
}

pub export fn Java_com_termux_terminal_GhosttyNative_nativeSelectionAdjust(
    env: ?*c.JNIEnv,
    clazz: c.jclass,
    native_handle: jlong,
    adjustment: jint,
) jint {
    _ = env;
    _ = clazz;
    return @intCast(core.termux_ghostty_session_selection_adjust(
        sessionFromHandle(native_handle),
        adjustment,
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
    const owned = core.termux_ghostty_session_selection_format(
        sessionFromHandle(native_handle),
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

    const jni = env orelse return null;
    const join_lines = (flags & transcript_flag_join_lines) != 0;
    const trim = (flags & transcript_flag_trim) != 0;
    const owned = core.termux_ghostty_session_get_transcript_text(
        sessionFromHandle(native_handle),
        join_lines,
        trim,
    ) orelse return null;
    defer native_allocator.free(owned);
    return newJStringFromUtf8(jni, owned);
}

fn sessionFromHandle(native_handle: jlong) ?*core.Session {
    if (native_handle == 0) {
        return null;
    }
    return @ptrFromInt(ptrFromHandle(native_handle));
}

fn sessionFromHandleConst(native_handle: jlong) ?*const core.Session {
    if (native_handle == 0) {
        return null;
    }
    return @ptrFromInt(ptrFromHandle(native_handle));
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
    const session = sessionFromHandle(native_handle) orelse return 0;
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
    const session = sessionFromHandle(native_handle) orelse return c.JNI_FALSE;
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
