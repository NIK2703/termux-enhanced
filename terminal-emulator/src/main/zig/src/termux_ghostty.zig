const std = @import("std");
const builtin = @import("builtin");
const testing = std.testing;
const ghostty = @import("ghostty");
const ghostty_log = @import("android_log.zig");

// Android Scudo rejects the 8-byte pointers returned by c_allocator's posix_memalign path.
const native_allocator = std.heap.c_allocator;
const state_snapshot_continuation_max_bytes = ghostty.apc.Protocol.maxDefaultBytes();

// Zig's std.Io.Threaded uses the lfs64_abi symbols preadv64/pwritev64 on Android
// (as well as Ghostty's TinyIo positional read path). Bionic only exports those
// symbols starting with API 24, so on API 21-23 dlopen fails with an unresolved
// symbol before any Java code can run. Route the calls through the kernel
// preadv/pwritev syscalls, which are available on all supported Android kernels,
// and report errors through bionic's errno.
fn androidCompatSyscallResult(rc: usize) isize {
    const signed: isize = @bitCast(rc);
    if (signed < 0 and signed >= -4095) {
        std.c._errno().* = @intCast(-signed);
        return -1;
    }
    return signed;
}

fn androidCompatPreadv64(
    fd: c_int,
    iov: [*]const std.posix.iovec,
    iovcnt: c_uint,
    offset: i64,
) callconv(.c) isize {
    const rc = std.os.linux.preadv(fd, iov, @intCast(iovcnt), offset);
    return androidCompatSyscallResult(rc);
}

fn androidCompatPwritev64(
    fd: c_int,
    iov: [*]const std.posix.iovec_const,
    iovcnt: c_uint,
    offset: i64,
) callconv(.c) isize {
    const rc = std.os.linux.pwritev(fd, iov, @intCast(iovcnt), offset);
    return androidCompatSyscallResult(rc);
}

comptime {
    if (builtin.abi.isAndroid()) {
        @export(&androidCompatPreadv64, .{ .name = "preadv64", .linkage = .strong });
        @export(&androidCompatPwritev64, .{ .name = "pwritev64", .linkage = .strong });
    }
}

pub const compression_result_unsupported: i32 = 0;
pub const compression_result_pending: i32 = 1;
pub const compression_result_complete: i32 = 2;

pub const append_result_screen_changed: u32 = 1 << 0;
pub const append_result_cursor_changed: u32 = 1 << 1;
pub const append_result_title_changed: u32 = 1 << 2;
pub const append_result_bell: u32 = 1 << 3;
pub const append_result_clipboard_copy: u32 = 1 << 4;
pub const append_result_colors_changed: u32 = 1 << 5;
pub const append_result_reply_bytes_available: u32 = 1 << 6;
pub const append_result_desktop_notification: u32 = 1 << 7;
pub const append_result_progress: u32 = 1 << 8;
pub const append_result_program_status: u32 = 1 << 9;
pub const append_result_pwd_changed: u32 = 1 << 10;
pub const append_result_command_end: u32 = 1 << 11;
pub const append_result_prompt_rows_changed: u32 = 1 << 12;
pub const append_result_command_start: u32 = 1 << 13;

pub const mode_cursor_keys_application: u32 = 1 << 0;
pub const mode_keypad_application: u32 = 1 << 1;
pub const mode_mouse_tracking: u32 = 1 << 2;
pub const mode_bracketed_paste: u32 = 1 << 3;
pub const mode_mouse_protocol_sgr: u32 = 1 << 4;
pub const mode_alternate_buffer: u32 = 1 << 5;
pub const mode_synchronized_output: u32 = 1 << 6;
pub const mode_cursor_at_prompt: u32 = 1 << 7;
pub const mode_prompt_click: u32 = 1 << 8;

const ProgressState = enum(i32) {
    none = 0,
    set = 1,
    @"error" = 2,
    indeterminate = 3,
    pause = 4,
};

const max_program_records: usize = 256;
// Control characters are rejected from msg, title, id, and app, so these
// bytes can never appear inside a field and the snapshot stays unambiguous.
const program_record_separator: u8 = 0x1e;
const program_field_separator: u8 = 0x1f;

const ProgramRecord = struct {
    id: []u8,
    state: ghostty.osc.program_status.State,
    kind: ?ghostty.osc.program_status.Kind = null,
    progress: ?u8 = null,
    app: ?[]u8 = null,
    title: ?[]u8 = null,
    msg: ?[]u8 = null,
    updated: u64 = 0,
};

fn freeOptionalText(alloc: std.mem.Allocator, text: ?[]u8) void {
    if (text) |value| alloc.free(value);
}

fn programIdIsWithin(candidate: []const u8, target: []const u8) bool {
    if (std.mem.eql(u8, candidate, target)) return true;
    return candidate.len > target.len and
        std.mem.startsWith(u8, candidate, target) and
        candidate[target.len] == '/';
}

const text_style_bold: u16 = 1 << 0;
const text_style_italic: u16 = 1 << 1;
const text_style_underline: u16 = 1 << 2;
const text_style_blink: u16 = 1 << 3;
const text_style_inverse: u16 = 1 << 4;
const text_style_invisible: u16 = 1 << 5;
const text_style_strikethrough: u16 = 1 << 6;
const text_style_dim: u16 = 1 << 8;
const text_style_overline: u16 = 1 << 11;
const text_style_underline_style_shift: u4 = 12;
const text_style_underline_color: u16 = 1 << 15;

const termux_default_foreground: u32 = 256;
const termux_default_background: u32 = 257;
const termux_default_cursor: u32 = 258;
const termux_palette_len: usize = 259;

const selection_default_word_boundaries = [_]u21{ 0, ' ', '\t', '\'', '"', '\u{2502}', '`', '|', ':', ';', ',', '(', ')', '[', ']', '{', '}', '<', '>', '$' };
const selection_format_flag_trim: u32 = 1 << 0;
const selection_format_flag_unwrap: u32 = 1 << 1;

const SelectionSignature = struct {
    present: bool = false,
    rectangle: bool = false,
    start_col: i32 = -1,
    start_row: i32 = -1,
    end_col: i32 = -1,
    end_row: i32 = -1,

    fn eql(a: SelectionSignature, b: SelectionSignature) bool {
        return a.present == b.present and
            a.rectangle == b.rectangle and
            a.start_col == b.start_col and
            a.start_row == b.start_row and
            a.end_col == b.end_col and
            a.end_row == b.end_row;
    }
};
const kitty_image_storage_limit: usize = 64 * 1024 * 1024;

const ImageLayerBelowBackground: u8 = 0;
const ImageLayerBelowText: u8 = 1;
const ImageLayerAboveText: u8 = 2;

const FrameImagePlacement = extern struct {
    image_id: u32,
    placement_id: u32,
    image_generation: u64,
    x: i32,
    y: i32,
    cols: u32,
    rows: u32,
    offset_x: u32,
    offset_y: u32,
    dest_width: u32,
    dest_height: u32,
    source_x: u32,
    source_y: u32,
    source_width: u32,
    source_height: u32,
    image_width: u32,
    image_height: u32,
    pixel_format: u32,
    layer: u8,
    z: i32,
};

/// One decoded Kitty image generation owned by the published-frame path.
/// The cache holds one reference; every frame slot that uses the payload
/// retains its own reference, so an evicted generation stays alive until the
/// last consumer releases it.
const FramePayloadEntry = struct {
    image_id: u32,
    generation: u64,
    payload: *ghostty.frame.ImagePayload,
    delivered: bool = false,
};

const spng_ctx = opaque {};
const SPNG_FMT_RGBA8: c_int = 1;
const spng_ihdr = extern struct {
    width: u32,
    height: u32,
    bit_depth: u8,
    color_type: u8,
    compression_method: u8,
    filter_method: u8,
    interlace_method: u8,
};

extern "c" fn spng_ctx_new(flags: c_int) ?*spng_ctx;
extern "c" fn spng_ctx_free(ctx: ?*spng_ctx) void;
extern "c" fn spng_set_png_buffer(ctx: *spng_ctx, buf: [*]const u8, size: usize) c_int;
extern "c" fn spng_get_ihdr(ctx: *spng_ctx, ihdr: *spng_ihdr) c_int;
extern "c" fn spng_decoded_image_size(ctx: *spng_ctx, fmt: c_int, len: *usize) c_int;
extern "c" fn spng_decode_image(ctx: *spng_ctx, out: [*]u8, len: usize, fmt: c_int, flags: c_int) c_int;

fn decodePngAlloc(alloc: std.mem.Allocator, data: []const u8) ghostty.sys.DecodeError!ghostty.sys.Image {
    const ctx = spng_ctx_new(0) orelse return error.OutOfMemory;
    defer spng_ctx_free(ctx);

    if (spng_set_png_buffer(ctx, data.ptr, data.len) != 0) {
        return error.InvalidData;
    }

    var ihdr: spng_ihdr = undefined;
    if (spng_get_ihdr(ctx, &ihdr) != 0) {
        return error.InvalidData;
    }

    var out_size: usize = 0;
    if (spng_decoded_image_size(ctx, SPNG_FMT_RGBA8, &out_size) != 0) {
        return error.InvalidData;
    }

    const pixels = try alloc.alloc(u8, out_size);
    errdefer alloc.free(pixels);

    if (spng_decode_image(ctx, pixels.ptr, out_size, SPNG_FMT_RGBA8, 0) != 0) {
        return error.InvalidData;
    }

    return .{
        .width = ihdr.width,
        .height = ihdr.height,
        .data = pixels,
    };
}

extern "c" fn uncompress2(
    dest: [*]u8,
    dest_len: *c_ulong,
    source: [*]const u8,
    source_len: *c_ulong,
) c_int;

const z_ok: c_int = 0;
const z_buf_error: c_int = -5;

/// Decode zlib-deflated Kitty raw image data using the zlib library already
/// linked for libspng/SSH. The fork has no Wuffs dependency, so the terminal
/// core calls back here through `ghostty.sys.decode_zlib`.
fn decodeZlibAlloc(
    alloc: std.mem.Allocator,
    data: []const u8,
    max_size: usize,
    size_hint: ?usize,
) ghostty.sys.DecodeError![]u8 {
    if (data.len == 0 or max_size == 0) return error.InvalidData;

    var capacity: usize = if (size_hint) |hint|
        @max(hint, 64)
    else blk: {
        const scaled = std.math.mul(usize, data.len, 4) catch max_size;
        break :blk @max(@min(scaled, max_size), 64);
    };
    if (capacity > max_size) capacity = max_size;

    while (capacity >= 64 or capacity == max_size) {
        const buf = try alloc.alloc(u8, capacity);
        var dest_len: c_ulong = @intCast(capacity);
        var source_len: c_ulong = @intCast(data.len);
        const rc = uncompress2(buf.ptr, &dest_len, data.ptr, &source_len);
        if (rc == z_ok) {
            const out_len: usize = @intCast(dest_len);
            if (out_len == capacity) return buf;
            if (alloc.realloc(buf, out_len)) |shrunk| {
                return shrunk;
            } else |_| {
                const exact = alloc.alloc(u8, out_len) catch {
                    alloc.free(buf);
                    return error.OutOfMemory;
                };
                @memcpy(exact, buf[0..out_len]);
                alloc.free(buf);
                return exact;
            }
        }
        alloc.free(buf);
        if (rc != z_buf_error or capacity >= max_size) return error.InvalidData;
        const doubled = std.math.mul(usize, capacity, 2) catch max_size;
        capacity = @min(doubled, max_size);
    }
    return error.InvalidData;
}
const FNV_OFFSET_BASIS: u64 = 0xcbf29ce484222325;
const FNV_PRIME: u64 = 0x100000001b3;

inline fn mixHash(hash: u64, value: u64) u64 {
    return (hash ^ value) *% FNV_PRIME;
}
const viewport_link_magic: u32 = 0x54474c32;
const viewport_link_header_bytes: usize = @sizeOf(u32) + @sizeOf(i32) + (4 * @sizeOf(u32));
const viewport_link_record_bytes: usize = 7 * @sizeOf(u32);
const viewport_link_flag_skip_underline: u32 = 1 << 0;

/// Fixed-size lightweight live state published to Java without snapshot serialization.
/// Field order matches `TerminalLiveState` on the Java side (native-endian).
const live_state_magic: u32 = 0x544c5331;
const live_state_version: u32 = 1;
const live_state_bytes: usize = (6 * @sizeOf(u32))
    + @sizeOf(u64)
    + (6 * @sizeOf(u32))
    + @sizeOf(u64)
    + (termux_palette_len * @sizeOf(u32));
const live_state_selection_flag_present: u32 = 1 << 0;
const live_state_selection_flag_rectangle: u32 = 1 << 1;
const live_state_selection_flag_reversed: u32 = 1 << 2;
const live_state_selection_flag_has_endpoints: u32 = 1 << 3;
const log_append_summary = false;
const ViewportLinkRecord = struct {
    row: u32,
    start_column: u32,
    end_column_exclusive: u32,
    string_offset: u32,
    string_length: u32,
    flags: u32 = 0,
    underline_color: u32 = 0,
};

const ViewportLinkStringEntry = struct {
    uri: []const u8,
    offset: u32,
};

const ViewportCellLink = struct {
    id: ghostty.size.HyperlinkCountInt,
    uri: []const u8,
};

/// Session-internal mutex. Zig 0.17's std.Io.Mutex requires an Io handle for
/// every lock/unlock; the session threads do not carry one, so wrap the pthread
/// mutex already linked for the SSH implementation. The mutex protects the
/// single Terminal/RenderState/ImageStorage owner against accidental
/// synchronous calls from another JNI/ABI thread. It never leaves the session
/// module and the future scene consumer must not take it.
const Mutex = struct {
    inner: std.c.pthread_mutex_t = .{},

    fn lock(self: *Mutex) void {
        _ = std.c.pthread_mutex_lock(&self.inner);
    }

    fn unlock(self: *Mutex) void {
        _ = std.c.pthread_mutex_unlock(&self.inner);
    }
};

const OwnedFontDesc = struct {
    path: []u8,
    face_index: i32 = 0,
    style: ghostty.renderer_bridge.font_backend.Style = .regular,
    fallback: bool = false,
    order: i32 = 0,
    weight: u16 = 400,
    italic: bool = false,
    source: ghostty.renderer_bridge.font_backend.Source = .system,

    fn fromDesc(self: OwnedFontDesc) ghostty.renderer_bridge.FontDesc {
        return .{
            .path = self.path,
            .face_index = self.face_index,
            .style = self.style,
            .fallback = self.fallback,
            .order = self.order,
            .weight = self.weight,
            .italic = self.italic,
            .source = self.source,
        };
    }
};

/// Independent off-screen preview render context. It owns its own RenderState,
/// font set, glyph atlas, row tiles, Kitty payload cache and scene pool, so a
/// preview never mutates the live viewport, live dirty flags or live presenter.
/// Every entry point runs under the owning Session's mutex.
const PreviewContext = struct {
    alloc: std.mem.Allocator,
    render_state: ghostty.RenderState = .empty,
    scene: ghostty.canvas_layer.SceneState,
    pool: ghostty.canvas_layer.ScenePool = .init(),
    slot: ghostty.frame.FrameSlot = .{},
    payloads: std.ArrayListUnmanaged(*ghostty.frame.ImagePayload) = .empty,
    placements: std.ArrayListUnmanaged(FrameImagePlacement) = .empty,
    layout: ?ghostty.renderer_bridge.layout.Layout = null,
    layout_generation: u64 = 0,
    font_revision: u64 = 0,
    font_pixel_size: u32 = 0,
    config_generation: u64 = 0,
    background_alpha: u8 = 255,
    inventory_generation: u64 = 0,
    last_storage_generation: u64 = 0,
    seq: u64 = 0,
    state_revision: u64 = 0,

    fn init(alloc: std.mem.Allocator) !*PreviewContext {
        const self = try alloc.create(PreviewContext);
        errdefer alloc.destroy(self);
        self.* = .{
            .alloc = alloc,
            .scene = ghostty.canvas_layer.SceneState.init(alloc),
        };
        return self;
    }

    fn deinit(self: *PreviewContext) void {
        self.clearPayloads();
        self.payloads.deinit(self.alloc);
        self.placements.deinit(self.alloc);
        self.slot.deinit(self.alloc);
        self.pool.reset();
        self.scene.deinit();
        self.render_state.deinit(self.alloc);
        self.alloc.destroy(self);
    }

    fn clearPayloads(self: *PreviewContext) void {
        for (self.payloads.items) |payload| ghostty.frame.release(payload);
        self.payloads.clearRetainingCapacity();
    }

    fn findPayload(self: *const PreviewContext, image_id: u32, generation: u64) ?usize {
        const gen32: u32 = @truncate(generation);
        for (self.payloads.items, 0..) |entry, i| {
            if (entry.image_id == image_id and @as(u32, @truncate(entry.generation)) == gen32) return i;
        }
        return null;
    }

    fn rememberPayloads(self: *PreviewContext, frame: *const ghostty.frame.PublishedFrame) !void {
        for (frame.payloads) |payload| {
            if (self.findPayload(payload.image_id, payload.generation) == null) {
                ghostty.frame.retain(payload);
                self.payloads.append(self.alloc, payload) catch |err| {
                    ghostty.frame.release(payload);
                    return err;
                };
            }
        }
        while (self.payloads.items.len > 32) {
            const removed = self.payloads.orderedRemove(0);
            ghostty.frame.release(removed);
        }
    }

    fn preparePayloads(self: *PreviewContext, session: *Session, slot: *ghostty.frame.FrameSlot) !void {
        const active_storage = &session.terminal.screens.active.kitty_images;
        var index: usize = 0;
        while (index < self.payloads.items.len) {
            const entry = self.payloads.items[index];
            var visible = false;
            for (self.placements.items) |placement| {
                if (placement.image_id == entry.image_id and
                    @as(u32, @truncate(placement.image_generation)) ==
                        @as(u32, @truncate(entry.generation)))
                {
                    visible = true;
                    break;
                }
            }
            if (!visible) {
                ghostty.frame.release(entry);
                _ = self.payloads.swapRemove(index);
                continue;
            }
            index += 1;
        }
        for (self.placements.items) |placement| {
            if (self.findPayload(placement.image_id, placement.image_generation) != null) continue;
            const image = active_storage.images.getPtr(placement.image_id) orelse continue;
            if (image.generation != placement.image_generation) continue;
            const payload = (try session.createFramePayload(
                image,
                placement.image_id,
                placement.image_generation,
            )) orelse continue;
            self.payloads.append(self.alloc, payload) catch |err| {
                ghostty.frame.release(payload);
                return err;
            };
        }
        // Keep the preview payload cache bounded the same way as the live
        // presenter: the oldest retained images are evicted once the cap is hit.
        while (self.payloads.items.len > 32) {
            const removed = self.payloads.orderedRemove(0);
            ghostty.frame.release(removed);
        }
        for (self.placements.items) |placement| {
            const entry_index = self.findPayload(placement.image_id, placement.image_generation) orelse continue;
            const payload = self.payloads.items[entry_index];
            var has = false;
            for (slot.payloads.items) |candidate| {
                if (@intFromPtr(candidate) == @intFromPtr(payload)) {
                    has = true;
                    break;
                }
            }
            if (!has) {
                ghostty.frame.retain(payload);
                slot.payloads.append(self.alloc, payload) catch |err| {
                    ghostty.frame.release(payload);
                    return err;
                };
            }
        }
    }

    fn bitmapInfo(self: *const PreviewContext, kind: i32, id: u64, generation: u32) u64 {
        if (kind == ghostty.renderer_bridge.bitmap_kind_atlas) {
            if (id > std.math.maxInt(u32)) return 0;
            if (self.scene.atlas.pagePixels(@intCast(id)) != null) {
                return (@as(u64, ghostty.canvas_layer.atlas_page_width) << 32) |
                    ghostty.canvas_layer.atlas_page_height;
            }
            return 0;
        }
        if (kind == ghostty.renderer_bridge.bitmap_kind_tile) {
            if (id > std.math.maxInt(u32)) return 0;
            if (self.scene.tileBitmap(@intCast(id), generation)) |tile| {
                return (@as(u64, tile.width) << 32) | tile.height;
            }
            return 0;
        }
        if (kind == ghostty.renderer_bridge.bitmap_kind_image) {
            const image_id = if (id <= std.math.maxInt(u32)) @as(u32, @intCast(id)) else return 0;
            if (self.findPayload(image_id, generation)) |index| {
                const payload = self.payloads.items[index];
                return (@as(u64, payload.width) << 32) | payload.height;
            }
        }
        return 0;
    }

    fn copyBitmap(
        self: *const PreviewContext,
        kind: i32,
        id: u64,
        generation: u32,
        dst: []u8,
        out_width: *u32,
        out_height: *u32,
    ) i32 {
        if (kind == ghostty.renderer_bridge.bitmap_kind_atlas) {
            if (id > std.math.maxInt(u32)) return ghostty.renderer_bridge.bitmap_copy_missing;
            if (self.scene.atlas.pagePixels(@intCast(id))) |page| {
                if (dst.len < page.len) return ghostty.renderer_bridge.bitmap_copy_missing;
                @memcpy(dst[0..page.len], page.ptr[0..page.len]);
                out_width.* = ghostty.canvas_layer.atlas_page_width;
                out_height.* = ghostty.canvas_layer.atlas_page_height;
                return ghostty.renderer_bridge.bitmap_copy_ok;
            }
            return ghostty.renderer_bridge.bitmap_copy_missing;
        }
        if (kind == ghostty.renderer_bridge.bitmap_kind_tile) {
            if (id > std.math.maxInt(u32)) return ghostty.renderer_bridge.bitmap_copy_missing;
            if (self.scene.tileBitmap(@intCast(id), generation)) |tile| {
                if (dst.len < tile.len) return ghostty.renderer_bridge.bitmap_copy_missing;
                @memcpy(dst[0..tile.len], tile.ptr[0..tile.len]);
                out_width.* = tile.width;
                out_height.* = tile.height;
                return ghostty.renderer_bridge.bitmap_copy_ok;
            }
            return ghostty.renderer_bridge.bitmap_copy_missing;
        }
        if (kind == ghostty.renderer_bridge.bitmap_kind_image) {
            const image_id = if (id <= std.math.maxInt(u32)) @as(u32, @intCast(id)) else return ghostty.renderer_bridge.bitmap_copy_missing;
            if (self.findPayload(image_id, generation)) |index| {
                const payload = self.payloads.items[index];
                if (dst.len < payload.bytes.len) return ghostty.renderer_bridge.bitmap_copy_missing;
                @memcpy(dst[0..payload.bytes.len], payload.bytes);
                out_width.* = payload.width;
                out_height.* = payload.height;
                return ghostty.renderer_bridge.bitmap_copy_ok;
            }
        }
        return ghostty.renderer_bridge.bitmap_copy_missing;
    }

    fn setLayout(self: *PreviewContext, layout: ghostty.renderer_bridge.layout.Layout) i32 {
        layout.validate() catch return -1;
        self.layout = layout;
        self.layout_generation = layout.generation;
        self.scene.setLayout(layout);
        self.state_revision +%= 1;
        return 0;
    }

    fn setFonts(
        self: *PreviewContext,
        descs: []const ghostty.renderer_bridge.FontDesc,
        pixel_size: u32,
        revision: u64,
    ) i32 {
        if (pixel_size == 0 or descs.len == 0) return -1;
        self.scene.setFonts(descs, pixel_size, revision) catch return -2;
        self.font_revision = revision;
        self.font_pixel_size = pixel_size;
        self.state_revision +%= 1;
        return 0;
    }

    fn setConfig(self: *PreviewContext, generation: u64, background_alpha: u8) i32 {
        self.config_generation = generation;
        self.background_alpha = background_alpha;
        self.scene.setConfig(generation, background_alpha);
        self.state_revision +%= 1;
        return 0;
    }

    fn render(self: *PreviewContext, session: *Session, top_row: i32) i32 {
        const layout = self.layout orelse return -1;
        if (self.scene.fonts == null) return -1;
        const screen = session.terminal.screens.active;
        const cols = std.math.cast(u32, screen.pages.cols) orelse return -2;
        const rows = std.math.cast(u32, screen.pages.rows) orelse return -2;
        if (cols == 0 or rows == 0) return -2;

        const clamped_top_row = session.clampExternalTopRow(top_row);
        const absolute_row = session.absoluteScreenRowForExternal(clamped_top_row);
        const pin = screen.pages.pin(.{ .screen = .{
            .x = 0,
            .y = absolute_row,
        } }) orelse return -3;

        self.render_state.beginPreviewUpdate(self.alloc, &session.terminal, pin) catch return -4;
        self.render_state.endUpdate();
        // Preview thumbnails never paint the live text selection: clear the
        // selection carried by this preview-owned RenderState without touching
        // the terminal's live selection.
        for (self.render_state.row_data.slice().items(.selection)) |*row_selection| {
            row_selection.* = null;
        }

        const slot = &self.slot;
        slot.beginWriting();
        var slot_owned = true;
        defer if (slot_owned) slot.resetToFree();

        try_render: {
            session.rebuildKittyPlacementsFromRenderState(
                &self.render_state,
                &self.placements,
            ) catch break :try_render;
            for (self.placements.items) |p| {
                slot.placements.append(self.alloc, .{
                    .image_id = p.image_id,
                    .placement_id = p.placement_id,
                    .image_generation = p.image_generation,
                    .x = p.x,
                    .y = p.y,
                    .cols = p.cols,
                    .rows = p.rows,
                    .offset_x = p.offset_x,
                    .offset_y = p.offset_y,
                    .dest_width = p.dest_width,
                    .dest_height = p.dest_height,
                    .source_x = p.source_x,
                    .source_y = p.source_y,
                    .source_width = p.source_width,
                    .source_height = p.source_height,
                    .image_width = p.image_width,
                    .image_height = p.image_height,
                    .pixel_format = 0,
                    .layer = p.layer,
                    .z = p.z,
                    ._reserved = 0,
                }) catch break :try_render;
            }
            self.preparePayloads(session, slot) catch break :try_render;

            const storage_gen = session.terminal.screens.active.kitty_images.generation;
            if (storage_gen != self.last_storage_generation) {
                self.last_storage_generation = storage_gen;
                self.inventory_generation +%= 1;
            }

            self.state_revision +%= 1;
            var metadata: ghostty.frame.FrameMetadata = .{};
            const cursor_vp = self.render_state.cursor.viewport;
            metadata.render = .{
                .cursor_col = if (cursor_vp) |v| @intCast(v.x) else -1,
                .cursor_row = if (cursor_vp) |v| @intCast(v.y) else -1,
                .cursor_style = session.cursorStyle(),
                .cursor_visible = session.cursorVisible(),
                .reverse_video = session.reverseVideo(),
                .cursor_blink_enabled = session.cursor_blinking_enabled,
                .cursor_blink_visible = session.cursor_blink_state,
                .focused = true,
            };
            metadata.mode_bits = session.modeBits();
            fillPalette(&metadata.palette, session);
            metadata.selection_revision = 0;
            metadata.selection_state = 0;
            metadata.selection_top_row = clamped_top_row;
            metadata.images_generation = self.render_state.imagePlacementsGeneration();
            metadata.inventory_generation = self.inventory_generation;
            metadata.has_images = self.placements.items.len > 0;
            metadata.has_image_inventory = true;
            metadata.state_revision = self.state_revision;

            slot.frame = .{
                .slot_index = 0,
                .frame_seq = self.seq +% 1,
                .base_seq = 0,
                .kind = .full,
                .full = true,
                .geometry = .{
                    .columns = cols,
                    .rows = rows,
                    .view_width_px = layout.view_width_px,
                    .view_height_px = layout.view_height_px,
                    .layout_generation = self.layout_generation,
                    .font_revision = self.font_revision,
                    .config_generation = self.config_generation,
                },
                .metadata = metadata,
                .viewport_top_row = clamped_top_row,
            };

            for (0..self.render_state.rows) |row_index| {
                const storage = slot.nextRowStorage(self.alloc) catch break :try_render;
                session.materializeRowStorageFromRenderState(
                    &self.render_state,
                    storage,
                    row_index,
                ) catch break :try_render;
            }
            slot.finishWriting(self.alloc) catch break :try_render;

            const out_idx = self.pool.beginWrite() orelse return -5;
            const out_buf = self.pool.bufferAt(out_idx) orelse {
                self.pool.cancelWrite(out_idx);
                return -5;
            };
            const result = self.scene.buildScene(&slot.frame, out_buf);
            switch (result) {
                .published => {},
                .dropped => {
                    self.pool.cancelWrite(out_idx);
                    return -6;
                },
                .no_config => {
                    self.pool.cancelWrite(out_idx);
                    return -1;
                },
                .overflow => {
                    self.pool.cancelWrite(out_idx);
                    return -7;
                },
            }
            self.seq = self.scene.scene_seq;
            self.pool.publish(out_idx, self.scene.scene_seq, self.scene.last_scene_bytes);
            slot_owned = false;
            slot.resetToFree();
            return self.pool.acquire();
        }
        return -8;
    }
};

pub const Session = struct {
    alloc: std.mem.Allocator,
    mutex: Mutex = .{},
    terminal: ghostty.Terminal,
    handler: Handler,
    stream: ghostty.Stream(*Handler),
    render_state: ghostty.RenderState = .empty,
    renderer: ghostty.renderer_bridge.State = undefined,
    font_descs: std.ArrayListUnmanaged(OwnedFontDesc) = .empty,
    pending_output: std.ArrayListUnmanaged(u8) = .empty,
    pending_title: std.ArrayListUnmanaged(u8) = .empty,
    pending_clipboard: std.ArrayListUnmanaged(u8) = .empty,
    pending_pwd: std.ArrayListUnmanaged(u8) = .empty,
    pending_notification_title: std.ArrayListUnmanaged(u8) = .empty,
    pending_notification_body: std.ArrayListUnmanaged(u8) = .empty,
    scratch_utf16: std.ArrayListUnmanaged(u16) = .empty,
    scratch_cell_lengths: std.ArrayListUnmanaged(u16) = .empty,
    scratch_cell_widths: std.ArrayListUnmanaged(u8) = .empty,
    scratch_cell_styles: std.ArrayListUnmanaged(u64) = .empty,
    scratch_cell_underline_colors: std.ArrayListUnmanaged(u32) = .empty,
    scratch_viewport_link_records: std.ArrayListUnmanaged(ViewportLinkRecord) = .empty,
    scratch_viewport_link_strings: std.ArrayListUnmanaged(ViewportLinkStringEntry) = .empty,
    colors_changed: bool = false,
    bell_pending: bool = false,
    progress_state: ProgressState = .none,
    progress_value: i32 = -1,
    progress_generation: u64 = 0,
    progress_changed: bool = false,
    program_records: std.ArrayListUnmanaged(ProgramRecord) = .empty,
    program_tick: u64 = 0,
    program_changed: bool = false,
    /// Exit status reported by the last OSC 133;D command. The sentinel means
    /// no command has finished yet, or the shell finished one without reporting
    /// an exit code. The generation changes on every update and resets with the
    /// terminal state.
    last_command_exit_code: i32 = std.math.minInt(i32),
    last_command_generation: u64 = 0,
    command_ended: bool = false,
    /// True between OSC 133;C and the matching OSC 133;D, or a new prompt.
    command_running: bool = false,
    /// True once OSC 133;C has been seen for the current command. It lets the
    /// Java layer distinguish a real command from a bare OSC 133;D.
    command_started_by_shell: bool = false,
    /// Whether the command completed by the last OSC 133;D (or cancelled by a
    /// new prompt) had a matching OSC 133;C.
    last_command_had_start: bool = false,
    /// Incremented for every OSC 133;C. Java uses it to discard stale starts.
    command_start_generation: u64 = 0,
    /// Wall-clock start time for OSC 133;C, in milliseconds since the epoch.
    command_start_time_millis: i64 = 0,
    /// Dirty flag for the COMMAND_START append result.
    command_started: bool = false,
    /// Command line reported by OSC 133;C, decoded from the cmdline or
    /// cmdline_url option. It is promoted to last_command_line on OSC 133;D.
    current_command_line: std.ArrayListUnmanaged(u8) = .empty,
    last_command_line: std.ArrayListUnmanaged(u8) = .empty,
    last_command_error: std.ArrayListUnmanaged(u8) = .empty,
    /// Dirty counter for the OSC 133 prompt rows used by the scrollbar marks.
    /// It only moves when the set of prompt starts can change, so the worker can
    /// fill the full list once per affected frame instead of on every append.
    prompt_rows_generation: u64 = 0,
    /// True after an OSC 133 prompt start has been seen. It lets a shell that
    /// never used OSC 133 skip the full prompt walk on every resize or trim.
    prompt_rows_seen: bool = false,
    prompt_rows_changed: bool = false,
    viewport_top_row: i32 = 0,
    render_state_needs_update: bool = true,
    /// Set by every DECSET 2026 request, even when the mode is already on.
    /// Ghostty restarts sync_reset_ms on each request, so the host needs to
    /// see repeated `h` and not only the false -> true edge.
    synchronized_output_set_pending: bool = false,
    mouse_pressed_buttons: u16 = 0,
    mouse_last_cell: ghostty.Coordinate = .{ .x = 0, .y = 0 },
    mouse_last_cell_valid: bool = false,
    kitty_placements_valid: bool = false,
    kitty_pending_placements_generation: u64 = 0,
    kitty_payload_pending: bool = false,
    kitty_sent_screen_alt: bool = false,
    kitty_sent_screen_initialized: bool = false,
    /// Monotonic counter for the live image-id inventory sent with an images section.
    kitty_inventory_generation: u64 = 0,
    kitty_inventory_storage_generation: u64 = 0,
    kitty_inventory_alt: bool = false,
    kitty_inventory_valid: bool = false,
    /// Sorted ids currently present in the active screen's image storage.
    kitty_live_images: std.ArrayListUnmanaged(u32) = .empty,
    scratch_kitty_live_images: std.ArrayListUnmanaged(u32) = .empty,
    scratch_kitty_placements: std.ArrayListUnmanaged(FrameImagePlacement) = .empty,
    /// True after the running program sends CSI > u, CSI < u or CSI = u. The
    /// default flags pushed at startup intentionally do not set this: they
    /// only answer CSI ? u, while full Kitty key encoding is opt-in.
    kitty_keyboard_explicit: bool = false,
    selection_gesture: ghostty.SelectionGesture = .init,
    selection_revision: u64 = 0,

    // S3: worker -> consumer frame publication. The port never exposes
    // pointers into Terminal/RenderState/ImageStorage; payload pixels are
    // immutable refcounted copies.
    frame_port: ghostty.frame.FramePort = undefined,
    /// S4 scene presenter. Created on explicit scene-buffer attach and always
    /// destroyed before `frame_port.deinit()`.
    presenter: ?*ghostty.renderer_bridge.Presenter = null,
    scene_enabled: bool = false,
    scene_notify_ctx: ?*anyopaque = null,
    scene_notify_fn: ?*const fn (?*anyopaque, ghostty.frame.SceneDamage) void = null,
    scene_drop_notify_ctx: ?*anyopaque = null,
    scene_drop_notify_fn: ?*const fn (?*anyopaque) void = null,
    frame_seq: u64 = 0,
    frame_meta_valid: bool = false,
    last_frame_geometry: ghostty.frame.FrameGeometry = .{},
    last_frame_render: ghostty.frame.RenderMetadata = .{},
    last_frame_mode_bits: u32 = 0,
    last_frame_palette: [termux_palette_len]u32 = @splat(0),
    last_frame_placements_generation: u64 = 0,
    last_frame_storage_generation: u64 = 0,
    last_frame_alt: bool = false,
    last_frame_inventory_generation: u64 = 0,
    last_frame_payload_epoch: u64 = 0,
    last_frame_selection_revision: u64 = 0,
    last_frame_selection_state: u32 = 0,
    last_frame_selection_top_row: i32 = 0,
    frame_payload_epoch: u64 = 0,
    frame_payloads: std.ArrayListUnmanaged(FramePayloadEntry) = .empty,
    /// Independent preview/overview renderer. Created on first preview use and
    /// destroyed before the session's terminal/storage are released.
    preview: ?*PreviewContext = null,
    frame_state_revision: u64 = 0,
    cursor_blinking_enabled: bool = false,
    cursor_blink_state: bool = true,

    pub fn lock(self: *const Session) void {
        @constCast(&self.mutex).lock();
    }

    pub fn unlock(self: *const Session) void {
        @constCast(&self.mutex).unlock();
    }

    fn deinit(self: *Session) void {
        self.selection_gesture.deinit(&self.terminal);
        if (self.presenter) |presenter| {
            self.scene_enabled = false;
            presenter.destroy();
            self.presenter = null;
        }
        if (self.preview) |preview| {
            self.preview = null;
            preview.deinit();
        }
        self.frame_port.setDraining();
        _ = self.frame_port.discardPending();
        self.frame_port.deinit();
        self.releaseFramePayloadCache();
        self.frame_payloads.deinit(self.alloc);
        for (self.font_descs.items) |desc| {
            self.alloc.free(desc.path);
        }
        self.font_descs.deinit(self.alloc);
        self.renderer.deinit();
        self.render_state.deinit(self.alloc);
        self.stream.deinit();
        self.terminal.deinit(self.alloc);
        self.pending_output.deinit(self.alloc);
        self.pending_title.deinit(self.alloc);
        self.pending_clipboard.deinit(self.alloc);
        self.pending_pwd.deinit(self.alloc);
        self.pending_notification_title.deinit(self.alloc);
        self.pending_notification_body.deinit(self.alloc);
        self.current_command_line.deinit(self.alloc);
        self.last_command_line.deinit(self.alloc);
        self.last_command_error.deinit(self.alloc);
        self.scratch_utf16.deinit(self.alloc);
        self.scratch_cell_lengths.deinit(self.alloc);
        self.scratch_cell_widths.deinit(self.alloc);
        self.scratch_cell_styles.deinit(self.alloc);
        self.scratch_cell_underline_colors.deinit(self.alloc);
        self.scratch_viewport_link_records.deinit(self.alloc);
        self.scratch_viewport_link_strings.deinit(self.alloc);
        self.scratch_kitty_placements.deinit(self.alloc);
        self.kitty_live_images.deinit(self.alloc);
        self.scratch_kitty_live_images.deinit(self.alloc);
        self.clearProgramRecords(null);
        self.program_records.deinit(self.alloc);
    }

    fn resetTransientState(self: *Session) void {
        self.pending_output.clearRetainingCapacity();
        self.pending_title.clearRetainingCapacity();
        self.pending_clipboard.clearRetainingCapacity();
        self.pending_pwd.clearRetainingCapacity();
        self.clearPendingNotification();
        self.clearProgress();
        self.colors_changed = false;
        self.bell_pending = false;
        self.progress_changed = false;
        self.synchronized_output_set_pending = false;
        self.mouse_pressed_buttons = 0;
        self.mouse_last_cell = .{ .x = 0, .y = 0 };
        self.mouse_last_cell_valid = false;
        self.kitty_placements_valid = false;
        self.kitty_pending_placements_generation = 0;
        self.kitty_payload_pending = false;
        self.kitty_sent_screen_initialized = false;
        self.kitty_inventory_valid = false;
        self.releaseFramePayloadCache();
        self.frame_payload_epoch +%= 1;
    }

    fn captureStateSnapshot(self: *Session) ![]u8 {
        var continuation_writer: std.Io.Writer.Allocating = .init(self.alloc);
        defer continuation_writer.deinit();
        try self.stream.writeContinuation(&continuation_writer.writer);

        const continuation: ghostty.snapshot.Continuation = if (continuation_writer.written().len == 0)
            .ground
        else
            .{ .bytes = continuation_writer.written() };

        var snapshot_writer: std.Io.Writer.Allocating = .init(self.alloc);
        defer snapshot_writer.deinit();
        try ghostty.snapshot.encode(
            self.alloc,
            &snapshot_writer.writer,
            &self.terminal,
            .{ .continuation = continuation },
        );
        return snapshot_writer.toOwnedSlice();
    }

    fn restoreStateSnapshot(self: *Session, bytes: []const u8) !void {
        var reader: std.Io.Reader = .fixed(bytes);
        var decoded = try ghostty.snapshot.decodeExact(
            self.alloc,
            std.Io.Threaded.global_single_threaded.io(),
            &reader,
            .{
                .max_continuation_bytes = state_snapshot_continuation_max_bytes,
                .kitty_image_storage_limit = kitty_image_storage_limit,
            },
        );
        defer decoded.deinit(self.alloc);

        const cell_width = @max(1, self.terminal.width_px / self.terminal.cols);
        const cell_height = @max(1, self.terminal.height_px / self.terminal.rows);
        try decoded.terminal.?.resize(self.alloc, .{
            .cols = self.terminal.cols,
            .rows = self.terminal.rows,
            .cell_size_px = .{
                .width = cell_width,
                .height = cell_height,
            },
        });

        self.selection_gesture.reset(&self.terminal);
        self.render_state.deinit(self.alloc);
        self.stream.deinit();
        self.terminal.deinit(self.alloc);

        self.terminal = decoded.toOwned();
        self.selection_gesture.reset(&self.terminal);
        self.selection_revision +%= 1;
        self.terminal.flags.shell_redraws_prompt = .false;
        self.stream = ghostty.Stream(*Handler).init(.{
            .handler = &self.handler,
            .allocator = self.alloc,
            .continuation_max_bytes = state_snapshot_continuation_max_bytes,
        });
        switch (decoded.continuation) {
            .ground => {},
            .bytes => |continuation| self.stream.nextSlice(continuation),
        }

        self.render_state = .empty;
        self.viewport_top_row = 0;
        self.resetCommandState();
        self.render_state_needs_update = true;
        self.resetTransientState();
        self.prompt_rows_seen = true;
        self.markPromptRowsChanged();
        self.requestFullFrameRefresh();
    }

    fn modeBits(self: *const Session) u32 {
        var bits: u32 = 0;
        if (self.terminal.modes.get(.cursor_keys)) {
            bits |= mode_cursor_keys_application;
        }
        if (self.terminal.modes.get(.keypad_keys)) {
            bits |= mode_keypad_application;
        }
        if (self.terminal.flags.mouse_event != .none) {
            bits |= mode_mouse_tracking;
        }
        if (self.terminal.modes.get(.bracketed_paste)) {
            bits |= mode_bracketed_paste;
        }
        if (self.terminal.flags.mouse_format == .sgr or self.terminal.flags.mouse_format == .sgr_pixels) {
            bits |= mode_mouse_protocol_sgr;
        }
        if (self.alternateBufferActive()) {
            bits |= mode_alternate_buffer;
        }
        if (self.terminal.modes.get(.synchronized_output)) {
            bits |= mode_synchronized_output;
        }
        if (self.cursorAtPrompt()) {
            bits |= mode_cursor_at_prompt;
        }
        if (self.promptClickActive()) {
            bits |= mode_prompt_click;
        }
        return bits;
    }

    fn activeTranscriptRows(self: *const Session) usize {
        const total_rows = self.terminal.screens.active.pages.total_rows;
        const visible_rows: usize = self.terminal.rows;
        return total_rows -| visible_rows;
    }

    fn activeRows(self: *const Session) usize {
        return self.activeTranscriptRows() + self.terminal.rows;
    }

    fn cursorRow(self: *const Session) i32 {
        return @intCast(self.terminal.screens.active.cursor.y);
    }

    fn cursorCol(self: *const Session) i32 {
        return @intCast(self.terminal.screens.active.cursor.x);
    }

    fn cursorStyle(self: *const Session) i32 {
        return switch (self.terminal.screens.active.cursor.cursor_style) {
            .underline => 1,
            .bar => 2,
            .block_hollow => 3,
            else => 0,
        };
    }

    fn cursorVisible(self: *const Session) bool {
        return self.terminal.modes.get(.cursor_visible);
    }

    fn reverseVideo(self: *const Session) bool {
        return self.terminal.modes.get(.reverse_colors);
    }

    fn alternateBufferActive(self: *const Session) bool {
        return self.terminal.screens.active_key == .alternate;
    }

    fn cursorAtPrompt(self: *const Session) bool {
        if (self.alternateBufferActive()) return false;

        const cursor = &self.terminal.screens.active.cursor;
        if (cursor.page_row.semantic_prompt != .none) return true;
        return switch (cursor.semantic_content) {
            .input, .prompt => true,
            .output => false,
        };
    }

    fn promptClickActive(self: *const Session) bool {
        return self.cursorAtPrompt() and
            self.terminal.screens.active.semantic_prompt.click != .none;
    }

    fn currentPromptPin(self: *const Session) ?ghostty.Pin {
        const screen = self.terminal.screens.active;
        var it = screen.cursor.page_pin.promptIterator(.left_up, null);
        return it.next();
    }

    fn promptStartExternalRow(self: *const Session) i32 {
        if (!self.cursorAtPrompt()) return std.math.minInt(i32);

        const screen = self.terminal.screens.active;
        const prompt_pin = self.currentPromptPin() orelse return std.math.minInt(i32);
        const point = screen.pages.pointFromPin(.screen, prompt_pin) orelse return std.math.minInt(i32);
        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
        const screen_row = std.math.cast(i32, point.screen.y) orelse return std.math.minInt(i32);
        return screen_row - history;
    }

    /// Handle a click in the current prompt area. Returns 1 when the click was
    /// consumed (even if no input had to be sent), 0 when it is outside the
    /// prompt or prompt click handling is disabled, and -1 on allocation failure.
    fn tryPromptClick(self: *Session, column: i32, external_row: i32) i32 {
        if (!self.promptClickActive()) return 0;
        if (column < 0) return 0;
        const max_column = std.math.cast(i32, self.terminal.cols) orelse return 0;
        if (column >= max_column) return 0;

        const screen = self.terminal.screens.active;
        const click_pin = screen.pages.pin(.{
            .screen = .{
                .x = @intCast(column),
                .y = self.absoluteScreenRowForExternal(external_row),
            },
        }) orelse return 0;
        const prompt_pin = self.currentPromptPin() orelse return 0;

        // Match Ghostty: a click before the prompt is not a prompt click, but
        // clicks after it are valid and the shell/cl option decides what to do.
        if (click_pin.before(prompt_pin)) return 0;

        switch (screen.semantic_prompt.click) {
            .none => unreachable,

            .click_events => |events| {
                const viewport = screen.pages.pointFromPin(.viewport, click_pin) orelse return 0;
                const click_screen = screen.pages.pointFromPin(.screen, click_pin) orelse return 0;
                const prompt_screen = screen.pages.pointFromPin(.screen, prompt_pin) orelse return 0;
                const y: usize = switch (events) {
                    .absolute => viewport.viewport.y + 1,
                    .relative => click_screen.screen.y - prompt_screen.screen.y + 1,
                };

                var buffer: [64]u8 = undefined;
                var writer: std.Io.Writer = .fixed(&buffer);
                writer.print("\x1B[<0;{d};{d}M", .{ viewport.viewport.x + 1, y }) catch return 0;
                self.appendPendingOutput(writer.buffered()) catch return -1;
            },

            .cl => {
                const left_arrow = if (self.terminal.modes.get(.cursor_keys)) "\x1bOD" else "\x1b[D";
                const right_arrow = if (self.terminal.modes.get(.cursor_keys)) "\x1bOC" else "\x1b[C";
                const move = screen.promptClickMove(click_pin);
                for (0..move.left) |_| {
                    self.appendPendingOutput(left_arrow) catch return -1;
                }
                for (0..move.right) |_| {
                    self.appendPendingOutput(right_arrow) catch return -1;
                }
            },
        }

        return 1;
    }

    fn scrollToPrompt(self: *Session, delta: i32) i32 {
        if (self.alternateBufferActive()) return self.viewport_top_row;

        self.terminal.scrollViewport(.{ .delta_prompt = @intCast(delta) });

        const screen = self.terminal.screens.active;
        const top_pin = screen.pages.getTopLeft(.viewport);
        const point = screen.pages.pointFromPin(.screen, top_pin) orelse return self.viewport_top_row;
        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
        const screen_row = std.math.cast(i32, point.screen.y) orelse return self.viewport_top_row;
        self.viewport_top_row = self.clampExternalTopRow(screen_row - history);
        self.markRenderStateDirty();
        return self.viewport_top_row;
    }

    fn clampExternalTopRow(self: *const Session, top_row: i32) i32 {
        if (top_row > 0) {
            return 0;
        }

        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
        return @max(-history, top_row);
    }

    fn absoluteScreenRowForExternal(self: *const Session, external_row: i32) u32 {
        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
        const rows = std.math.cast(i32, self.terminal.rows) orelse std.math.maxInt(i32);
        const max_row = history + rows - 1;
        const clamped = std.math.clamp(external_row + history, 0, max_row);
        return @intCast(clamped);
    }

    fn syncViewportToExternalTopRow(self: *Session, top_row: i32) void {
        const clamped_top_row = self.clampExternalTopRow(top_row);
        const absolute_row = self.absoluteScreenRowForExternal(clamped_top_row);
        self.terminal.scrollViewport(.{ .delta = 0 });
        self.terminal.screens.active.scroll(.{ .row = absolute_row });
    }

    fn markRenderStateDirty(self: *Session) void {
        self.render_state_needs_update = true;
    }

    fn noteSelectionChanged(self: *Session) void {
        // Selection-only updates are rendered from the native selection state,
        // so do not force Ghostty's renderer into a full cell redraw.
        self.terminal.screens.active.dirty.selection = false;
        self.selection_revision +%= 1;
        self.markRenderStateDirty();
    }

    fn selectionSignature(self: *const Session) SelectionSignature {
        const screen = self.terminal.screens.active;
        const sel = screen.selection orelse return .{};
        var sig: SelectionSignature = .{
            .present = true,
            .rectangle = sel.rectangle,
        };
        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
        if (screen.pages.pointFromPin(.screen, sel.start())) |pt| {
            const coord = pt.screen;
            sig.start_col = @intCast(coord.x);
            sig.start_row = (std.math.cast(i32, coord.y) orelse std.math.maxInt(i32)) - history;
        }
        if (screen.pages.pointFromPin(.screen, sel.end())) |pt| {
            const coord = pt.screen;
            sig.end_col = @intCast(coord.x);
            sig.end_row = (std.math.cast(i32, coord.y) orelse std.math.maxInt(i32)) - history;
        }
        return sig;
    }

    fn strictScreenPin(self: *const Session, column: i32, external_row: i32) ?ghostty.Pin {
        const cols = std.math.cast(i32, self.terminal.cols) orelse return null;
        if (column < 0 or column >= cols) return null;
        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse return null;
        const rows = std.math.cast(i32, self.terminal.rows) orelse return null;
        if (external_row < -history or external_row >= rows) return null;
        return self.terminal.screens.active.pages.pin(.{ .screen = .{
            .x = @intCast(column),
            .y = self.absoluteScreenRowForExternal(external_row),
        } });
    }

    fn clampedScreenPin(self: *const Session, column: i32, external_row: i32) ?ghostty.Pin {
        const cols = std.math.cast(i32, self.terminal.cols) orelse return null;
        if (cols <= 0) return null;
        const clamped_col = std.math.clamp(column, 0, cols - 1);
        return self.terminal.screens.active.pages.pin(.{ .screen = .{
            .x = @intCast(clamped_col),
            .y = self.absoluteScreenRowForExternal(external_row),
        } });
    }

    fn selectionGestureState(self: *const Session) u32 {
        return switch (self.selection_gesture.left_drag_autoscroll) {
            .none => 0,
            .up => 1,
            .down => 2,
        };
    }

    fn bumpSelectionRevisionOnGestureState(self: *Session, before_revision: u64, before_state: u32) void {
        if (self.selection_revision == before_revision and self.selectionGestureState() != before_state) {
            self.selection_revision +%= 1;
            self.markRenderStateDirty();
        }
    }

    fn applySelection(self: *Session, selection: ?ghostty.Selection, clear_if_null: bool) i32 {
        const screen = self.terminal.screens.active;
        if (selection) |sel| {
            screen.select(sel) catch return -1;
        } else if (clear_if_null) {
            if (screen.selection == null) return 0;
            screen.clearSelection();
        } else {
            return 0;
        }
        self.noteSelectionChanged();
        return if (selection != null) 1 else 0;
    }

    fn selectionPress(
        self: *Session,
        column: i32,
        external_row: i32,
        xpos: f64,
        ypos: f64,
        has_time: bool,
        time_nanos: u64,
        max_distance: f64,
        repeat_interval: u64,
        behaviors: [3]ghostty.SelectionGesture.Behavior,
    ) i32 {
        const pin = self.strictScreenPin(column, external_row) orelse return 0;
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        const press_time: ?std.Io.Timestamp = if (has_time)
            std.Io.Timestamp.fromNanoseconds(@intCast(time_nanos))
        else
            null;
        const result = self.selection_gesture.press(&self.terminal, .{
            .time = press_time,
            .pin = pin,
            .xpos = xpos,
            .ypos = ypos,
            .max_distance = max_distance,
            .repeat_interval = repeat_interval,
            .word_boundary_codepoints = &selection_default_word_boundaries,
            .behaviors = &behaviors,
        }) catch return -1;
        const rc = self.applySelection(result, true);
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
        if (result == null and self.selection_revision == before_revision) {
            // Even a press that selects nothing has been consumed: advance the revision so
            // the UI can replace its pending press with the empty context menu instead of
            // waiting for its timeout, including repeated presses with identical gesture state.
            self.selection_revision +%= 1;
            self.markRenderStateDirty();
        }
        return rc;
    }

    fn selectionDrag(
        self: *Session,
        column: i32,
        external_row: i32,
        xpos: f64,
        ypos: f64,
        rectangle: bool,
        geometry: ghostty.SelectionGesture.Drag.Geometry,
    ) i32 {
        const pin = self.strictScreenPin(column, external_row) orelse return 0;
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        const result = self.selection_gesture.drag(&self.terminal, .{
            .pin = pin,
            .xpos = xpos,
            .ypos = ypos,
            .rectangle = rectangle,
            .word_boundary_codepoints = &selection_default_word_boundaries,
            .geometry = geometry,
        });
        if (result) |sel| {
            const rc = self.applySelection(sel, false);
            self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
            return rc;
        }
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
        return 0;
    }

    fn selectionAutoscrollTick(
        self: *Session,
        viewport_x: u32,
        viewport_y: u32,
        xpos: f64,
        ypos: f64,
        rectangle: bool,
        geometry: ghostty.SelectionGesture.Drag.Geometry,
    ) i32 {
        const cols = std.math.cast(u32, self.terminal.cols) orelse return 0;
        if (viewport_x >= cols) return 0;
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        const viewport: ghostty.Coordinate = .{
            .x = std.math.cast(ghostty.size.CellCountInt, viewport_x) orelse return 0,
            .y = viewport_y,
        };
        const result = self.selection_gesture.autoscrollTick(&self.terminal, .{
            .viewport = viewport,
            .xpos = xpos,
            .ypos = ypos,
            .rectangle = rectangle,
            .word_boundary_codepoints = &selection_default_word_boundaries,
            .geometry = geometry,
        });
        self.syncViewportTopRowFromTerminal();
        if (result) |sel| {
            const rc = self.applySelection(sel, false);
            self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
            return rc;
        }
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
        return 0;
    }

    fn syncViewportTopRowFromTerminal(self: *Session) void {
        const screen = self.terminal.screens.active;
        const top_pin = screen.pages.getTopLeft(.viewport);
        if (screen.pages.pointFromPin(.screen, top_pin)) |pt| {
            const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
            if (std.math.cast(i32, pt.screen.y)) |screen_row| {
                self.viewport_top_row = self.clampExternalTopRow(screen_row - history);
            }
        }
        self.markRenderStateDirty();
    }

    fn selectionRelease(self: *Session, has_pin: bool, column: i32, external_row: i32) void {
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        const pin: ?ghostty.Pin = if (has_pin) self.strictScreenPin(column, external_row) else null;
        self.selection_gesture.release(&self.terminal, .{ .pin = pin });
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
    }

    fn selectionClear(self: *Session) void {
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        self.selection_gesture.reset(&self.terminal);
        const screen = self.terminal.screens.active;
        if (screen.selection != null) {
            screen.clearSelection();
            self.noteSelectionChanged();
        }
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
    }

    fn selectionResetGesture(self: *Session) void {
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        self.selection_gesture.reset(&self.terminal);
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
    }

    fn selectionSetEndpoint(self: *Session, which: i32, column: i32, external_row: i32, edge: i32) i32 {
        if (which != 0 and which != 1) return 0;
        if (self.terminal.screens.active.selection == null) return 0;
        var target_row = external_row;
        if (edge != 0) {
            const delta: isize = if (edge < 0) -1 else 1;
            self.terminal.scrollViewport(.{ .delta = delta });
            self.syncViewportTopRowFromTerminal();
            const rows = std.math.cast(i32, self.terminal.rows) orelse return 0;
            target_row = if (edge < 0) self.viewport_top_row else self.viewport_top_row + rows - 1;
        }
        const screen = self.terminal.screens.active;
        const current = screen.selection orelse return 0;
        const ordered = current.ordered(screen, .forward);
        const new_pin = self.clampedScreenPin(column, target_row) orelse return 0;
        const updated = if (which == 0)
            ghostty.Selection.init(new_pin, ordered.end(), ordered.rectangle)
        else
            ghostty.Selection.init(ordered.start(), new_pin, ordered.rectangle);
        return self.applySelection(updated, false);
    }

    fn selectionFormat(self: *Session, flags: u32) ?[:0]u8 {
        const screen = self.terminal.screens.active;
        const sel = screen.selection orelse return null;
        var aw: std.Io.Writer.Allocating = .init(self.alloc);
        defer aw.deinit();
        var formatter = ghostty.formatter.ScreenFormatter.init(screen, .{
            .emit = .plain,
            .unwrap = (flags & selection_format_flag_unwrap) != 0,
            .trim = (flags & selection_format_flag_trim) != 0,
        });
        formatter.content = .{ .selection = sel };
        formatter.format(&aw.writer) catch return null;
        return aw.toOwnedSliceSentinel(0) catch null;
    }

    /// Signal that the set of OSC 133 prompt starts may have changed. The
    /// generation is read by the worker; the bool is folded into the append
    /// result so a batch that creates a prompt wakes the marks fill even when
    /// the rows themselves happen not to change.
    fn markPromptRowsChanged(self: *Session) void {
        self.prompt_rows_generation +%= 1;
        self.prompt_rows_changed = true;
    }

    /// Moves a row pin back to the first visual row of its soft-wrapped
    /// logical line. Explicit newlines and PS2 continuation lines do not set
    /// `wrap_continuation`, so they stay separate labels.
    fn softWrappedLineStart(pin: ghostty.Pin) ghostty.Pin {
        var start = pin;
        while (start.rowAndCell().row.wrap_continuation) {
            const prior = start.up(1) orelse break;
            if (!prior.rowAndCell().row.wrap) break;
            start = prior;
        }
        return start;
    }

    /// Fills external-row coordinates for every prompt start in the active
    /// screen, newest last. The iterator walks the active screen's history and
    /// visible rows, so live prompts (`row >= 0`) are intentionally included:
    /// they must survive long enough to become history while a command runs.
    /// Writes the newest prompts, capped at `out.len`, and returns how many
    /// rows were written. Stopping at the cap keeps a script that emits
    /// thousands of prompts from walking an unbounded history on every frame.
    fn fillPromptRows(self: *Session, out: []i32) usize {
        // A shell that has never emitted OSC 133 has no marks. Avoid walking the
        // entire page list just to prove it (the iterator warns about this case).
        if (!self.prompt_rows_seen or self.alternateBufferActive()) return 0;
        if (out.len == 0) return 0;

        const pages = &self.terminal.screens.active.pages;
        const bottom_right = pages.getBottomRight(.screen) orelse return 0;
        const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);

        var it = bottom_right.promptIterator(.left_up, null);
        var written: usize = 0;
        while (it.next()) |pin| {
            // A prompt continuation whose first row lost its `.prompt` mark
            // still belongs to the same logical line. Only continuation marks
            // climb, so an explicit `.prompt` mark keeps its own row.
            const line_pin = if (pin.rowAndCell().row.semantic_prompt == .prompt_continuation)
                softWrappedLineStart(pin)
            else
                pin;
            const point = pages.pointFromPin(.screen, line_pin) orelse continue;
            const screen_row = std.math.cast(i32, point.screen.y) orelse continue;
            out[written] = screen_row - history;
            written += 1;
            if (written == out.len) break;
        }

        // No prompt remains in the retained history. Clear the flag so later
        // trims do not repeat this walk until another OSC 133 arrives.
        if (written == 0) self.prompt_rows_seen = false;

        // The iterator is newest-first. Reverse the filled prefix in place so
        // the published list is ordered from the top of history to the bottom.
        var left: usize = 0;
        if (written > 1) {
            var right = written - 1;
            while (left < right) {
                const tmp = out[left];
                out[left] = out[right];
                out[right] = tmp;
                left += 1;
                right -= 1;
            }
        }

        return written;
    }

    fn setViewportTopRow(self: *Session, top_row: i32) i32 {
        const clamped_top_row = self.clampExternalTopRow(top_row);
        if (self.viewport_top_row == clamped_top_row) {
            return self.viewport_top_row;
        }

        self.viewport_top_row = clamped_top_row;
        self.markRenderStateDirty();
        return self.viewport_top_row;
    }

    fn resetFramePayloadDelivery(self: *Session) void {
        self.frame_payload_epoch +%= 1;
        for (self.frame_payloads.items) |*entry| entry.delivered = false;
    }

    fn requestFullFrameRefresh(self: *Session) void {
        self.render_state.dirty = .full;
        self.render_state_needs_update = true;
        self.kitty_placements_valid = false;
        self.kitty_payload_pending = false;
        self.kitty_inventory_valid = false;
        self.frame_port.requestFull();
        _ = self.frame_port.discardPending();
        self.frame_payload_epoch +%= 1;
        for (self.frame_payloads.items) |*entry| entry.delivered = false;
    }

    /// Layout/font/config changed: any pending or held frame was built against the old
    /// geometry/config and must not be handed to the scene presenter, which would drop it and
    /// leave the worker without a retry wake. Keep image payload delivery intact.
    fn invalidateRendererFrames(self: *Session) void {
        self.render_state.dirty = .full;
        self.render_state_needs_update = true;
        self.kitty_placements_valid = false;
        self.kitty_inventory_valid = false;
        self.frame_port.requestFull();
        _ = self.frame_port.discardPending();
    }

    fn releaseFramePayloadCache(self: *Session) void {
        for (self.frame_payloads.items) |entry| ghostty.frame.release(entry.payload);
        self.frame_payloads.clearRetainingCapacity();
    }

    fn resetKittyAnimationClock(self: *Session) void {
        const storage = &self.terminal.screens.active.kitty_images;
        var it = storage.images.iterator();
        while (it.next()) |entry| {
            const image = entry.value_ptr;
            if (image.animation) |anim| anim.frame_shown_at_ms = null;
        }
    }

    fn findFramePayloadEntry(self: *const Session, image_id: u32, generation: u64) ?usize {
        for (self.frame_payloads.items, 0..) |entry, index| {
            if (entry.image_id == image_id and entry.generation == generation) return index;
        }
        return null;
    }

    fn slotHasPayload(slot: *const ghostty.frame.FrameSlot, payload: *const ghostty.frame.ImagePayload) bool {
        for (slot.payloads.items) |candidate| {
            if (@intFromPtr(candidate) == @intFromPtr(payload)) return true;
        }
        return false;
    }

    fn createFramePayload(
        self: *Session,
        image: anytype,
        image_id: u32,
        generation: u64,
    ) !?*ghostty.frame.ImagePayload {
        const render_data = image.renderData();
        const pixels = render_data.bytes() orelse return null;
        const width = image.width;
        const height = image.height;
        if (width == 0 or height == 0) return null;
        const bytes_per_pixel: usize = switch (image.format) {
            .rgba => 4,
            .rgb => 3,
            .gray => 1,
            .gray_alpha => 2,
            // PNG is decoded to RGBA before it reaches ImageStorage.
            .png => return null,
        };
        const expected = @as(usize, width) * @as(usize, height) * bytes_per_pixel;
        if (pixels.len < expected) return null;
        const rgba = try ghostty.kitty.graphics.pixel.rgbaFromFormat(
            self.alloc,
            image.format,
            pixels[0..expected],
        );
        errdefer self.alloc.free(rgba);
        return try ghostty.frame.ImagePayload.createOwned(
            self.alloc,
            image_id,
            generation,
            width,
            height,
            rgba,
        );
    }

    /// Keep the per-frame Kitty placement list and live-id inventory in sync
    /// with the active screen. Pixels are normalized to straight RGBA8 and
    /// copied into refcounted ImagePayload values only when a visible
    /// generation has not been delivered yet.
    fn syncFrameKittyState(self: *Session) !void {
        const alternate = self.alternateBufferActive();
        if (!self.kitty_sent_screen_initialized) {
            self.kitty_sent_screen_initialized = true;
            self.kitty_sent_screen_alt = alternate;
        } else if (self.kitty_sent_screen_alt != alternate) {
            self.kitty_sent_screen_alt = alternate;
            self.kitty_placements_valid = false;
            self.kitty_inventory_valid = false;
            self.releaseFramePayloadCache();
            self.frame_payload_epoch +%= 1;
            self.frame_port.requestFull();
        }

        const active_storage = &self.terminal.screens.active.kitty_images;
        if (!self.kitty_inventory_valid
            or self.kitty_inventory_alt != alternate
            or self.kitty_inventory_storage_generation != active_storage.generation)
        {
            self.scratch_kitty_live_images.clearRetainingCapacity();
            var live_it = active_storage.images.keyIterator();
            while (live_it.next()) |image_id| {
                try self.scratch_kitty_live_images.append(self.alloc, image_id.*);
            }
            std.mem.sort(u32, self.scratch_kitty_live_images.items, {}, struct {
                fn lessThan(_: void, a: u32, b: u32) bool {
                    return a < b;
                }
            }.lessThan);
            self.kitty_inventory_valid = true;
            self.kitty_inventory_alt = alternate;
            self.kitty_inventory_storage_generation = active_storage.generation;
            if (!std.mem.eql(u32, self.kitty_live_images.items, self.scratch_kitty_live_images.items)) {
                std.mem.swap(std.ArrayListUnmanaged(u32), &self.kitty_live_images, &self.scratch_kitty_live_images);
                self.kitty_inventory_generation +%= 1;
            }
        }

        const placements_generation = self.render_state.imagePlacementsGeneration();
        const must_rebuild = !self.kitty_placements_valid or
            placements_generation != self.kitty_pending_placements_generation;
        if (must_rebuild) {
            try self.rebuildKittyPlacements();
            self.kitty_placements_valid = true;
        }
        self.kitty_pending_placements_generation = placements_generation;
    }

    fn currentFrameGeometry(self: *const Session) ghostty.frame.FrameGeometry {
        const columns: u32 = if (self.render_state.cols != 0)
            (std.math.cast(u32, self.render_state.cols) orelse 0)
        else
            (std.math.cast(u32, self.terminal.cols) orelse 0);
        const rows: u32 = if (self.render_state.rows != 0)
            (std.math.cast(u32, self.render_state.rows) orelse 0)
        else
            (std.math.cast(u32, self.terminal.rows) orelse 0);

        var view_width_px = self.terminal.width_px;
        var view_height_px = self.terminal.height_px;
        if (self.renderer.layout) |layout| {
            view_width_px = layout.view_width_px;
            view_height_px = layout.view_height_px;
        }

        return .{
            .columns = columns,
            .rows = rows,
            .view_width_px = view_width_px,
            .view_height_px = view_height_px,
            .layout_generation = self.renderer.layout_generation,
            .font_revision = self.renderer.font_revision,
            .config_generation = self.renderer.config_generation,
        };
    }

    fn currentFrameMetadata(self: *const Session) ghostty.frame.FrameMetadata {
        var metadata: ghostty.frame.FrameMetadata = .{};
        metadata.render = .{
            .cursor_col = self.cursorCol(),
            .cursor_row = self.cursorRow(),
            .cursor_style = self.cursorStyle(),
            .cursor_visible = self.cursorVisible(),
            .reverse_video = self.reverseVideo(),
            .cursor_blink_enabled = self.cursor_blinking_enabled,
            .cursor_blink_visible = self.cursor_blink_state,
            .focused = self.terminal.flags.focused,
        };
        metadata.mode_bits = self.modeBits();
        fillPalette(&metadata.palette, self);
        metadata.selection_revision = self.selection_revision;
        metadata.selection_state = self.selectionGestureState();
        metadata.selection_top_row = self.viewport_top_row;
        metadata.images_generation = self.render_state.imagePlacementsGeneration();
        metadata.inventory_generation = self.kitty_inventory_generation;
        metadata.has_images = self.scratch_kitty_placements.items.len > 0;
        metadata.has_image_inventory = self.kitty_inventory_valid;
        return metadata;
    }

    fn materializeFramePayloads(self: *Session, slot: *ghostty.frame.FrameSlot) !void {
        const active_storage = &self.terminal.screens.active.kitty_images;

        // Drop cached generations that are no longer visible. Published slots
        // keep their own references, so eviction cannot free pixels still in
        // use by a consumer.
        var index: usize = 0;
        while (index < self.frame_payloads.items.len) {
            const entry = self.frame_payloads.items[index];
            var visible = false;
            for (self.scratch_kitty_placements.items) |placement| {
                if (placement.image_id == entry.image_id and
                    placement.image_generation == entry.generation)
                {
                    visible = true;
                    break;
                }
            }
            if (!visible) {
                ghostty.frame.release(entry.payload);
                _ = self.frame_payloads.swapRemove(index);
                continue;
            }
            index += 1;
        }

        for (self.scratch_kitty_placements.items) |placement| {
            var entry_index = self.findFramePayloadEntry(placement.image_id, placement.image_generation);
            if (entry_index == null) {
                const image = active_storage.images.getPtr(placement.image_id) orelse continue;
                if (image.generation != placement.image_generation) continue;
                const payload = (try self.createFramePayload(
                    image,
                    placement.image_id,
                    placement.image_generation,
                )) orelse continue;
                self.frame_payloads.append(self.alloc, .{
                    .image_id = placement.image_id,
                    .generation = placement.image_generation,
                    .payload = payload,
                    .delivered = false,
                }) catch |err| {
                    ghostty.frame.release(payload);
                    return err;
                };
                entry_index = self.frame_payloads.items.len - 1;
            }

            const entry = &self.frame_payloads.items[entry_index.?];
            if (!entry.delivered and !slotHasPayload(slot, entry.payload)) {
                ghostty.frame.retain(entry.payload);
                slot.payloads.append(self.alloc, entry.payload) catch |err| {
                    ghostty.frame.release(entry.payload);
                    return err;
                };
            }
        }
    }

    fn materializeRowStorageFromRenderState(
        self: *Session,
        rs: *const ghostty.RenderState,
        storage: *ghostty.frame.RowStorage,
        row_index: usize,
    ) !void {
        storage.clearRetainingCapacity();
        storage.row_index = std.math.cast(u32, row_index) orelse return error.InvalidFrameRow;

        const row_data = rs.row_data.slice();
        const row_rows = row_data.items(.raw);
        const row_pins = row_data.items(.pin);
        const row_cells = row_data.items(.cells);
        const row_selections = row_data.items(.selection);
        if (row_index >= row_rows.len or
            row_index >= row_pins.len or
            row_index >= row_cells.len or
            row_index >= row_selections.len)
        {
            return error.InvalidFrameRow;
        }

        const row_pin = row_pins[row_index];
        const cells = row_cells[row_index].slice();
        const raw_cells = cells.items(.raw);
        const grapheme_cells = cells.items(.grapheme);
        if (raw_cells.len < rs.cols or grapheme_cells.len < rs.cols) {
            ghostty_log.err("core frame row mismatch session=0x{x} row={} renderCols={} raw={} grapheme={}", .{
                @intFromPtr(self),
                row_index,
                rs.cols,
                raw_cells.len,
                grapheme_cells.len,
            });
            return error.InvalidFrameRow;
        }

        storage.wrap = row_rows[row_index].wrap;
        if (row_selections[row_index]) |selection| {
            storage.has_selection = true;
            storage.selection_start = @intCast(selection[0]);
            storage.selection_end = @intCast(selection[1]);
        }

        for (0..rs.cols) |column| {
            const raw_cell = raw_cells[column];
            const effective_style: ghostty.Style = if (raw_cell.hasStyling()) row_pin.style(&raw_cell) else .{};
            const width = cellDisplayWidth(raw_cell);
            const start: i32 = std.math.cast(i32, storage.utf16.items.len) orelse return error.InvalidFrameRow;
            try storage.cell_starts.append(self.alloc, start);
            try storage.cell_widths.append(self.alloc, width);

            if (width == 0) {
                try storage.cell_lengths.append(self.alloc, 0);
                try storage.cell_styles.append(self.alloc, encodeTermuxStyle(raw_cell, effective_style));
                try storage.cell_underline_colors.append(self.alloc, encodeTermuxUnderlineColor(effective_style));
                continue;
            }
            if (!raw_cell.hasText() or raw_cell.codepoint() == ghostty.kitty.graphics.unicode.placeholder) {
                // One space per displayed column: the packed text is walked
                // sequentially by the renderer, so an omitted placeholder
                // would shift every following glyph left.
                for (0..width) |_| {
                    try storage.utf16.append(self.alloc, ' ');
                }
                try storage.cell_lengths.append(self.alloc, @intCast(width));
                try storage.cell_styles.append(self.alloc, encodeTermuxStyle(raw_cell, effective_style));
                try storage.cell_underline_colors.append(self.alloc, encodeTermuxUnderlineColor(effective_style));
                continue;
            }

            try appendCodepointUtf16(&storage.utf16, self.alloc, raw_cell.codepoint());
            if (raw_cell.hasGrapheme()) {
                for (grapheme_cells[column]) |cp| {
                    try appendCodepointUtf16(&storage.utf16, self.alloc, cp);
                }
            }

            const length = storage.utf16.items.len - @as(usize, @intCast(start));
            try storage.cell_lengths.append(self.alloc, std.math.cast(u16, length) orelse return error.InvalidFrameRow);
            try storage.cell_styles.append(self.alloc, encodeTermuxStyle(raw_cell, effective_style));
            try storage.cell_underline_colors.append(self.alloc, encodeTermuxUnderlineColor(effective_style));
        }

        if (storage.cell_starts.items.len != rs.cols or
            storage.cell_lengths.items.len != rs.cols or
            storage.cell_widths.items.len != rs.cols or
            storage.cell_styles.items.len != rs.cols or
            storage.cell_underline_colors.items.len != rs.cols)
        {
            return error.InvalidFrameRow;
        }

        var has_cell_layout = false;
        for (0..rs.cols) |column| {
            const width = storage.cell_widths.items[column];
            const length = storage.cell_lengths.items[column];
            if (width == 0) {
                has_cell_layout = true;
                continue;
            }
            if (width != 1 or length != 1) has_cell_layout = true;
        }
        if (!has_cell_layout and storage.utf16.items.len != rs.cols) {
            return error.InvalidFrameRow;
        }

        // Hash the row layout used by the scene presenter: charsUsed, cols, wrap,
        // hasCellLayout, text, styles, underline colours, and the layout arrays
        // only for complex rows. Cell starts are derived and not hashed.
        var hash: u64 = FNV_OFFSET_BASIS;
        hash = mixHash(hash, @as(u64, storage.utf16.items.len));
        hash = mixHash(hash, @as(u64, rs.cols));
        hash = mixHash(hash, @as(u64, @intFromBool(storage.wrap)));
        hash = mixHash(hash, @as(u64, @intFromBool(has_cell_layout)));

        for (storage.utf16.items) |char| {
            hash = mixHash(hash, @as(u64, char));
        }
        for (storage.cell_styles.items) |style| {
            hash = mixHash(hash, style);
        }
        for (storage.cell_underline_colors.items) |color| {
            hash = mixHash(hash, color);
        }
        if (has_cell_layout) {
            for (storage.cell_lengths.items) |length| {
                hash = mixHash(hash, @as(u64, length));
            }
            for (storage.cell_widths.items) |width| {
                hash = mixHash(hash, @as(u64, width));
            }
        }
        storage.hash = hash;
    }

    /// Sole consumer of the terminal/RenderState dirty flags and the only
    /// caller of RenderState.beginUpdate()/endUpdate(). The worker owns the
    /// session mutex; the scene presenter reads only immutable PublishedFrame
    /// values produced after this preparation. fillViewportLinks reads the
    /// prepared RenderState without updating it.
    pub fn prepareFrame(self: *Session) !void {
        // Gate before consuming any dirty flags: synchronized output, a
        // paused/draining port, or an unacquired pending frame all leave the
        // terminal state untouched so the next allowed frame carries it.
        if (self.terminal.modes.get(.synchronized_output)) return;
        if (self.frame_port.portState() != .open) return;
        if (self.frame_port.hasPending()) return;

        const slot = self.frame_port.beginWrite() orelse return;
        var slot_owned = true;
        defer if (slot_owned) slot.resetToFree();

        if (self.frame_port.takeDropRequested()) {
            self.frame_payload_epoch +%= 1;
            for (self.frame_payloads.items) |*entry| entry.delivered = false;
            self.frame_port.requestFull();
        }

        if (self.render_state_needs_update) {
            self.syncViewportToExternalTopRow(self.viewport_top_row);
            // Terminal access is limited to beginUpdate; endUpdate only
            // touches RenderState-owned memory.
            try self.render_state.beginUpdate(self.alloc, &self.terminal);
            self.render_state.endUpdate();
            self.render_state_needs_update = false;
        }

        try self.syncFrameKittyState();

        const geometry = self.currentFrameGeometry();
        const metadata = self.currentFrameMetadata();
        const alternate = self.alternateBufferActive();
        const selection_state = self.selectionGestureState();
        const selection_changed = !self.frame_meta_valid or
            self.selection_revision != self.last_frame_selection_revision or
            selection_state != self.last_frame_selection_state or
            self.viewport_top_row != self.last_frame_selection_top_row;
        const metadata_changed = !self.frame_meta_valid or
            !std.meta.eql(metadata.render, self.last_frame_render) or
            metadata.mode_bits != self.last_frame_mode_bits or
            !std.mem.eql(u32, metadata.palette[0..], self.last_frame_palette[0..]);
        const geometry_changed = !self.frame_meta_valid or
            !std.meta.eql(geometry, self.last_frame_geometry) or
            alternate != self.last_frame_alt;
        const images_changed = !self.frame_meta_valid or
            metadata.images_generation != self.last_frame_placements_generation or
            metadata.inventory_generation != self.last_frame_inventory_generation;
        const delivery_changed = !self.frame_meta_valid or
            self.frame_payload_epoch != self.last_frame_payload_epoch;
        const row_changes = self.render_state.dirty != .false;
        const full = self.frame_port.needsFull() or
            geometry_changed or
            self.render_state.dirty == .full;
        const any_change = full or
            row_changes or
            metadata_changed or
            images_changed or
            delivery_changed or
            selection_changed or
            self.kitty_payload_pending;
        if (!any_change) return;

        var frame_metadata = metadata;
        const state_changed = geometry_changed or metadata_changed or images_changed or delivery_changed or selection_changed;
        frame_metadata.state_revision = if (!self.frame_meta_valid or state_changed)
            self.frame_state_revision +% 1
        else
            self.frame_state_revision;

        slot.frame.geometry = geometry;
        slot.frame.metadata = frame_metadata;
        slot.frame.viewport_top_row = self.viewport_top_row;

        for (self.scratch_kitty_placements.items) |placement| {
            try slot.placements.append(self.alloc, .{
                .image_id = placement.image_id,
                .placement_id = placement.placement_id,
                .image_generation = placement.image_generation,
                .x = placement.x,
                .y = placement.y,
                .cols = placement.cols,
                .rows = placement.rows,
                .offset_x = placement.offset_x,
                .offset_y = placement.offset_y,
                .dest_width = placement.dest_width,
                .dest_height = placement.dest_height,
                .source_x = placement.source_x,
                .source_y = placement.source_y,
                .source_width = placement.source_width,
                .source_height = placement.source_height,
                .image_width = placement.image_width,
                .image_height = placement.image_height,
                // Payloads are always normalized to straight RGBA8.
                .pixel_format = 0,
                .layer = placement.layer,
                .z = placement.z,
                ._reserved = 0,
            });
        }
        try slot.live_images.appendSlice(self.alloc, self.kitty_live_images.items);
        try self.materializeFramePayloads(slot);

        if (full) {
            for (0..self.render_state.rows) |row_index| {
                const storage = try slot.nextRowStorage(self.alloc);
                try self.materializeRowStorageFromRenderState(&self.render_state, storage, row_index);
            }
        } else if (self.render_state.dirty == .partial) {
            const row_data = self.render_state.row_data.slice();
            for (row_data.items(.dirty), 0..) |dirty, row_index| {
                if (!dirty) continue;
                const storage = try slot.nextRowStorage(self.alloc);
                try self.materializeRowStorageFromRenderState(&self.render_state, storage, row_index);
            }
        }

        const kind: ghostty.frame.FrameKind = if (full) .full else .partial;
        const seq = self.frame_seq +% 1;
        const base_seq: u64 = if (full) 0 else self.frame_port.lastConsumedSeq();
        self.frame_port.publish(slot, seq, base_seq, kind) catch |err| return err;
        if (self.frame_port.publishedSeq() != seq) {
            // Teardown raced the publish; the port reset the slot itself.
            return;
        }
        slot_owned = false;

        self.frame_seq = seq;
        self.last_frame_geometry = geometry;
        self.last_frame_render = frame_metadata.render;
        self.last_frame_mode_bits = frame_metadata.mode_bits;
        self.last_frame_palette = frame_metadata.palette;
        self.last_frame_placements_generation = frame_metadata.images_generation;
        self.last_frame_storage_generation = self.terminal.screens.active.kitty_images.generation;
        self.last_frame_alt = alternate;
        self.last_frame_inventory_generation = frame_metadata.inventory_generation;
        self.last_frame_payload_epoch = self.frame_payload_epoch;
        self.last_frame_selection_revision = self.selection_revision;
        self.last_frame_selection_state = selection_state;
        self.last_frame_selection_top_row = self.viewport_top_row;
        self.frame_state_revision = frame_metadata.state_revision;
        self.frame_meta_valid = true;

        for (slot.payloads.items) |payload| {
            if (self.findFramePayloadEntry(payload.image_id, payload.generation)) |index| {
                self.frame_payloads.items[index].delivered = true;
            }
        }
        if (full) self.frame_port.commitFullRequest();
        self.clearRenderStateDirty();
    }

    fn clearRenderStateDirty(self: *Session) void {
        self.render_state.dirty = .false;
        const row_data = self.render_state.row_data.slice();
        for (row_data.items(.dirty)) |*dirty| {
            dirty.* = false;
        }
    }

    fn kittyImageLayerValue(layer: ghostty.RenderState.ImageLayer) u8 {
        return switch (layer) {
            .below_background => ImageLayerBelowBackground,
            .below_text => ImageLayerBelowText,
            .above_text => ImageLayerAboveText,
        };
    }

    fn rebuildKittyPlacementsFromRenderState(
        self: *Session,
        rs: *const ghostty.RenderState,
        out: *std.ArrayListUnmanaged(FrameImagePlacement),
    ) !void {
        out.clearRetainingCapacity();
        const storage = &self.terminal.screens.active.kitty_images;
        if (self.terminal.cols == 0 or self.terminal.rows == 0) {
            return;
        }

        var it = rs.imagePlacementIterator();
        while (it.next()) |p| {
            if (p.image_id == 0) continue;
            if (p.width == 0 or p.height == 0) continue;
            const image = storage.images.getPtr(p.image_id) orelse continue;
            if (image.width == 0 or image.height == 0) continue;
            try out.append(self.alloc, .{
                .image_id = p.image_id,
                .placement_id = p.protocol.kitty.placement_id,
                .image_generation = p.image_generation,
                .x = p.x,
                .y = p.y,
                .cols = p.cols,
                .rows = p.rows,
                .offset_x = p.offset_x,
                .offset_y = p.offset_y,
                .dest_width = p.width,
                .dest_height = p.height,
                .source_x = p.source_x,
                .source_y = p.source_y,
                .source_width = p.source_width,
                .source_height = p.source_height,
                .image_width = image.width,
                .image_height = image.height,
                // Payloads are normalized to straight RGBA8.
                .pixel_format = 0,
                .layer = kittyImageLayerValue(p.layer),
                .z = p.z,
            });
        }

        // Keep the iterator order for equal (layer, z). Java relies on this order and does not sort.
        std.mem.sort(FrameImagePlacement, out.items, {}, struct {
            fn lessThan(_: void, a: FrameImagePlacement, b: FrameImagePlacement) bool {
                if (a.layer != b.layer) return a.layer < b.layer;
                return a.z < b.z;
            }
        }.lessThan);
    }

    fn rebuildKittyPlacements(self: *Session) !void {
        try self.rebuildKittyPlacementsFromRenderState(
            &self.render_state,
            &self.scratch_kitty_placements,
        );
    }

    fn buildViewportLinkScratch(self: *Session) !usize {
        self.scratch_viewport_link_records.clearRetainingCapacity();
        self.scratch_viewport_link_strings.clearRetainingCapacity();

        const row_data = self.render_state.row_data.slice();
        const row_pins = row_data.items(.pin);
        const row_cells = row_data.items(.cells);
        if (row_pins.len < self.render_state.rows or row_cells.len < self.render_state.rows) {
            ghostty_log.err("core fillViewportLinks row data mismatch session=0x{x} renderRows={} pinRows={} cellRows={}", .{
                @intFromPtr(self),
                self.render_state.rows,
                row_pins.len,
                row_cells.len,
            });
            return error.InvalidViewportLinks;
        }

        var string_table_bytes: usize = 0;
        const cols: usize = self.render_state.cols;
        var palette: [termux_palette_len]u32 = undefined;
        fillPalette(&palette, self);
        for (0..self.render_state.rows) |row_index| {
            const pin = row_pins[row_index];
            const page = pin.node.page();
            const cells = row_cells[row_index].slice().items(.raw);
            if (cells.len < cols) {
                ghostty_log.err("core fillViewportLinks cell data mismatch session=0x{x} row={} renderCols={} raw={}", .{
                    @intFromPtr(self),
                    row_index,
                    self.render_state.cols,
                    cells.len,
                });
                return error.InvalidViewportLinks;
            }

            var active_link: ?ViewportCellLink = null;
            var active_segment_start: usize = 0;
            var column: usize = 0;
            while (column < cols) {
                const raw_cell = cells[column];
                const display_width = cellDisplayWidth(raw_cell);
                if (display_width == 0) {
                    column += 1;
                    continue;
                }

                const link = viewportCellLinkForRowCell(page, pin.y, column, raw_cell);
                if (active_link) |current| {
                    if (link == null or link.?.id != current.id) {
                        try self.appendViewportLinkRecord(row_index, active_segment_start, column, current.uri,
                            pin, cells[active_segment_start], &palette, &string_table_bytes);
                        active_link = null;
                    }
                }
                if (active_link == null and link != null) {
                    active_link = link;
                    active_segment_start = column;
                }

                column += display_width;
            }

            if (active_link) |current| {
                try self.appendViewportLinkRecord(row_index, active_segment_start, cols, current.uri,
                    pin, cells[active_segment_start], &palette, &string_table_bytes);
            }
        }

        return string_table_bytes;
    }

    fn appendViewportLinkRecord(
        self: *Session,
        row_index: usize,
        start_column: usize,
        end_column_exclusive: usize,
        uri: []const u8,
        pin: ghostty.Pin,
        start_cell: ghostty.Cell,
        palette: *const [termux_palette_len]u32,
        string_table_bytes: *usize,
    ) !void {
        if (end_column_exclusive <= start_column or uri.len == 0) {
            return;
        }

        const string_ref = try self.internViewportLinkUri(uri, string_table_bytes);
        const underline = osc8UnderlineForCell(pin, start_cell, palette);
        try self.scratch_viewport_link_records.append(self.alloc, .{
            .row = std.math.cast(u32, row_index) orelse return error.InvalidViewportLinks,
            .start_column = std.math.cast(u32, start_column) orelse return error.InvalidViewportLinks,
            .end_column_exclusive = std.math.cast(u32, end_column_exclusive) orelse return error.InvalidViewportLinks,
            .string_offset = string_ref.offset,
            .string_length = string_ref.length,
            .flags = underline.flags,
            .underline_color = underline.color,
        });
    }

    fn internViewportLinkUri(
        self: *Session,
        uri: []const u8,
        string_table_bytes: *usize,
    ) !struct { offset: u32, length: u32 } {
        for (self.scratch_viewport_link_strings.items) |entry| {
            if (std.mem.eql(u8, entry.uri, uri)) {
                return .{
                    .offset = entry.offset,
                    .length = std.math.cast(u32, entry.uri.len) orelse return error.InvalidViewportLinks,
                };
            }
        }

        const offset = std.math.cast(u32, string_table_bytes.*) orelse return error.InvalidViewportLinks;
        try self.scratch_viewport_link_strings.append(self.alloc, .{
            .uri = uri,
            .offset = offset,
        });
        string_table_bytes.* += uri.len;
        return .{
            .offset = offset,
            .length = std.math.cast(u32, uri.len) orelse return error.InvalidViewportLinks,
        };
    }

    fn appendPendingOutput(self: *Session, bytes: []const u8) !void {
        if (bytes.len == 0) {
            return;
        }

        try self.pending_output.appendSlice(self.alloc, bytes);
        if (ghostty_log.enabled()) {
            ghostty_log.debug("core queued reply bytes={} pending={}", .{ bytes.len, self.pending_output.items.len });
        }
    }

    fn appendFocusReport(self: *Session) !void {
        var buffer: [ghostty.input.max_focus_encode_size]u8 = undefined;
        var writer: std.Io.Writer = .fixed(&buffer);
        try ghostty.input.encodeFocus(
            &writer,
            if (self.terminal.flags.focused) .gained else .lost,
        );
        try self.appendPendingOutput(writer.buffered());
    }

    fn clearPendingNotification(self: *Session) void {
        self.pending_notification_title.clearRetainingCapacity();
        self.pending_notification_body.clearRetainingCapacity();
    }

    fn replacePendingTitle(self: *Session, title: []const u8) !void {
        self.pending_title.clearRetainingCapacity();
        try self.pending_title.appendSlice(self.alloc, title);
        ghostty_log.debug("core queued title bytes={}", .{title.len});
    }

    fn replacePendingClipboard(self: *Session, text: []const u8) !void {
        self.pending_clipboard.clearRetainingCapacity();
        try self.pending_clipboard.appendSlice(self.alloc, text);
        ghostty_log.debug("core queued clipboard bytes={}", .{text.len});
    }

    fn replacePendingPwd(self: *Session, url: []const u8) !void {
        self.pending_pwd.clearRetainingCapacity();
        try self.pending_pwd.appendSlice(self.alloc, url);
        ghostty_log.debug("core queued pwd bytes={}", .{url.len});
    }

    fn replacePendingNotification(self: *Session, title: []const u8, body: []const u8) !void {
        self.clearPendingNotification();
        try self.pending_notification_title.appendSlice(self.alloc, title);
        try self.pending_notification_body.appendSlice(self.alloc, body);
        ghostty_log.debug("core queued desktop notification titleBytes={} bodyBytes={}", .{ title.len, body.len });
    }

    fn setProgress(self: *Session, state: ProgressState, progress: ?u8) void {
        self.progress_state = state;
        self.progress_value = if (progress) |value| value else -1;
        self.progress_generation +%= 1;
        self.progress_changed = true;
        ghostty_log.debug("core progress state={} value={} generation={}", .{ @backingInt(state), self.progress_value, self.progress_generation });
    }

    fn clearProgress(self: *Session) void {
        if (self.progress_state == .none and self.progress_value == -1) {
            return;
        }

        self.progress_state = .none;
        self.progress_value = -1;
        self.progress_generation +%= 1;
        self.progress_changed = true;
        ghostty_log.debug("core progress cleared generation={}", .{self.progress_generation});
    }

    fn programStatusReport(self: *Session, report: ghostty.osc.program_status.Report) !void {
        const id = report.readOption(.id) orelse "";
        if (report.state == .clear) {
            self.clearProgramRecords(if (id.len == 0) null else id);
            return;
        }

        const app = if (report.readOption(.app)) |value| try self.alloc.dupe(u8, value) else null;
        errdefer freeOptionalText(self.alloc, app);
        const title = try self.programStatusText(report, .title);
        errdefer freeOptionalText(self.alloc, title);
        const msg = try self.programStatusText(report, .msg);
        errdefer freeOptionalText(self.alloc, msg);

        // Each report replaces its record completely, so absent keys are cleared.
        const index = try self.programRecordIndexForUpdate(id);
        const record = &self.program_records.items[index];
        freeOptionalText(self.alloc, record.app);
        freeOptionalText(self.alloc, record.title);
        freeOptionalText(self.alloc, record.msg);
        record.state = report.state;
        record.kind = report.readOption(.kind);
        record.progress = report.readOption(.progress);
        record.app = app;
        record.title = title;
        record.msg = msg;
        self.program_tick +%= 1;
        record.updated = self.program_tick;
        self.program_changed = true;
        ghostty_log.debug("OSC7501 native report session=0x{x} id={s} state={s} records={}", .{ @intFromPtr(self), id, @tagName(report.state), self.program_records.items.len });
    }

    fn programStatusText(
        self: *Session,
        report: ghostty.osc.program_status.Report,
        comptime option: ghostty.osc.program_status.Option,
    ) !?[]u8 {
        if (report.readOption(option) == null) return null;
        var buffer: [ghostty.osc.program_status.max_msg_bytes]u8 = undefined;
        var writer: std.Io.Writer = .fixed(&buffer);
        try report.writeText(option, &writer);
        return try self.alloc.dupe(u8, writer.buffered());
    }

    fn programRecordIndex(self: *const Session, id: []const u8) ?usize {
        for (self.program_records.items, 0..) |record, index| {
            if (std.mem.eql(u8, record.id, id)) return index;
        }
        return null;
    }

    fn programRecordIndexForUpdate(self: *Session, id: []const u8) !usize {
        if (self.programRecordIndex(id)) |index| return index;
        if (self.program_records.items.len >= max_program_records) {
            var oldest: usize = 0;
            for (self.program_records.items, 0..) |record, index| {
                if (record.updated < self.program_records.items[oldest].updated) oldest = index;
            }
            self.freeProgramRecord(oldest);
        }

        const owned_id = try self.alloc.dupe(u8, id);
        errdefer self.alloc.free(owned_id);
        try self.program_records.append(self.alloc, .{ .id = owned_id, .state = .idle });
        return self.program_records.items.len - 1;
    }

    fn freeProgramRecord(self: *Session, index: usize) void {
        const record = self.program_records.swapRemove(index);
        self.alloc.free(record.id);
        freeOptionalText(self.alloc, record.app);
        freeOptionalText(self.alloc, record.title);
        freeOptionalText(self.alloc, record.msg);
    }

    /// Removes the addressed record and every record beneath it, or every record when `id` is null.
    fn clearProgramRecords(self: *Session, id: ?[]const u8) void {
        var removed: usize = 0;
        var index = self.program_records.items.len;
        while (index > 0) {
            index -= 1;
            if (id) |target| {
                if (!programIdIsWithin(self.program_records.items[index].id, target)) continue;
            }
            self.freeProgramRecord(index);
            self.program_changed = true;
            removed += 1;
        }
        ghostty_log.debug("OSC7501 native clear session=0x{x} id={s} removed={} records={}", .{ @intFromPtr(self), id orelse "*", removed, self.program_records.items.len });
    }

    /// Lifetime rules: a new shell prompt drops working and blocked records. Process exit also
    /// drops idle records, since no program is left to report them. Done and error survive both.
    fn dropProgramRecords(self: *Session, include_idle: bool) void {
        var removed: usize = 0;
        var index = self.program_records.items.len;
        while (index > 0) {
            index -= 1;
            const drop = switch (self.program_records.items[index].state) {
                .working, .blocked => true,
                .idle => include_idle,
                .done, .@"error", .clear => false,
            };
            if (!drop) continue;
            self.freeProgramRecord(index);
            self.program_changed = true;
            removed += 1;
        }
        ghostty_log.debug("OSC7501 native drop session=0x{x} includeIdle={} removed={} records={}", .{ @intFromPtr(self), include_idle, removed, self.program_records.items.len });
    }

    /// A child without `app` shows the nearest ancestor's app, as the spec requires.
    fn inheritedProgramApp(self: *const Session, index: usize) ?[]const u8 {
        const record = self.program_records.items[index];
        if (record.app) |app| return app;
        var candidate = record.id;
        while (std.mem.lastIndexOfScalar(u8, candidate, '/')) |slash| {
            candidate = candidate[0..slash];
            for (self.program_records.items) |parent| {
                if (!std.mem.eql(u8, parent.id, candidate)) continue;
                if (parent.app) |app| return app;
                break;
            }
        }
        return null;
    }

    /// Records as separator-delimited text: state, kind, progress, updated, id, app, title, msg.
    fn programStatusSnapshot(self: *Session) ![:0]u8 {
        var out: std.ArrayListUnmanaged(u8) = .empty;
        defer out.deinit(self.alloc);

        for (self.program_records.items, 0..) |record, index| {
            if (index > 0) try out.append(self.alloc, program_record_separator);
            try out.appendSlice(self.alloc, @tagName(record.state));
            try out.append(self.alloc, program_field_separator);
            if (record.kind) |kind| try out.appendSlice(self.alloc, @tagName(kind));
            try out.append(self.alloc, program_field_separator);
            if (record.progress) |progress| {
                var digits: [3]u8 = undefined;
                try out.appendSlice(self.alloc, try std.fmt.bufPrint(&digits, "{d}", .{progress}));
            }
            try out.append(self.alloc, program_field_separator);
            var updated_digits: [20]u8 = undefined;
            try out.appendSlice(self.alloc, try std.fmt.bufPrint(&updated_digits, "{d}", .{record.updated}));
            try out.append(self.alloc, program_field_separator);
            try out.appendSlice(self.alloc, record.id);
            try out.append(self.alloc, program_field_separator);
            if (self.inheritedProgramApp(index)) |app| try out.appendSlice(self.alloc, app);
            try out.append(self.alloc, program_field_separator);
            if (record.title) |title| try out.appendSlice(self.alloc, title);
            try out.append(self.alloc, program_field_separator);
            if (record.msg) |msg| try out.appendSlice(self.alloc, msg);
        }

        const owned = try self.alloc.allocSentinel(u8, out.items.len, 0);
        @memcpy(owned[0..out.items.len], out.items);
        ghostty_log.debug("OSC7501 native snapshot session=0x{x} records={} bytes={}", .{ @intFromPtr(self), self.program_records.items.len, out.items.len });
        return owned;
    }

    fn consumeOwnedUtf8(buffer: *std.ArrayListUnmanaged(u8), alloc: std.mem.Allocator) ?[:0]u8 {
        if (buffer.items.len == 0) {
            return null;
        }

        const owned = alloc.allocSentinel(u8, buffer.items.len, 0) catch return null;
        @memcpy(owned[0..buffer.items.len], buffer.items);
        buffer.clearRetainingCapacity();
        return owned;
    }

    fn consumeTitle(self: *Session) ?[:0]u8 {
        return consumeOwnedUtf8(&self.pending_title, self.alloc);
    }

    fn consumeClipboard(self: *Session) ?[:0]u8 {
        return consumeOwnedUtf8(&self.pending_clipboard, self.alloc);
    }

    fn consumePwd(self: *Session) ?[:0]u8 {
        return consumeOwnedUtf8(&self.pending_pwd, self.alloc);
    }

    fn consumeNotificationTitle(self: *Session) ?[:0]u8 {
        return consumeOwnedUtf8(&self.pending_notification_title, self.alloc);
    }

    fn consumeNotificationBody(self: *Session) ?[:0]u8 {
        return consumeOwnedUtf8(&self.pending_notification_body, self.alloc);
    }

    /// Decode the command line carried by OSC 133;C. Ghostty accepts either
    /// the printf-Q encoded cmdline option or the URL-encoded cmdline_url.
    fn setCurrentCommandLine(self: *Session, cmd: ghostty.osc.Command.SemanticPrompt) void {
        self.current_command_line.clearRetainingCapacity();
        var writer: std.Io.Writer.Allocating = .init(self.alloc);
        defer writer.deinit();
        cmd.writeCommandLine(&writer.writer) catch return;
        self.current_command_line.appendSlice(self.alloc, writer.written()) catch {};
    }

    /// Promote the current command line and record the error text from OSC 133;D.
    fn completeCommand(self: *Session, cmd: ghostty.osc.Command.SemanticPrompt) void {
        const previous_last = self.last_command_line;
        self.last_command_line = self.current_command_line;
        self.current_command_line = previous_last;
        self.current_command_line.clearRetainingCapacity();

        self.last_command_error.clearRetainingCapacity();
        if (cmd.readOption(.err)) |err| {
            self.last_command_error.appendSlice(self.alloc, err) catch {};
        }
    }

    /// Reset every OSC 133 command lifecycle field and cached command text.
    /// Used by terminal reset and state restore.
    fn resetCommandState(self: *Session) void {
        self.command_running = false;
        self.command_started_by_shell = false;
        self.last_command_had_start = false;
        self.command_start_generation = 0;
        self.command_start_time_millis = 0;
        self.command_started = false;
        self.last_command_exit_code = std.math.minInt(i32);
        self.last_command_generation = 0;
        self.command_ended = false;
        self.clearCommandText();
    }

    /// A new prompt arrived before OSC 133;D. Treat the running command as
    /// cancelled, but still emit a finish event so the UI cannot keep spinning.
    fn cancelRunningCommand(self: *Session) void {
        if (!self.command_running) return;
        self.last_command_had_start = self.command_started_by_shell;
        self.command_running = false;
        self.command_started_by_shell = false;
        self.last_command_exit_code = std.math.minInt(i32);
        self.last_command_generation +%= 1;
        self.command_ended = true;
    }

    /// OSC 133;C starts a command. A repeated C without D cancels the previous
    /// command first, so the UI sees a finish before the new start.
    fn startCommand(self: *Session) void {
        self.cancelRunningCommand();
        self.command_running = true;
        self.command_started_by_shell = true;
        self.command_start_generation +%= 1;
        const io = std.Io.Threaded.global_single_threaded.io();
        self.command_start_time_millis = std.Io.Clock.real.now(io).toMilliseconds();
        self.command_started = true;
    }

    /// OSC 133;D completes the running command and records its exit status.
    fn finishCommand(self: *Session, cmd: ghostty.osc.Command.SemanticPrompt) void {
        self.last_command_had_start = self.command_started_by_shell;
        self.command_running = false;
        self.command_started_by_shell = false;
        self.completeCommand(cmd);
        self.last_command_exit_code = cmd.readOption(.exit_code) orelse std.math.minInt(i32);
        self.last_command_generation +%= 1;
        self.command_ended = true;
    }

    fn clearCommandText(self: *Session) void {
        self.current_command_line.clearRetainingCapacity();
        self.last_command_line.clearRetainingCapacity();
        self.last_command_error.clearRetainingCapacity();
    }

    fn lastCommandLine(self: *const Session) ?[:0]u8 {
        if (self.last_command_line.items.len == 0) return null;
        return copyOwnedUtf8(self.alloc, self.last_command_line.items);
    }

    fn lastCommandError(self: *const Session) ?[:0]u8 {
        if (self.last_command_error.items.len == 0) return null;
        return copyOwnedUtf8(self.alloc, self.last_command_error.items);
    }

    fn copyOwnedUtf8(alloc: std.mem.Allocator, text: []const u8) ?[:0]u8 {
        const owned = alloc.allocSentinel(u8, text.len, 0) catch return null;
        @memcpy(owned[0..text.len], text);
        return owned;
    }

    fn drainPendingOutput(self: *Session, buffer: []u8) usize {
        if (buffer.len == 0 or self.pending_output.items.len == 0) {
            return 0;
        }

        const written = @min(buffer.len, self.pending_output.items.len);
        @memcpy(buffer[0..written], self.pending_output.items[0..written]);
        if (written == self.pending_output.items.len) {
            self.pending_output.clearRetainingCapacity();
            ghostty_log.debug("core drained pending output wrote={} remaining=0", .{written});
            return written;
        }

        const remaining = self.pending_output.items.len - written;
        std.mem.copyForwards(u8, self.pending_output.items[0..remaining], self.pending_output.items[written..]);
        self.pending_output.shrinkRetainingCapacity(remaining);
        ghostty_log.debug("core drained pending output wrote={} remaining={}", .{ written, remaining });
        return written;
    }

    fn hasPressedMouseButtons(self: *const Session) bool {
        return self.mouse_pressed_buttons != 0;
    }

    fn updatePressedMouseButtonsBeforeEncode(
        self: *Session,
        action: ghostty.input.MouseAction,
        button: ?ghostty.input.MouseButton,
    ) void {
        const resolved_button = button orelse return;
        if (resolved_button == .four or resolved_button == .five or resolved_button == .six or resolved_button == .seven) {
            return;
        }

        const shift: u4 = @intCast(@backingInt(resolved_button));
        const mask: u16 = @as(u16, 1) << shift;
        switch (action) {
            .press => self.mouse_pressed_buttons |= mask,
            .release => self.mouse_pressed_buttons &= ~mask,
            .motion => {},
        }
    }

    fn transcriptPoint(self: *const Session, column: i32, row: i32) ?ghostty.Point {
        const cols = std.math.cast(i32, self.terminal.cols) orelse return null;
        if (column < 0 or column >= cols) {
            return null;
        }

        return .{ .screen = .{
            .x = @intCast(column),
            .y = self.absoluteScreenRowForExternal(row),
        } };
    }

    fn selectionForExternalRange(
        self: *const Session,
        start_column: i32,
        start_row: i32,
        end_column: i32,
        end_row: i32,
    ) ?ghostty.Selection {
        const cols = std.math.cast(i32, self.terminal.cols) orelse return null;
        if (cols <= 0) {
            return null;
        }

        const clamped_start_col = std.math.clamp(start_column, 0, cols - 1);
        const clamped_end_col = std.math.clamp(end_column, 0, cols - 1);
        const start_pin = self.terminal.screens.active.pages.pin(.{ .screen = .{
            .x = @intCast(clamped_start_col),
            .y = self.absoluteScreenRowForExternal(start_row),
        } }) orelse return null;
        const end_pin = self.terminal.screens.active.pages.pin(.{ .screen = .{
            .x = @intCast(clamped_end_col),
            .y = self.absoluteScreenRowForExternal(end_row),
        } }) orelse return null;
        return ghostty.Selection.init(start_pin, end_pin, false);
    }

    fn selectedText(
        self: *Session,
        start_column: i32,
        start_row: i32,
        end_column: i32,
        end_row: i32,
        trim: bool,
    ) ?[:0]u8 {
        const selection = self.selectionForExternalRange(start_column, start_row, end_column, end_row) orelse return null;
        const text = self.terminal.screens.active.selectionString(self.alloc, .{
            .sel = selection,
            .trim = trim,
        }) catch return null;
        defer self.alloc.free(text);
        return copyOwnedUtf8(self.alloc, text);
    }

    /// Returns the full logical line for the given external row, including any
    /// soft-wrapped continuation rows, trimmed. This is used for scrollbar
    /// prompt labels so a command wrapped by the display width is not
    /// truncated to one visual row, and a mark landing on a continuation row
    /// still resolves to the start of its soft-wrapped line.
    fn promptLabelText(self: *Session, external_row: i32) ?[:0]u8 {
        const screen = self.terminal.screens.active;
        const row_pin = screen.pages.pin(.{ .screen = .{
            .x = 0,
            .y = self.absoluteScreenRowForExternal(external_row),
        } }) orelse return null;
        var start_pin = if (row_pin.rowAndCell().row.semantic_prompt == .prompt_continuation)
            softWrappedLineStart(row_pin)
        else
            row_pin;
        start_pin.x = 0;

        var end_pin = start_pin;
        while (true) {
            if (!end_pin.rowAndCell().row.wrap) break;
            const next = end_pin.down(1) orelse break;
            if (!next.rowAndCell().row.wrap_continuation) break;
            end_pin = next;
        }
        end_pin.x = end_pin.node.cols() - 1;

        const selection = ghostty.Selection.init(start_pin, end_pin, false);
        const text = screen.selectionString(self.alloc, .{
            .sel = selection,
            .trim = true,
        }) catch return null;
        // The selection string is already owned by self.alloc (the native allocator
        // the JNI layer frees with), so hand it over without an extra copy.
        return @constCast(text);
    }

    fn wordAtLocation(self: *Session, column: i32, row: i32) ?[:0]u8 {
        const point = self.transcriptPoint(column, row) orelse return null;
        const pin = self.terminal.screens.active.pages.pin(point) orelse return null;
        const selection = self.terminal.screens.active.selectWord(pin, &selection_default_word_boundaries) orelse return null;
        const text = self.terminal.screens.active.selectionString(self.alloc, .{
            .sel = selection,
            .trim = true,
        }) catch return null;
        defer self.alloc.free(text);
        return copyOwnedUtf8(self.alloc, text);
    }

    fn transcriptText(self: *Session, join_lines: bool, trim: bool) ?[:0]u8 {
        var writer: std.Io.Writer.Allocating = .init(self.alloc);
        defer writer.deinit();

        const top_left = self.terminal.screens.active.pages.getTopLeft(.screen);
        const bottom_right = self.terminal.screens.active.pages.getBottomRight(.screen) orelse return null;
        self.terminal.screens.active.dumpString(&writer.writer, .{
            .tl = top_left,
            .br = bottom_right,
            .unwrap = join_lines,
        }) catch return null;

        const raw = writer.toOwnedSlice() catch return null;
        errdefer self.alloc.free(raw);

        if (!trim) {
            const with_sentinel = self.alloc.allocSentinel(u8, raw.len, 0) catch return null;
            @memcpy(with_sentinel[0..raw.len], raw);
            self.alloc.free(raw);
            return with_sentinel;
        }

        const trimmed = std.mem.trim(u8, raw, &std.ascii.whitespace);
        const result = self.alloc.allocSentinel(u8, trimmed.len, 0) catch return null;
        @memcpy(result[0..trimmed.len], trimmed);
        self.alloc.free(raw);
        return result;
    }
};

fn nanoTimestamp() i128 {
    var ts: std.posix.timespec = undefined;
    const rc = std.posix.system.clock_gettime(.REALTIME, &ts);
    if (rc != 0) return 0;
    return @as(i128, ts.sec) * std.time.ns_per_s + ts.nsec;
}

fn elapsedNanos(start_ns: i128) u64 {
    return std.math.cast(u64, nanoTimestamp() - start_ns) orelse 0;
}

const Handler = struct {
    session: *Session,
    apc_handler: ghostty.apc.Handler = .{},

    pub fn deinit(self: *Handler) void {
        self.apc_handler.deinit();
    }

    pub fn vt(
        self: *Handler,
        comptime action: ghostty.StreamAction.Tag,
        value: ghostty.StreamAction.Value(action),
    ) void {
        self.vtFallible(action, value) catch {};
    }

    fn vtFallible(
        self: *Handler,
        comptime action: ghostty.StreamAction.Tag,
        value: ghostty.StreamAction.Value(action),
    ) !void {
        switch (action) {
            .print => try self.session.terminal.print(value.cp),
            .print_slice => try self.session.terminal.printSlice(value.cps),
            .print_repeat => try self.session.terminal.printRepeat(value),
            .bell => self.session.bell_pending = true,
            .backspace => self.session.terminal.backspace(),
            .horizontal_tab => self.horizontalTab(value),
            .horizontal_tab_back => self.horizontalTabBack(value),
            .linefeed => try self.session.terminal.index(),
            .carriage_return => self.session.terminal.carriageReturn(),
            .enquiry => {},
            .invoke_charset => self.session.terminal.invokeCharset(value.bank, value.charset, value.locking),
            .cursor_up => self.session.terminal.cursorUp(value.value),
            .cursor_down => self.session.terminal.cursorDown(value.value),
            .cursor_left => self.session.terminal.cursorLeft(value.value),
            .cursor_right => self.session.terminal.cursorRight(value.value),
            .cursor_pos => self.session.terminal.setCursorPos(value.row, value.col),
            .cursor_col => self.session.terminal.setCursorPos(self.session.terminal.screens.active.cursor.y + 1, value.value),
            .cursor_row => self.session.terminal.setCursorPos(value.value, self.session.terminal.screens.active.cursor.x + 1),
            .cursor_col_relative => self.session.terminal.setCursorPos(
                self.session.terminal.screens.active.cursor.y + 1,
                self.session.terminal.screens.active.cursor.x + 1 +| value.value,
            ),
            .cursor_row_relative => self.session.terminal.setCursorPos(
                self.session.terminal.screens.active.cursor.y + 1 +| value.value,
                self.session.terminal.screens.active.cursor.x + 1,
            ),
            .cursor_style => self.setCursorStyle(value),
            .erase_display_below => self.session.terminal.eraseDisplay(.below, value),
            .erase_display_above => self.session.terminal.eraseDisplay(.above, value),
            .erase_display_complete => self.session.terminal.eraseDisplay(.complete, value),
            .erase_display_scrollback => {
                self.session.terminal.eraseDisplay(.scrollback, value);
                self.session.markPromptRowsChanged();
            },
            .erase_display_scroll_complete => {
                self.session.terminal.eraseDisplay(.scroll_complete, value);
                self.session.markPromptRowsChanged();
            },
            .erase_line_right => self.session.terminal.eraseLine(.right, value),
            .erase_line_left => self.session.terminal.eraseLine(.left, value),
            .erase_line_complete => self.session.terminal.eraseLine(.complete, value),
            .erase_line_right_unless_pending_wrap => self.session.terminal.eraseLine(.right_unless_pending_wrap, value),
            .delete_chars => self.session.terminal.deleteChars(value),
            .erase_chars => self.session.terminal.eraseChars(value),
            .insert_lines => self.session.terminal.insertLines(value),
            .insert_blanks => self.session.terminal.insertBlanks(value),
            .delete_lines => self.session.terminal.deleteLines(value),
            .scroll_up => try self.session.terminal.scrollUp(value),
            .scroll_down => self.session.terminal.scrollDown(value),
            .tab_clear_current => self.session.terminal.tabClear(.current),
            .tab_clear_all => self.session.terminal.tabClear(.all),
            .tab_set => self.session.terminal.tabSet(),
            .tab_reset => self.session.terminal.tabReset(),
            .index => try self.session.terminal.index(),
            .next_line => {
                try self.session.terminal.index();
                self.session.terminal.carriageReturn();
            },
            .reverse_index => self.session.terminal.reverseIndex(),
            .full_reset => {
                self.session.terminal.fullReset();
                // RIS restores ghostty's default prompt-clearing behavior.
                self.session.terminal.flags.shell_redraws_prompt = .false;
                self.session.resetCommandState();
                self.session.prompt_rows_seen = false;
                self.session.clearProgramRecords(null);
                self.session.markPromptRowsChanged();
            },
            .soft_reset => self.session.terminal.softReset(),
            .set_mode => try self.setMode(value.mode, true),
            .reset_mode => try self.setMode(value.mode, false),
            .save_mode => self.session.terminal.modes.save(value.mode),
            .restore_mode => {
                const enabled = self.session.terminal.modes.restore(value.mode);
                try self.setMode(value.mode, enabled);
            },
            .request_mode => try self.requestMode(value.mode),
            .request_mode_unknown => try self.requestModeUnknown(value.mode, value.ansi),
            .top_and_bottom_margin => self.session.terminal.setTopAndBottomMargin(value.top_left, value.bottom_right),
            .left_and_right_margin => self.session.terminal.setLeftAndRightMargin(value.top_left, value.bottom_right),
            .left_and_right_margin_ambiguous => {
                if (self.session.terminal.modes.get(.enable_left_and_right_margin)) {
                    self.session.terminal.setLeftAndRightMargin(0, 0);
                } else {
                    self.session.terminal.saveCursor();
                }
            },
            .save_cursor => self.session.terminal.saveCursor(),
            .restore_cursor => self.session.terminal.restoreCursor(),
            .modify_key_format => self.session.terminal.flags.modify_other_keys_2 = value == .other_keys_numeric,
            .mouse_shift_capture => self.session.terminal.flags.mouse_shift_capture = if (value) .true else .false,
            .protected_mode_off => self.session.terminal.setProtectedMode(.off),
            .protected_mode_iso => self.session.terminal.setProtectedMode(.iso),
            .protected_mode_dec => self.session.terminal.setProtectedMode(.dec),
            .size_report => try self.sendSizeReport(value),
            .xtversion => try self.session.appendPendingOutput("\x1BP>|ghostty termux\x1B\\"),
            .device_attributes => try self.deviceAttributes(value),
            .device_status => try self.deviceStatus(value.request),
            .kitty_keyboard_query => try self.queryKittyKeyboard(),
            .kitty_keyboard_push => {
                self.session.kitty_keyboard_explicit = true;
                self.session.terminal.screens.active.kitty_keyboard.push(value.flags);
            },
            .kitty_keyboard_pop => {
                self.session.kitty_keyboard_explicit = true;
                self.session.terminal.screens.active.kitty_keyboard.pop(@intCast(value));
            },
            .kitty_keyboard_set => {
                self.session.kitty_keyboard_explicit = true;
                self.session.terminal.screens.active.kitty_keyboard.set(.set, value.flags);
            },
            .kitty_keyboard_set_or => {
                self.session.kitty_keyboard_explicit = true;
                self.session.terminal.screens.active.kitty_keyboard.set(.@"or", value.flags);
            },
            .kitty_keyboard_set_not => {
                self.session.kitty_keyboard_explicit = true;
                self.session.terminal.screens.active.kitty_keyboard.set(.not, value.flags);
            },
            .dcs_hook, .dcs_put, .dcs_unhook => {},
            .apc_start => self.apc_handler.start(),
            .apc_put => self.apc_handler.feed(self.session.alloc, value),
            .apc_put_slice => self.apc_handler.feedSlice(self.session.alloc, value.bytes),
            .apc_end => self.apcEnd(value.terminated),
            .end_hyperlink => self.session.terminal.screens.active.endHyperlink(),
            .active_status_display => self.session.terminal.status_display = value,
            .decaln => try self.session.terminal.decaln(),
            .window_title => try self.session.replacePendingTitle(value.title),
            .report_pwd => try self.session.replacePendingPwd(value.url),
            .resize_window, .osc_unknown, .request_xt_checksum, .xt_checksum_extension => {},
            .show_desktop_notification => try self.session.replacePendingNotification(value.title, value.body),
            .progress_report => self.progressReport(value),
            .program_status => try self.programStatus(value),
            .start_hyperlink => try self.session.terminal.screens.active.startHyperlink(value.uri, value.id),
            .clipboard_contents => try self.clipboardContents(value.kind, value.data),
            .mouse_shape => self.session.terminal.mouse_shape = value,
            .mouse_shape_reset => self.session.terminal.mouse_shape = .text,
            .configure_charset => self.session.terminal.configureCharset(value.slot, value.charset),
            .set_attribute => switch (value) {
                .unknown => {},
                else => try self.session.terminal.setAttribute(value),
            },
            .kitty_color_report, .kitty_clipboard, .kitty_dnd => {},
            .color_operation => try self.colorOperation(value.op, &value.requests, value.terminator),
            .semantic_prompt => {
                switch (value.action) {
                    .fresh_line_new_prompt => {
                        self.session.prompt_rows_seen = true;
                        self.session.dropProgramRecords(false);
                        self.session.markPromptRowsChanged();
                        self.session.cancelRunningCommand();
                    },
                    .new_command, .prompt_start => self.session.cancelRunningCommand(),
                    .end_input_start_output => {
                        self.session.startCommand();
                        self.session.setCurrentCommandLine(value);
                    },
                    .end_command => self.session.finishCommand(value),
                    else => {},
                }
                try self.session.terminal.semanticPrompt(value);
            },
            .title_push, .title_pop => {},
        }
    }

    fn apcEnd(self: *Handler, terminated: bool) void {
        var result = self.apc_handler.end() orelse return;
        defer result.deinit(self.session.alloc);
        switch (result) {
            .unknown => |*unknown| {
                if (terminated) _ = unknown;
            },
            .kitty => |*kitty_cmd| {
                const io = std.Io.Threaded.global_single_threaded.io();
                if (self.session.terminal.kittyGraphics(io, self.session.alloc, kitty_cmd)) |resp| {
                    var buf: [1024]u8 = undefined;
                    var writer: std.Io.Writer = .fixed(&buf);
                    resp.encode(&writer) catch return;
                    writer.writeByte(0) catch return;
                    const final = writer.buffered();
                    if (final.len > 1) {
                        self.session.appendPendingOutput(final[0 .. final.len - 1]) catch {};
                    }
                }
            },
            .glyph => |*glyph_req| {
                if (self.session.terminal.glyphProtocol(self.session.alloc, glyph_req)) |resp| {
                    var buf: [1024]u8 = undefined;
                    var writer: std.Io.Writer = .fixed(&buf);
                    resp.formatWire(&writer) catch return;
                    writer.writeByte(0) catch return;
                    const final = writer.buffered();
                    self.session.appendPendingOutput(final[0 .. final.len - 1]) catch {};
                }
            },
        }
    }

    fn horizontalTab(self: *Handler, count: u16) void {
        for (0..count) |_| {
            const x = self.session.terminal.screens.active.cursor.x;
            self.session.terminal.horizontalTab();
            if (x == self.session.terminal.screens.active.cursor.x) {
                break;
            }
        }
    }

    fn horizontalTabBack(self: *Handler, count: u16) void {
        for (0..count) |_| {
            const x = self.session.terminal.screens.active.cursor.x;
            self.session.terminal.horizontalTabBack();
            if (x == self.session.terminal.screens.active.cursor.x) {
                break;
            }
        }
    }

    fn setCursorStyle(self: *Handler, style: anytype) void {
        self.session.terminal.setCursorStyle(style);
        self.session.markRenderStateDirty();
    }

    fn setMode(self: *Handler, mode: ghostty.Mode, enabled: bool) !void {
        if (mode == .synchronized_output) {
            // Ghostty restarts its safety timer on every DECSET 2026, not only
            // when the bit flips. DECRST clears a request that was never seen.
            self.session.synchronized_output_set_pending = enabled;
        }
        self.session.terminal.modes.set(mode, enabled);
        switch (mode) {
            .reverse_colors => {
                self.session.terminal.flags.dirty.reverse_colors = true;
                self.session.colors_changed = true;
            },
            .origin => self.session.terminal.setCursorPos(1, 1),
            .enable_left_and_right_margin => if (!enabled) {
                self.session.terminal.scrolling_region.left = 0;
                self.session.terminal.scrolling_region.right = self.session.terminal.cols - 1;
            },
            .alt_screen_legacy => {
                try self.session.terminal.switchScreenMode(.@"47", enabled);
                self.session.markPromptRowsChanged();
            },
            .alt_screen => {
                try self.session.terminal.switchScreenMode(.@"1047", enabled);
                self.session.markPromptRowsChanged();
            },
            .alt_screen_save_cursor_clear_enter => {
                try self.session.terminal.switchScreenMode(.@"1049", enabled);
                self.session.markPromptRowsChanged();
            },
            .save_cursor => if (enabled) {
                self.session.terminal.saveCursor();
            } else {
                self.session.terminal.restoreCursor();
            },
            .mouse_event_x10 => self.session.terminal.flags.mouse_event = if (enabled) .x10 else .none,
            .mouse_event_normal => self.session.terminal.flags.mouse_event = if (enabled) .normal else .none,
            .mouse_event_button => self.session.terminal.flags.mouse_event = if (enabled) .button else .none,
            .mouse_event_any => self.session.terminal.flags.mouse_event = if (enabled) .any else .none,
            .mouse_format_utf8 => self.session.terminal.flags.mouse_format = if (enabled) .utf8 else .x10,
            .mouse_format_sgr => self.session.terminal.flags.mouse_format = if (enabled) .sgr else .x10,
            .mouse_format_urxvt => self.session.terminal.flags.mouse_format = if (enabled) .urxvt else .x10,
            .mouse_format_sgr_pixels => self.session.terminal.flags.mouse_format = if (enabled) .sgr_pixels else .x10,
            .focus_event => if (enabled) try self.session.appendFocusReport(),
            else => {},
        }
    }

    fn requestMode(self: *Handler, mode: ghostty.Mode) !void {
        const tag: ghostty.modes.ModeTag = @bitCast(@backingInt(mode));
        const code: u8 = if (self.session.terminal.modes.get(mode)) 1 else 2;
        var small: [32]u8 = undefined;
        const response = try std.fmt.bufPrint(
            &small,
            "\x1B[{s}{};{}$y",
            .{ if (tag.ansi) "" else "?", tag.value, code },
        );
        try self.session.appendPendingOutput(response);
    }

    fn requestModeUnknown(self: *Handler, mode_raw: u16, ansi: bool) !void {
        var small: [32]u8 = undefined;
        const response = try std.fmt.bufPrint(
            &small,
            "\x1B[{s}{};0$y",
            .{ if (ansi) "" else "?", mode_raw },
        );
        try self.session.appendPendingOutput(response);
    }

    fn deviceAttributes(self: *Handler, req: ghostty.DeviceAttributeReq) !void {
        switch (req) {
            .primary => try self.session.appendPendingOutput("\x1B[?64;1;2;6;9;15;18;21;22c"),
            .secondary => try self.session.appendPendingOutput("\x1B[>41;320;0c"),
            .tertiary => {},
        }
    }

    fn deviceStatus(self: *Handler, req: ghostty.device_status.Request) !void {
        switch (req) {
            .operating_status => try self.session.appendPendingOutput("\x1B[0n"),
            .cursor_position => {
                const row = self.session.terminal.screens.active.cursor.y + 1;
                const col = self.session.terminal.screens.active.cursor.x + 1;
                var small: [32]u8 = undefined;
                const response = try std.fmt.bufPrint(&small, "\x1B[{};{}R", .{ row, col });
                try self.session.appendPendingOutput(response);
            },
            // DECXCPR: Ghostty has no page memory, so the page is always 1.
            .cursor_position_extended => {
                const row = self.session.terminal.screens.active.cursor.y + 1;
                const col = self.session.terminal.screens.active.cursor.x + 1;
                var small: [32]u8 = undefined;
                const response = try std.fmt.bufPrint(&small, "\x1B[?{};{};1R", .{ row, col });
                try self.session.appendPendingOutput(response);
            },
            .color_scheme => {},
            .visibility => {},
        }
    }

    fn sendSizeReport(self: *Handler, style: ghostty.SizeReportStyle) !void {
        switch (style) {
            .csi_18_t => {
                var small: [32]u8 = undefined;
                const response = try std.fmt.bufPrint(&small, "\x1B[8;{};{}t", .{
                    self.session.terminal.rows,
                    self.session.terminal.cols,
                });
                try self.session.appendPendingOutput(response);
            },
            // XTWINOPS 19: the text area in characters, as Ghostty reports it (no physical size).
            .csi_19_t => {
                var small: [32]u8 = undefined;
                const response = try std.fmt.bufPrint(&small, "\x1B[9;{};{}t", .{
                    self.session.terminal.rows,
                    self.session.terminal.cols,
                });
                try self.session.appendPendingOutput(response);
            },
            .csi_14_t => try self.session.appendPendingOutput("\x1B[4;0;0t"),
            .csi_16_t => try self.session.appendPendingOutput("\x1B[6;0;0t"),
            .csi_21_t => {
                if (self.session.pending_title.items.len == 0) {
                    try self.session.appendPendingOutput("\x1B]l\x1B\\");
                } else {
                    var writer: std.Io.Writer.Allocating = .init(self.session.alloc);
                    defer writer.deinit();
                    try writer.writer.writeAll("\x1B]l");
                    try writer.writer.writeAll(self.session.pending_title.items);
                    try writer.writer.writeAll("\x1B\\");
                    const owned = try writer.toOwnedSlice();
                    defer self.session.alloc.free(owned);
                    try self.session.appendPendingOutput(owned);
                }
            },
        }
    }

    fn queryKittyKeyboard(self: *Handler) !void {
        var small: [32]u8 = undefined;
        const response = try std.fmt.bufPrint(&small, "\x1b[?{}u", .{
            self.session.terminal.screens.active.kitty_keyboard.current().int(),
        });
        try self.session.appendPendingOutput(response);
    }

    fn clipboardContents(self: *Handler, kind: u8, data: []const u8) !void {
        _ = kind;
        if (data.len == 1 and data[0] == '?') {
            return;
        }
        if (data.len == 0) {
            try self.session.replacePendingClipboard("");
            return;
        }

        const decoder = std.base64.standard.Decoder;
        const decoded_len = decoder.calcSizeForSlice(data) catch |err| {
            ghostty_log.warn("core clipboard invalid base64 size session=0x{x} err={any}", .{ @intFromPtr(self.session), err });
            return;
        };

        const decoded = try self.session.alloc.alloc(u8, decoded_len);
        defer self.session.alloc.free(decoded);
        decoder.decode(decoded, data) catch |err| switch (err) {
            error.InvalidPadding => {},
            else => {
                ghostty_log.warn("core clipboard invalid base64 decode session=0x{x} err={any}", .{ @intFromPtr(self.session), err });
                return;
            },
        };

        try self.session.replacePendingClipboard(decoded);
    }

    fn programStatus(self: *Handler, value: ghostty.osc.Command.ProgramStatus) !void {
        switch (value) {
            .query => |terminator| {
                ghostty_log.debug("OSC7501 native query session=0x{x}", .{@intFromPtr(self.session)});
                try self.session.appendPendingOutput("\x1b]7501;?");
                try self.session.appendPendingOutput(terminator.string());
            },
            .report => |report| try self.session.programStatusReport(report),
        }
    }

    fn progressReport(self: *Handler, value: ghostty.osc.Command.ProgressReport) void {
        switch (value.state) {
            .remove => self.session.clearProgress(),
            .set => self.session.setProgress(.set, value.progress),
            .@"error" => self.session.setProgress(.@"error", value.progress),
            .indeterminate => self.session.setProgress(.indeterminate, value.progress),
            .pause => self.session.setProgress(.pause, value.progress),
        }
    }

    fn colorOperation(
        self: *Handler,
        op: ghostty.osc.color.Operation,
        requests: *const ghostty.osc.color.List,
        terminator: ghostty.osc.Terminator,
    ) !void {
        _ = op;

        var writer: std.Io.Writer.Allocating = .init(self.session.alloc);
        defer writer.deinit();

        var it = requests.constIterator(0);
        while (it.next()) |req| {
            switch (req.*) {
                .set => |set| {
                    switch (set.target) {
                        .palette => |index| {
                            self.session.terminal.flags.dirty.palette = true;
                            self.session.terminal.colors.palette.set(index, set.color);
                        },
                        .dynamic => |dynamic| switch (dynamic) {
                            .foreground => self.session.terminal.colors.foreground.set(set.color),
                            .background => self.session.terminal.colors.background.set(set.color),
                            .cursor => self.session.terminal.colors.cursor.set(set.color),
                            else => {},
                        },
                        .special => {},
                    }
                    self.session.colors_changed = true;
                },
                .reset => |target| {
                    switch (target) {
                        .palette => |index| {
                            self.session.terminal.flags.dirty.palette = true;
                            self.session.terminal.colors.palette.reset(index);
                            self.session.colors_changed = true;
                        },
                        .dynamic => |dynamic| switch (dynamic) {
                            .foreground => {
                                self.session.terminal.colors.foreground.reset();
                                self.session.colors_changed = true;
                            },
                            .background => {
                                self.session.terminal.colors.background.reset();
                                self.session.colors_changed = true;
                            },
                            .cursor => {
                                self.session.terminal.colors.cursor.reset();
                                self.session.colors_changed = true;
                            },
                            else => {},
                        },
                        .special => {},
                    }
                },
                .reset_palette => {
                    self.session.terminal.flags.dirty.palette = true;
                    self.session.terminal.colors.palette.resetAll();
                    self.session.colors_changed = true;
                },
                .reset_special => {},
                .query => |kind| {
                    const color = switch (kind) {
                        .palette => |index| self.session.terminal.colors.palette.current[index],
                        .dynamic => |dynamic| switch (dynamic) {
                            .foreground => self.session.terminal.colors.foreground.get() orelse continue,
                            .background => self.session.terminal.colors.background.get() orelse continue,
                            .cursor => self.session.terminal.colors.cursor.get() orelse self.session.terminal.colors.foreground.get() orelse continue,
                            else => continue,
                        },
                        .special => continue,
                    };

                    switch (kind) {
                        .palette => |index| try writer.writer.print(
                            "\x1B]4;{d};rgb:{x:0>2}/{x:0>2}/{x:0>2}{s}",
                            .{ index, color.r, color.g, color.b, terminator.string() },
                        ),
                        .dynamic => |dynamic| try writer.writer.print(
                            "\x1B]{d};rgb:{x:0>2}/{x:0>2}/{x:0>2}{s}",
                            .{ @backingInt(dynamic), color.r, color.g, color.b, terminator.string() },
                        ),
                        .special => {},
                    }
                },
            }
        }

        const response = writer.written();
        if (response.len > 0) {
            try self.session.appendPendingOutput(response);
        }
    }
};

pub export fn termux_ghostty_session_create(
    columns: i32,
    rows: i32,
    transcript_rows: i32,
    cell_width_pixels: i32,
    cell_height_pixels: i32,
) ?*Session {
    const parsed_columns = parseCellCount(columns) orelse {
        ghostty_log.err("core create invalid columns={}", .{columns});
        return null;
    };
    const parsed_rows = parseCellCount(rows) orelse {
        ghostty_log.err("core create invalid rows={}", .{rows});
        return null;
    };
    const parsed_transcript_rows = parseTranscriptRows(transcript_rows) orelse {
        ghostty_log.err("core create invalid transcriptRows={}", .{transcript_rows});
        return null;
    };
    const parsed_cell_width_pixels = parsePixelCount(cell_width_pixels) orelse {
        ghostty_log.err("core create invalid cellWidthPixels={}", .{cell_width_pixels});
        return null;
    };
    const parsed_cell_height_pixels = parsePixelCount(cell_height_pixels) orelse {
        ghostty_log.err("core create invalid cellHeightPixels={}", .{cell_height_pixels});
        return null;
    };

    const session = native_allocator.create(Session) catch {
        ghostty_log.err("core create allocation failed cols={} rows={} transcript={}", .{ columns, rows, transcript_rows });
        return null;
    };
    errdefer native_allocator.destroy(session);

    const scrollback_bytes = estimatedScrollbackBytes(parsed_columns, parsed_transcript_rows);
    const colors = defaultTerminalColors();
    // Start from the struct's declared defaults instead of leaving every field
    // without an explicit initializer below undefined. Fields such as
    // prompt_rows_generation used to inherit allocator garbage and trip
    // safety checks in debug builds (and leak arbitrary values in release).
    session.* = .{
        .alloc = native_allocator,
        .terminal = undefined,
        .handler = undefined,
        .stream = undefined,
    };
    session.alloc = native_allocator;
    session.mutex = .{};
    session.renderer = ghostty.renderer_bridge.State.init(session.alloc);
    session.font_descs = .empty;
    session.frame_port = ghostty.frame.FramePort.init(session.alloc);
    session.presenter = null;
    session.scene_enabled = false;
    session.scene_notify_ctx = null;
    session.scene_notify_fn = null;
    session.scene_drop_notify_ctx = null;
    session.scene_drop_notify_fn = null;
    session.frame_payloads = .empty;
    session.frame_meta_valid = false;
    session.last_frame_geometry = .{};
    session.last_frame_render = .{};
    session.last_frame_mode_bits = 0;
    session.last_frame_palette = @splat(0);
    session.last_frame_placements_generation = 0;
    session.last_frame_storage_generation = 0;
    session.last_frame_alt = false;
    session.last_frame_inventory_generation = 0;
    session.last_frame_payload_epoch = 0;
    session.last_frame_selection_revision = 0;
    session.last_frame_selection_state = 0;
    session.last_frame_selection_top_row = 0;
    session.frame_payload_epoch = 0;
    session.frame_state_revision = 0;
    session.cursor_blinking_enabled = false;
    session.cursor_blink_state = true;
    session.frame_seq = 0;
    session.terminal = ghostty.Terminal.init(std.Io.Threaded.global_single_threaded.io(), session.alloc, .{
        .cols = parsed_columns,
        .rows = parsed_rows,
        .max_scrollback_bytes = scrollback_bytes,
        .colors = colors,
        // Match Ghostty's Unicode grapheme-width default so emoji sequences,
        // variation selectors, and ZWJ clusters occupy the cells they render in.
        .default_modes = .{ .grapheme_cluster = true },
    }) catch |err| {
        ghostty_log.err("core create terminal init failed err={any}", .{err});
        return null;
    };
    errdefer session.terminal.deinit(session.alloc);

    // Fish (and other shells with automatic OSC 133 integration) redraw the
    // prompt after SIGWINCH. Ghostty's default assumes the shell can redraw and
    // clears the bottom row before resize; fish does not send redraw=1, so the
    // prompt disappears for one frame while the IME animates. The embedder
    // owns the screen and preserves the prompt instead.
    session.terminal.flags.shell_redraws_prompt = .false;

    // Default-enable the kitty keyboard protocol (Ghostty's `keyboard-enhanced`
    // default: disambiguate escape codes + report event types) on both the
    // primary and alternate screens. This makes us answer the `CSI ? u` query
    // with non-zero flags so remote programs (tmux, vim, etc.) enable extended
    // keys and stop waiting `escape-time` / `timeoutlen` on a lone ESC. The
    // input layer then encodes ESC as `CSI 27u` for the terminal input path.
    session.terminal.screens.get(.primary).?.kitty_keyboard.push(.{
        .disambiguate = true,
        .report_events = true,
    });
    if (session.terminal.screens.get(.alternate)) |alt_screen| {
        alt_screen.kitty_keyboard.push(.{
            .disambiguate = true,
            .report_events = true,
        });
    }

    session.handler = .{ .session = session };
    session.stream = ghostty.Stream(*Handler).init(.{
        .handler = &session.handler,
        .allocator = session.alloc,
        .continuation_max_bytes = state_snapshot_continuation_max_bytes,
    });
    session.render_state = .empty;
    session.pending_output = .empty;
    session.pending_title = .empty;
    session.pending_clipboard = .empty;
    session.pending_pwd = .empty;
    session.pending_notification_title = .empty;
    session.pending_notification_body = .empty;
    session.scratch_utf16 = .empty;
    session.scratch_cell_lengths = .empty;
    session.scratch_cell_widths = .empty;
    session.scratch_cell_styles = .empty;
    session.scratch_cell_underline_colors = .empty;
    session.scratch_viewport_link_records = .empty;
    session.scratch_viewport_link_strings = .empty;
    session.scratch_kitty_placements = .empty;
    session.kitty_placements_valid = false;
    session.kitty_pending_placements_generation = 0;
    session.kitty_payload_pending = false;
    session.kitty_sent_screen_alt = false;
    session.kitty_sent_screen_initialized = false;
    session.kitty_inventory_generation = 0;
    session.kitty_inventory_storage_generation = 0;
    session.kitty_inventory_alt = false;
    session.kitty_inventory_valid = false;
    session.kitty_live_images = .empty;
    session.scratch_kitty_live_images = .empty;
    session.colors_changed = false;
    session.bell_pending = false;
    session.progress_state = .none;
    session.progress_value = -1;
    session.progress_generation = 0;
    session.progress_changed = false;
    session.program_records = .empty;
    session.program_tick = 0;
    session.program_changed = false;
    session.current_command_line = .empty;
    session.last_command_line = .empty;
    session.last_command_error = .empty;
    session.prompt_rows_generation = 0;
    session.prompt_rows_seen = false;
    session.prompt_rows_changed = false;
    session.synchronized_output_set_pending = false;
    session.resetCommandState();
    session.viewport_top_row = 0;
    session.render_state_needs_update = true;
    session.mouse_pressed_buttons = 0;
    session.mouse_last_cell = .{ .x = 0, .y = 0 };
    session.mouse_last_cell_valid = false;
    session.kitty_keyboard_explicit = false;
    session.selection_gesture = .init;
    session.selection_revision = 0;
    session.terminal.width_px = @as(u32, parsed_columns) * parsed_cell_width_pixels;
    session.terminal.height_px = @as(u32, parsed_rows) * parsed_cell_height_pixels;
    if (ghostty.sys.decode_png == null) {
        ghostty.sys.decode_png = &decodePngAlloc;
    }
    if (ghostty.sys.decode_zlib == null) {
        ghostty.sys.decode_zlib = &decodeZlibAlloc;
    }
    session.terminal.setKittyGraphicsSizeLimit(session.alloc, kitty_image_storage_limit);
    const tmp_dir = if (std.c.getenv("TMPDIR")) |ptr|
        std.mem.span(ptr)
    else
        "/data/data/com.termux/files/usr/tmp";
    session.terminal.setKittyGraphicsLoadingLimits(.{
        .file = true,
        .temporary_file = .{ .enabled = .{ .directory = tmp_dir } },
        .shared_memory = true,
    });

    ghostty_log.info("core create session=0x{x} cols={} rows={} transcript={} cellWidth={} cellHeight={} scrollbackBytes={}", .{ @intFromPtr(session), columns, rows, transcript_rows, cell_width_pixels, cell_height_pixels, scrollback_bytes });
    return session;
}

pub export fn termux_ghostty_session_destroy(session: ?*Session) void {
    const handle = session orelse return;
    // The Java owner stops and joins the worker before destroying, so no
    // concurrent session entry point can be in flight. Take the mutex to honor
    // the session-lock contract; the mutex storage is released with the handle.
    handle.lock();
    ghostty_log.info("core destroy session=0x{x}", .{@intFromPtr(handle)});
    handle.deinit();
    native_allocator.destroy(handle);
}

fn sessionScenePublished(ctx: ?*anyopaque, damage: ghostty.frame.SceneDamage) void {
    const self: *Session = @ptrCast(@alignCast(ctx.?));
    if (self.scene_notify_fn) |cb| cb(self.scene_notify_ctx, damage);
}

fn sessionSceneDropped(ctx: ?*anyopaque) void {
    const self: *Session = @ptrCast(@alignCast(ctx.?));
    if (self.scene_drop_notify_fn) |cb| cb(self.scene_drop_notify_ctx);
}

fn ensurePresenterLocked(self: *Session) !*ghostty.renderer_bridge.Presenter {
    if (self.presenter) |presenter| return presenter;
    const presenter = try ghostty.renderer_bridge.Presenter.create(self.alloc, &self.frame_port);
    errdefer presenter.destroy();
    presenter.setNotify(.{
        .ctx = self,
        .onPublished = sessionScenePublished,
        .onDropped = sessionSceneDropped,
    });
    // Bring the presenter up to date with any layout/config/fonts already
    // published to the worker-side state. Fonts must be forwarded too: a
    // presenter attached after `set_fonts` would otherwise stay in `.no_config`
    // forever.
    if (self.renderer.layout) |layout| _ = presenter.setLayout(layout);
    presenter.setConfig(self.renderer.config_generation, self.renderer.background_alpha);
    if (self.font_descs.items.len != 0) {
        const entries = self.font_descs.items;
        const descs = self.alloc.alloc(ghostty.renderer_bridge.FontDesc, entries.len) catch null;
        if (descs) |buf| {
            defer self.alloc.free(buf);
            for (entries, 0..) |entry, i| {
                buf[i] = entry.fromDesc();
            }
            const pixel_size = if (self.renderer.font_pixel_size != 0)
                self.renderer.font_pixel_size
            else if (self.renderer.layout) |layout|
                layout.text_size_px
            else
                0;
            if (!presenter.setFonts(buf, pixel_size, self.renderer.font_revision)) {
                ghostty_log.warn("core presenter initial fonts queue failed rev={} count={} px={}", .{ self.renderer.font_revision, entries.len, pixel_size });
            }
        }
    }
    self.presenter = presenter;
    return presenter;
}

/// Mark the explicit scene consumer active and install its direct buffers.
/// Returns 0 on success, -1 invalid buffers, -2 presenter creation failed.
pub fn termux_ghostty_session_set_scene_buffers(
    session: ?*Session,
    addrs: []const ?[*]u8,
    sizes: []const usize,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const presenter = ensurePresenterLocked(handle) catch |err| {
        ghostty_log.err("core scene presenter create failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -2;
    };
    _ = handle.frame_port.discardPending();
    if (!presenter.setSceneBuffers(addrs, sizes)) return -1;
    handle.scene_enabled = true;
    handle.frame_port.requestFull();
    return 0;
}

/// Stop the scene consumer, join the scene thread and drop the presenter.
/// Used on detach and before `Session.deinit` during teardown.
pub fn termux_ghostty_session_detach_scene(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    handle.scene_enabled = false;
    if (handle.presenter) |presenter| {
        handle.presenter = null;
        presenter.destroy();
    }
    handle.frame_port.requestFull();
}

/// Scene-only frame preparation driven by the worker. `prepareFrame()` is the
/// single dirty consumer; the presenter thread acquires the immutable frame
/// after `request_scene_frame` wakes it. Returns 1 when a previous pending
/// frame was still unacquired (the caller should retry after the presenter
/// consumes it), 0 otherwise.
pub fn termux_ghostty_session_prepare_scene_frame(session: ?*Session) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    if (!handle.scene_enabled) return -1;
    if (handle.presenter == null) return -1;
    const had_pending = handle.frame_port.hasPending();
    handle.prepareFrame() catch |err| {
        ghostty_log.err("core prepare_scene_frame failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -2;
    };
    return if (had_pending) 1 else 0;
}

/// Wake the presenter scene thread to consume the pending frame prepared by
/// the worker.
pub fn termux_ghostty_session_request_scene_frame(session: ?*Session) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    if (!handle.scene_enabled) return -1;
    const presenter = handle.presenter orelse return -1;
    presenter.requestFrame();
    return 0;
}

pub fn termux_ghostty_session_set_scene_notify(
    session: ?*Session,
    ctx: ?*anyopaque,
    callback: ?*const fn (?*anyopaque, ghostty.frame.SceneDamage) void,
) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    handle.scene_notify_ctx = ctx;
    handle.scene_notify_fn = callback;
}

pub fn termux_ghostty_session_set_scene_drop_notify(
    session: ?*Session,
    ctx: ?*anyopaque,
    callback: ?*const fn (?*anyopaque) void,
) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    handle.scene_drop_notify_ctx = ctx;
    handle.scene_drop_notify_fn = callback;
}

pub fn termux_ghostty_session_scene_presenter(session: ?*Session) ?*ghostty.renderer_bridge.Presenter {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    return handle.presenter;
}

/// Forward scene-thread cold-path queries/counters via the attached presenter.
pub fn termux_ghostty_session_scene_debug_info(session: ?*const Session, buf: []u8) []const u8 {
    const handle = session orelse return "scene=no-session";
    handle.lock();
    defer handle.unlock();
    const presenter = handle.presenter orelse return "scene=detached";
    return presenter.debugInfo(buf);
}

fn ensurePreviewLocked(self: *Session) !*PreviewContext {
    if (self.preview) |preview| return preview;
    const preview = try PreviewContext.init(self.alloc);
    self.preview = preview;
    return preview;
}

/// Install Java-owned direct preview scene buffers. A preview context is
/// created on first use and shares neither the live presenter nor the live
/// frame port.
pub fn termux_ghostty_session_preview_set_buffers(
    session: ?*Session,
    addrs: []const ?[*]u8,
    sizes: []const usize,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const preview = ensurePreviewLocked(handle) catch return -2;
    if (!preview.pool.setBuffers(addrs, sizes)) return -1;
    return 0;
}

pub fn termux_ghostty_session_preview_set_layout(
    session: ?*Session,
    value: ghostty.renderer_bridge.layout.Layout,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const preview = ensurePreviewLocked(handle) catch return -2;
    return preview.setLayout(value);
}

pub fn termux_ghostty_session_preview_set_fonts(
    session: ?*Session,
    descs: []const ghostty.renderer_bridge.FontDesc,
    pixel_size: u32,
    revision: u64,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const preview = ensurePreviewLocked(handle) catch return -2;
    return preview.setFonts(descs, pixel_size, revision);
}

pub fn termux_ghostty_session_preview_set_config(
    session: ?*Session,
    generation: u64,
    background_alpha: u8,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const preview = ensurePreviewLocked(handle) catch return -2;
    return preview.setConfig(generation, background_alpha);
}

/// Build and publish one full preview scene at an arbitrary top row. Returns
/// the acquired preview scene slot or negative on failure. Never consumes the
/// live viewport or the live dirty flags.
pub fn termux_ghostty_session_preview_render(session: ?*Session, top_row: i32) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const preview = handle.preview orelse return -1;
    return preview.render(handle, top_row);
}

pub fn termux_ghostty_session_preview_release(session: ?*Session, slot: i32) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    if (handle.preview) |preview| preview.pool.release(slot);
}

pub fn termux_ghostty_session_preview_bitmap_info(
    session: ?*const Session,
    kind: i32,
    id: u64,
    generation: u32,
) u64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    const preview = handle.preview orelse return 0;
    return preview.bitmapInfo(kind, id, generation);
}

pub fn termux_ghostty_session_preview_copy_bitmap(
    session: ?*const Session,
    kind: i32,
    id: u64,
    generation: u32,
    dst: []u8,
    out_width: *u32,
    out_height: *u32,
) i32 {
    const handle = session orelse return ghostty.renderer_bridge.bitmap_copy_missing;
    handle.lock();
    defer handle.unlock();
    const preview = handle.preview orelse return ghostty.renderer_bridge.bitmap_copy_missing;
    return preview.copyBitmap(kind, id, generation, dst, out_width, out_height);
}

pub fn termux_ghostty_session_preview_debug_info(session: ?*const Session, buf: []u8) []const u8 {
    const handle = session orelse return "preview=no-session";
    handle.lock();
    defer handle.unlock();
    const preview = handle.preview orelse return "preview=detached";
    return std.fmt.bufPrint(
        buf,
        "preview seq={} stateRev={} layoutGen={} fontRev={} fontPx={} configGen={} payloads={} placements={} buffers={}",
        .{
            preview.seq,
            preview.state_revision,
            preview.layout_generation,
            preview.font_revision,
            preview.font_pixel_size,
            preview.config_generation,
            preview.payloads.items.len,
            preview.placements.items.len,
            preview.pool.hasBuffers(),
        },
    ) catch "preview=overflow";
}

/// Publish the Java-authoritative layout (S2). Called from the worker
/// thread via JNI; the session mutex serializes it with other session entries.
pub fn termux_ghostty_session_set_layout(
    session: ?*Session,
    value: ghostty.renderer_bridge.layout.Layout,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    handle.renderer.setLayout(value) catch |err| {
        ghostty_log.warn("core set_layout failed err={any}", .{err});
        return -2;
    };
    if (handle.presenter) |presenter| {
        _ = presenter.setLayout(value);
    }
    handle.invalidateRendererFrames();
    return 0;
}

/// Publish the ordered font descriptor set (S2). Descriptor paths are copied
/// by the font provider before this returns, so the caller may release them.
pub fn termux_ghostty_session_set_fonts(
    session: ?*Session,
    descs: []const ghostty.renderer_bridge.FontDesc,
    pixel_size: u32,
    revision: u64,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    var new_descs: std.ArrayListUnmanaged(OwnedFontDesc) = .empty;
    new_descs.ensureTotalCapacity(handle.alloc, descs.len) catch {
        new_descs.deinit(handle.alloc);
        return -2;
    };
    for (descs) |desc| {
        const path = handle.alloc.dupe(u8, desc.path) catch {
            for (new_descs.items) |owned| handle.alloc.free(owned.path);
            new_descs.deinit(handle.alloc);
            return -2;
        };
        new_descs.appendAssumeCapacity(.{
            .path = path,
            .face_index = desc.face_index,
            .style = desc.style,
            .fallback = desc.fallback,
            .order = desc.order,
            .weight = desc.weight,
            .italic = desc.italic,
            .source = desc.source,
        });
    }
    handle.renderer.setFonts(descs, pixel_size, revision) catch |err| {
        for (new_descs.items) |owned| handle.alloc.free(owned.path);
        new_descs.deinit(handle.alloc);
        ghostty_log.warn("core set_fonts failed err={any} count={} px={} rev={}", .{ err, descs.len, pixel_size, revision });
        return if (err == error.RendererDisabled) -3 else -2;
    };
    if (handle.presenter) |presenter| {
        if (!presenter.setFonts(descs, pixel_size, revision)) {
            ghostty_log.warn("core set_fonts presenter queue failed rev={} count={} px={}", .{ revision, descs.len, pixel_size });
        }
    }
    for (handle.font_descs.items) |owned| handle.alloc.free(owned.path);
    handle.font_descs.deinit(handle.alloc);
    handle.font_descs = new_descs;
    handle.invalidateRendererFrames();
    ghostty_log.info("core set_fonts rev={} count={} px={} loaded={}", .{ revision, descs.len, pixel_size, handle.renderer.loadedFontCount() });
    return 0;
}

/// Renderer diagnostics for S2 verification. Writes into `buf` and returns a
/// slice of it; the caller must not use it after releasing the session.
pub fn termux_ghostty_session_renderer_debug_info(
    session: ?*const Session,
    buf: []u8,
) []const u8 {
    const handle = session orelse return "renderer=no-session";
    handle.lock();
    defer handle.unlock();
    return handle.renderer.debugInfo(buf);
}

pub export fn termux_ghostty_session_set_config(
    session: ?*Session,
    generation: u64,
    background_alpha: u8,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    if (handle.renderer.config_generation == generation and
        handle.renderer.background_alpha == background_alpha)
    {
        return 0;
    }
    handle.renderer.setConfig(generation, background_alpha);
    if (handle.presenter) |presenter| presenter.setConfig(generation, background_alpha);
    handle.invalidateRendererFrames();
    return 0;
}

pub export fn termux_ghostty_session_set_paused(session: ?*Session, paused: bool) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    if (handle.frame_port.portState() == .draining) return;
    const was_paused = handle.frame_port.portState() == .paused;
    if (was_paused == paused) return;
    handle.frame_port.setPaused(paused);
    if (handle.presenter) |presenter| presenter.setVisible(!paused);
    handle.frame_port.requestFull();
    handle.resetFramePayloadDelivery();
    if (paused) {
        handle.releaseFramePayloadCache();
        handle.resetKittyAnimationClock();
    }
}

pub export fn termux_ghostty_session_set_cursor_blinking_enabled(
    session: ?*Session,
    enabled: bool,
) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    if (handle.cursor_blinking_enabled == enabled) return;
    handle.cursor_blinking_enabled = enabled;
}

pub export fn termux_ghostty_session_set_cursor_blink_state(
    session: ?*Session,
    visible: bool,
) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    if (handle.cursor_blink_state == visible) return;
    handle.cursor_blink_state = visible;
}

pub fn termux_ghostty_session_frame_debug_info(
    session: ?*const Session,
    buf: []u8,
) []const u8 {
    const handle = session orelse return "frame=no-session";
    handle.lock();
    defer handle.unlock();
    const state = switch (handle.frame_port.portState()) {
        .open => "open",
        .paused => "paused",
        .draining => "draining",
    };
    const dirty = switch (handle.render_state.dirty) {
        .false => "false",
        .partial => "partial",
        .full => "full",
    };
    return std.fmt.bufPrint(
        buf,
        "frame state={s} seq={} published={} consumed={} applied={} pending={} dirty={s} metaValid={} payloadEpoch={} payloadCache={} kittyGen={} inventoryGen={}",
        .{
            state,
            handle.frame_seq,
            handle.frame_port.publishedSeq(),
            handle.frame_port.lastConsumedSeq(),
            handle.frame_port.lastAppliedSeq(),
            handle.frame_port.hasPending(),
            dirty,
            handle.frame_meta_valid,
            handle.frame_payload_epoch,
            handle.frame_payloads.items.len,
            handle.last_frame_placements_generation,
            handle.last_frame_inventory_generation,
        },
    ) catch "frame=overflow";
}

pub export fn termux_ghostty_session_reset(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    ghostty_log.debug("core reset session=0x{x}", .{@intFromPtr(handle)});
    handle.selection_gesture.reset(&handle.terminal);
    handle.terminal.screens.active.clearSelection();
    handle.selection_revision +%= 1;
    handle.terminal.fullReset();
    handle.terminal.flags.shell_redraws_prompt = .false;
    handle.resetCommandState();
    handle.prompt_rows_seen = false;
    handle.clearProgramRecords(null);
    handle.viewport_top_row = 0;
    handle.markRenderStateDirty();
    handle.markPromptRowsChanged();
    handle.resetTransientState();
    handle.requestFullFrameRefresh();
}

pub export fn termux_ghostty_session_program_status_snapshot(session: ?*Session) ?[*:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const owned = handle.programStatusSnapshot() catch return null;
    return owned.ptr;
}

pub export fn termux_ghostty_session_program_status_process_ended(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    ghostty_log.debug("OSC7501 native processEnded session=0x{x}", .{@intFromPtr(handle)});
    handle.dropProgramRecords(true);
}

pub export fn termux_ghostty_session_set_color_scheme(
    session: ?*Session,
    colors: [*]const i32,
    length: usize,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    if (length < termux_palette_len) {
        ghostty_log.err("core set_color_scheme invalid length={} session=0x{x}", .{ length, @intFromPtr(handle) });
        return -1;
    }

    var palette: ghostty.color.Palette = undefined;
    for (&palette, 0..) |*entry, index| {
        entry.* = argbToRgb(@bitCast(colors[index]));
    }

    const next_palette = ghostty.color.DynamicPalette.init(handle.alloc, palette) catch return -1;
    handle.terminal.colors.palette.deinit(handle.alloc);
    handle.terminal.colors.palette = next_palette;
    handle.terminal.colors.foreground = .init(argbToRgb(@bitCast(colors[@intCast(termux_default_foreground)])));
    handle.terminal.colors.background = .init(argbToRgb(@bitCast(colors[@intCast(termux_default_background)])));
    handle.terminal.colors.cursor = .init(argbToRgb(@bitCast(colors[@intCast(termux_default_cursor)])));
    handle.terminal.flags.dirty.palette = true;
    handle.markRenderStateDirty();
    handle.requestFullFrameRefresh();
    ghostty_log.debug("core set_color_scheme session=0x{x}", .{@intFromPtr(handle)});
    return 0;
}

pub export fn termux_ghostty_session_set_default_cursor_style(
    session: ?*Session,
    style: i32,
) i32 {
    const handle = session orelse return -1;
    const configured: ghostty.Screen.CursorStyle = switch (style) {
        0 => .block,
        1 => .underline,
        2 => .bar,
        3 => .block_hollow,
        else => {
            ghostty_log.err("core set_default_cursor_style invalid style={} session=0x{x}", .{ style, @intFromPtr(handle) });
            return -1;
        },
    };
    handle.terminal.setDefaultCursorStyle(configured);
    handle.markRenderStateDirty();
    handle.requestFullFrameRefresh();
    return 0;
}

pub export fn termux_ghostty_session_set_default_cursor_blink(
    session: ?*Session,
    blink: bool,
) i32 {
    const handle = session orelse return -1;
    handle.terminal.setDefaultCursorBlink(blink);
    handle.markRenderStateDirty();
    handle.requestFullFrameRefresh();
    return 0;
}

pub export fn termux_ghostty_session_resize(
    session: ?*Session,
    columns: i32,
    rows: i32,
    cell_width_pixels: i32,
    cell_height_pixels: i32,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const parsed_columns = parseCellCount(columns) orelse {
        ghostty_log.err("core resize invalid columns={} session=0x{x}", .{ columns, @intFromPtr(handle) });
        return -1;
    };
    const parsed_rows = parseCellCount(rows) orelse {
        ghostty_log.err("core resize invalid rows={} session=0x{x}", .{ rows, @intFromPtr(handle) });
        return -1;
    };
    const parsed_cell_width_pixels = parsePixelCount(cell_width_pixels) orelse {
        ghostty_log.err("core resize invalid cellWidthPixels={} session=0x{x}", .{ cell_width_pixels, @intFromPtr(handle) });
        return -1;
    };
    const parsed_cell_height_pixels = parsePixelCount(cell_height_pixels) orelse {
        ghostty_log.err("core resize invalid cellHeightPixels={} session=0x{x}", .{ cell_height_pixels, @intFromPtr(handle) });
        return -1;
    };

    const before_selection = handle.selectionSignature();
    const before_selection_state = handle.selectionGestureState();
    handle.terminal.resize(handle.alloc, .{
        .cols = parsed_columns,
        .rows = parsed_rows,
        .cell_size_px = .{
            .width = parsed_cell_width_pixels,
            .height = parsed_cell_height_pixels,
        },
    }) catch |err| {
        ghostty_log.err("core resize failed session=0x{x} cols={} rows={} err={any}", .{ @intFromPtr(handle), columns, rows, err });
        return -1;
    };
    handle.selection_gesture.reset(&handle.terminal);
    handle.terminal.width_px = @as(u32, parsed_columns) * parsed_cell_width_pixels;
    handle.terminal.height_px = @as(u32, parsed_rows) * parsed_cell_height_pixels;
    handle.viewport_top_row = handle.clampExternalTopRow(handle.viewport_top_row);
    const after_selection = handle.selectionSignature();
    const after_selection_state = handle.selectionGestureState();
    // A resize can clear or reflow the selection while leaving identical
    // endpoints, so bump whenever a selection existed before or after the
    // resize or when the gesture state changed.
    if (before_selection.present
        or after_selection.present
        or !before_selection.eql(after_selection)
        or before_selection_state != after_selection_state)
    {
        handle.selection_revision +%= 1;
    }
    handle.markRenderStateDirty();
    handle.markPromptRowsChanged();
    ghostty_log.debug("core resize session=0x{x} cols={} rows={} cellWidth={} cellHeight={}", .{ @intFromPtr(handle), columns, rows, cell_width_pixels, cell_height_pixels });
    return 0;
}

pub export fn termux_ghostty_session_queue_mouse_event(
    session: ?*Session,
    action: i32,
    button: i32,
    modifiers: i32,
    surface_x: f32,
    surface_y: f32,
    screen_width_px: i32,
    screen_height_px: i32,
    cell_width_px: i32,
    cell_height_px: i32,
    padding_top_px: i32,
    padding_right_px: i32,
    padding_bottom_px: i32,
    padding_left_px: i32,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();

    const mapped_action = mouseActionFromJava(action) catch |err| {
        ghostty_log.err("core queueMouse invalid action={} session=0x{x} err={any}", .{ action, @intFromPtr(handle), err });
        return -1;
    };
    const mapped_button = mouseButtonFromJava(button) catch |err| {
        ghostty_log.err("core queueMouse invalid button={} session=0x{x} err={any}", .{ button, @intFromPtr(handle), err });
        return -1;
    };
    const size = mouseSizeFromJava(
        screen_width_px,
        screen_height_px,
        cell_width_px,
        cell_height_px,
        padding_top_px,
        padding_right_px,
        padding_bottom_px,
        padding_left_px,
    ) catch |err| {
        ghostty_log.err("core queueMouse invalid size session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -1;
    };

    handle.updatePressedMouseButtonsBeforeEncode(mapped_action, mapped_button);

    var last_cell: ?ghostty.Coordinate = if (handle.mouse_last_cell_valid) handle.mouse_last_cell else null;
    var options: ghostty.input.MouseEncodeOptions = .fromTerminal(&handle.terminal, size);
    options.any_button_pressed = handle.hasPressedMouseButtons();
    options.last_cell = &last_cell;

    var buffer: [64]u8 = undefined;
    var writer: std.Io.Writer = .fixed(&buffer);
    ghostty.input.encodeMouse(&writer, .{
        .action = mapped_action,
        .button = mapped_button,
        .mods = keyModsFromJava(modifiers),
        .pos = .{
            .x = surface_x,
            .y = surface_y,
        },
    }, options) catch |err| {
        ghostty_log.err("core queueMouse encode failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -1;
    };

    const written = writer.buffered();
    if (written.len == 0) {
        return 0;
    }

    handle.appendPendingOutput(written) catch |err| {
        ghostty_log.err("core queueMouse append failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -1;
    };
    if (last_cell) |cell| {
        handle.mouse_last_cell = cell;
        handle.mouse_last_cell_valid = true;
    } else {
        handle.mouse_last_cell = .{ .x = 0, .y = 0 };
        handle.mouse_last_cell_valid = false;
    }

    return std.math.cast(i32, written.len) orelse -1;
}

pub export fn termux_ghostty_session_set_focus(
    session: ?*Session,
    focused: bool,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    handle.terminal.flags.focused = focused;

    if (!handle.terminal.modes.get(.focus_event)) {
        return 0;
    }

    handle.appendFocusReport() catch |err| {
        ghostty_log.err("core setFocus append failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -1;
    };
    return 1;
}

pub export fn termux_ghostty_session_append(
    session: ?*Session,
    data: ?[*]const u8,
    len: usize,
) u32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    const bytes = data orelse return 0;
    if (len == 0) {
        return 0;
    }

    const old_cursor_row = handle.cursorRow();
    const old_cursor_col = handle.cursorCol();
    const old_mode_bits = handle.modeBits();
    const old_reverse = handle.reverseVideo();
    const old_alt = handle.alternateBufferActive();
    const old_screen_key = handle.terminal.screens.active_key;
    const old_selection = handle.selectionSignature();
    const old_selection_state = handle.selectionGestureState();
    const old_transcript_rows = handle.activeTranscriptRows();
    // Automatic scrollback pruning removes whole pages from the front without
    // going through an OSC 133 or erase sequence. External prompt rows stay
    // correct when pages are trimmed, but the worker must refill so marks that
    // fell out of the retained history disappear. Comparing the first page's
    // generation detects that trim even when net transcript growth is zero.
    const old_first_page_serial = if (handle.terminal.screens.active.pages.pages.first) |first|
        first.serial
    else
        0;

    handle.colors_changed = false;
    handle.bell_pending = false;
    handle.progress_changed = false;
    handle.program_changed = false;
    handle.command_ended = false;
    handle.command_started = false;
    handle.prompt_rows_changed = false;

    handle.stream.nextSlice(bytes[0..len]);
    handle.markRenderStateDirty();

    const new_screen_key = handle.terminal.screens.active_key;
    if (old_screen_key != new_screen_key) {
        handle.selection_gesture.reset(&handle.terminal);
    }
    const new_selection = handle.selectionSignature();
    if (!old_selection.eql(new_selection) or handle.selectionGestureState() != old_selection_state) {
        handle.selection_revision +%= 1;
        handle.markRenderStateDirty();
    }

    const new_transcript_rows = handle.activeTranscriptRows();
    const new_first_page_serial = if (handle.terminal.screens.active.pages.pages.first) |first|
        first.serial
    else
        0;
    if (old_first_page_serial != new_first_page_serial and handle.prompt_rows_seen) {
        handle.markPromptRowsChanged();
    }
    if (new_transcript_rows > old_transcript_rows and handle.viewport_top_row < 0) {
        // Keep the scrolled-up viewport over the same history rows while output streams.
        const added_rows = std.math.cast(i32, new_transcript_rows - old_transcript_rows) orelse std.math.maxInt(i32);
        const max_history = std.math.cast(i32, new_transcript_rows) orelse std.math.maxInt(i32);
        handle.viewport_top_row = @max(-max_history, handle.viewport_top_row - added_rows);
    }

    var result: u32 = append_result_screen_changed;
    if (old_cursor_row != handle.cursorRow() or old_cursor_col != handle.cursorCol()) {
        result |= append_result_cursor_changed;
    }
    if (old_mode_bits != handle.modeBits() or old_reverse != handle.reverseVideo() or old_alt != handle.alternateBufferActive()) {
        result |= append_result_cursor_changed;
    }
    if (old_transcript_rows != new_transcript_rows) {
        result |= append_result_screen_changed;
    }
    if (handle.pending_title.items.len > 0) {
        result |= append_result_title_changed;
    }
    if (handle.pending_clipboard.items.len > 0) {
        result |= append_result_clipboard_copy;
    }
    if (handle.pending_pwd.items.len > 0) {
        result |= append_result_pwd_changed;
    }
    if (handle.pending_notification_title.items.len > 0 or handle.pending_notification_body.items.len > 0) {
        result |= append_result_desktop_notification;
    }
    if (handle.colors_changed) {
        result |= append_result_colors_changed;
    }
    if (handle.bell_pending) {
        result |= append_result_bell;
    }
    if (handle.progress_changed) {
        result |= append_result_progress;
    }
    if (handle.program_changed) {
        result |= append_result_program_status;
    }
    if (handle.command_ended) {
        result |= append_result_command_end;
    }
    if (handle.command_started) {
        result |= append_result_command_start;
    }
    if (handle.prompt_rows_changed) {
        result |= append_result_prompt_rows_changed;
    }
    if (handle.pending_output.items.len > 0) {
        result |= append_result_reply_bytes_available;
    }

    if (log_append_summary and ghostty_log.enabled()) {
        ghostty_log.debug(
            "core append session=0x{x} len={} result=0x{x} cursor={}x{} transcriptRows={} pendingOut={} titleBytes={} clipboardBytes={} notificationTitleBytes={} notificationBodyBytes={} progressState={} progressValue={} progressGeneration={}",
            .{
                @intFromPtr(handle),
                len,
                result,
                handle.cursorRow(),
                handle.cursorCol(),
                handle.activeTranscriptRows(),
                handle.pending_output.items.len,
                handle.pending_title.items.len,
                handle.pending_clipboard.items.len,
                handle.pending_notification_title.items.len,
                handle.pending_notification_body.items.len,
                @backingInt(handle.progress_state),
                handle.progress_value,
                handle.progress_generation,
            },
        );
    }

    return result;
}

pub export fn termux_ghostty_session_compression_activity(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.terminal.compressionActivity();
}

pub export fn termux_ghostty_session_compress_scrollback(session: ?*Session) i32 {
    const handle = session orelse return compression_result_unsupported;
    handle.lock();
    defer handle.unlock();
    return switch (handle.terminal.compress(.incremental)) {
        .unsupported => compression_result_unsupported,
        .pending => compression_result_pending,
        .complete => compression_result_complete,
    };
}

pub export fn termux_ghostty_session_capture_state_snapshot(
    session: ?*Session,
    out_len: ?*usize,
) ?[*]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const length = out_len orelse return null;
    length.* = 0;

    const snapshot = handle.captureStateSnapshot() catch |err| {
        ghostty_log.err("core state snapshot capture failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return null;
    };
    length.* = snapshot.len;
    return snapshot.ptr;
}

pub export fn termux_ghostty_session_free_state_snapshot(
    data: ?[*]u8,
    len: usize,
) void {
    const bytes = data orelse return;
    native_allocator.free(bytes[0..len]);
}

pub export fn termux_ghostty_session_restore_state_snapshot(
    session: ?*Session,
    data: ?[*]const u8,
    len: usize,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const bytes = data orelse return -1;
    if (len == 0) return -1;

    handle.restoreStateSnapshot(bytes[0..len]) catch |err| {
        ghostty_log.err("core state snapshot restore failed session=0x{x} bytes={} err={any}", .{ @intFromPtr(handle), len, err });
        return -1;
    };
    return 0;
}

pub export fn termux_ghostty_session_drain_pending_output(
    session: ?*Session,
    buffer: ?[*]u8,
    capacity: usize,
) usize {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    const out = buffer orelse return 0;
    return handle.drainPendingOutput(out[0..capacity]);
}

pub export fn termux_ghostty_session_set_viewport_top_row(
    session: ?*Session,
    top_row: i32,
) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.setViewportTopRow(top_row);
}

pub export fn termux_ghostty_session_get_viewport_top_row(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return handle.viewport_top_row;
}

pub export fn termux_ghostty_session_request_full_frame_refresh(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    handle.requestFullFrameRefresh();
}

pub export fn termux_ghostty_session_invalidate_image_payload(
    session: ?*Session,
    image_id: u32,
    image_generation: u64,
) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    var matched = false;
    if (handle.findFramePayloadEntry(image_id, image_generation)) |index| {
        handle.frame_payloads.items[index].delivered = false;
        matched = true;
    }
    if (matched) {
        handle.frame_payload_epoch +%= 1;
        handle.kitty_payload_pending = true;
        handle.frame_port.requestFull();
            handle.markRenderStateDirty();
    }
}

pub export fn termux_ghostty_session_reset_image_payloads(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    handle.releaseFramePayloadCache();
    handle.frame_payload_epoch +%= 1;
    handle.kitty_payload_pending = true;
    handle.frame_port.requestFull();
    handle.markRenderStateDirty();
}

/// Advances Kitty animations to `now_ms` (monotonic milliseconds). Returns the delay in
/// milliseconds until the next frame change, or -1 when no animation needs a future tick.
pub export fn termux_ghostty_session_animation_tick(session: ?*Session, now_ms: u64) i64 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    // Animations advance only while frames are being produced: paused/hidden
    // sessions and synchronized-output holds keep the current animation frame.
    if (handle.frame_port.portState() != .open) return -1;
    if (handle.terminal.modes.get(.synchronized_output)) return -1;
    const storage = &handle.terminal.screens.active.kitty_images;
    const before_generation = storage.generation;
    const delay = storage.animationTick(std.Io.Threaded.global_single_threaded.io(), now_ms);
    if (storage.generation != before_generation) {
        handle.markRenderStateDirty();
    }
    if (delay) |value| {
        return std.math.cast(i64, value) orelse std.math.maxInt(i64);
    }
    return -1;
}

pub export fn termux_ghostty_session_get_prompt_start_row(session: ?*const Session) i32 {
    const handle = session orelse return std.math.minInt(i32);
    handle.lock();
    defer handle.unlock();
    return handle.promptStartExternalRow();
}

pub export fn termux_ghostty_session_fill_prompt_rows(
    session: ?*Session,
    out: ?[*]i32,
    capacity: usize,
) usize {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    const rows = out orelse return 0;
    return handle.fillPromptRows(rows[0..capacity]);
}

pub export fn termux_ghostty_session_prompt_rows_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.prompt_rows_generation;
}

pub fn termux_ghostty_session_get_prompt_label_text(
    session: ?*Session,
    external_row: i32,
) ?[:0]u8 {
    const handle = session orelse return null;
    return handle.promptLabelText(external_row);
}

pub export fn termux_ghostty_session_try_prompt_click(
    session: ?*Session,
    column: i32,
    external_row: i32,
) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.tryPromptClick(column, external_row);
}

pub export fn termux_ghostty_session_scroll_to_prompt(session: ?*Session, delta: i32) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.scrollToPrompt(delta);
}

pub export fn termux_ghostty_session_last_command_exit_code(session: ?*const Session) i32 {
    const handle = session orelse return std.math.minInt(i32);
    handle.lock();
    defer handle.unlock();
    return handle.last_command_exit_code;
}

pub export fn termux_ghostty_session_last_command_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.last_command_generation;
}

pub export fn termux_ghostty_session_is_command_running(session: ?*const Session) bool {
    const handle = session orelse return false;
    handle.lock();
    defer handle.unlock();
    return handle.command_running;
}

pub export fn termux_ghostty_session_command_start_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.command_start_generation;
}

pub export fn termux_ghostty_session_command_start_time_millis(session: ?*const Session) i64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.command_start_time_millis;
}

pub export fn termux_ghostty_session_last_command_had_start(session: ?*const Session) bool {
    const handle = session orelse return false;
    handle.lock();
    defer handle.unlock();
    return handle.last_command_had_start;
}

pub fn termux_ghostty_session_last_command_line(session: ?*const Session) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    return handle.lastCommandLine();
}

pub fn termux_ghostty_session_last_command_error(session: ?*const Session) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    return handle.lastCommandError();
}

pub export fn termux_ghostty_session_fill_viewport_links(
    session: ?*Session,
    buffer: ?[*]u8,
    capacity: usize,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const out = buffer orelse return -1;
    return fillViewportLinksCurrentViewport(handle, out[0..capacity]);
}

fn fillViewportLinksCurrentViewport(handle: *Session, out: []u8) i32 {
    // Viewport links are assembled from the RenderState prepared by the
    // preceding prepare_scene_frame on the same worker turn. They must not
    // trigger a second RenderState update or consume dirty flags independently.
    const string_table_bytes = handle.buildViewportLinkScratch() catch |err| {
        ghostty_log.err("core fillViewportLinks build failed session=0x{x} topRow={} err={any}", .{
            @intFromPtr(handle),
            handle.viewport_top_row,
            err,
        });
        return -1;
    };

    const segment_count = handle.scratch_viewport_link_records.items.len;
    var required_bytes: usize = viewport_link_header_bytes;
    required_bytes += segment_count * viewport_link_record_bytes;
    required_bytes += string_table_bytes;

    const required_i32 = std.math.cast(i32, required_bytes) orelse return -1;
    if (out.len < required_bytes) {
        ghostty_log.warn("core fillViewportLinks buffer too small session=0x{x} topRow={} required={} capacity={}", .{
            @intFromPtr(handle),
            handle.viewport_top_row,
            required_bytes,
            out.len,
        });
        return required_i32;
    }

    var writer = BufferWriter.init(out);
    writer.writeU32(viewport_link_magic) catch return -1;
    writer.writeI32(handle.viewport_top_row) catch return -1;
    writer.writeU32(handle.render_state.rows) catch return -1;
    writer.writeU32(handle.render_state.cols) catch return -1;
    writer.writeU32(std.math.cast(u32, segment_count) orelse return -1) catch return -1;
    writer.writeU32(std.math.cast(u32, string_table_bytes) orelse return -1) catch return -1;

    for (handle.scratch_viewport_link_records.items) |record| {
        writer.writeU32(record.row) catch return -1;
        writer.writeU32(record.start_column) catch return -1;
        writer.writeU32(record.end_column_exclusive) catch return -1;
        writer.writeU32(record.string_offset) catch return -1;
        writer.writeU32(record.string_length) catch return -1;
        writer.writeU32(record.flags) catch return -1;
        writer.writeU32(record.underline_color) catch return -1;
    }
    for (handle.scratch_viewport_link_strings.items) |entry| {
        writer.writeBytes(entry.uri) catch return -1;
    }

    return required_i32;
}

/// Resolve the synthetic OSC 8 underline for the start cell of a link segment.
/// Matches the legacy Canvas overlay: cells with a real underline are skipped, otherwise
/// the cell's foreground colour (with bold/blink brightening) is resolved against the palette.
fn osc8UnderlineForCell(
    pin: ghostty.Pin,
    raw_cell: ghostty.Cell,
    palette: *const [termux_palette_len]u32,
) struct { flags: u32, color: u32 } {
    const effective_style: ghostty.Style = if (raw_cell.hasStyling()) pin.style(&raw_cell) else .{};
    const encoded = encodeTermuxStyle(raw_cell, effective_style);
    const effect = @as(u16, @truncate(encoded));
    if ((effect & text_style_underline) != 0) {
        return .{ .flags = viewport_link_flag_skip_underline, .color = 0 };
    }
    if ((encoded & (1 << 9)) != 0) {
        const color = 0xFF000000 | @as(u32, @intCast((encoded >> 40) & 0x00FFFFFF));
        return .{ .flags = 0, .color = color };
    }
    var index: u32 = @intCast((encoded >> 40) & 0x1FF);
    if ((effect & (text_style_bold | text_style_blink)) != 0 and index < 8) {
        index += 8;
    }
    if (index >= palette.len) {
        return .{ .flags = 0, .color = palette[termux_default_foreground] };
    }
    return .{ .flags = 0, .color = palette[index] };
}

/// Fill a fixed-size direct buffer with lightweight live state for overlays, selection
/// handles and diagnostics. O(1) in grid size: only a 259-entry palette plus scalar fields.
/// Returns `live_state_bytes` on success, `live_state_bytes` when the buffer is too small
/// (matching the grow-and-retry fill protocol), or -1 on error.
pub export fn termux_ghostty_session_fill_live_state(
    session: ?*Session,
    buffer: ?[*]u8,
    capacity: usize,
) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    const out_ptr = buffer orelse return -1;
    const out = out_ptr[0..capacity];
    if (out.len < live_state_bytes) {
        return @intCast(live_state_bytes);
    }

    const screen = handle.terminal.screens.active;
    var writer = BufferWriter.init(out[0..live_state_bytes]);
    writer.writeU32(live_state_magic) catch return -1;
    writer.writeU32(live_state_version) catch return -1;
    writer.writeI32(handle.viewport_top_row) catch return -1;
    writer.writeU32(@intCast(if (handle.render_state.rows != 0) handle.render_state.rows else handle.terminal.rows)) catch return -1;
    writer.writeU32(@intCast(if (handle.render_state.cols != 0) handle.render_state.cols else handle.terminal.cols)) catch return -1;
    writer.writeI32(std.math.cast(i32, handle.activeTranscriptRows()) orelse std.math.maxInt(i32)) catch return -1;

    writer.writeU64(handle.selection_revision) catch return -1;
    var selection_flags: u32 = 0;
    var anchor_col: i32 = -1;
    var anchor_row: i32 = -1;
    var focus_col: i32 = -1;
    var focus_row: i32 = -1;
    if (screen.selection) |sel| {
        selection_flags |= live_state_selection_flag_present;
        if (sel.rectangle) selection_flags |= live_state_selection_flag_rectangle;
        switch (sel.order(screen)) {
            .forward, .mirrored_forward => {},
            .reverse, .mirrored_reverse => selection_flags |= live_state_selection_flag_reversed,
        }
        const start_point = screen.pages.pointFromPin(.screen, sel.start());
        const end_point = screen.pages.pointFromPin(.screen, sel.end());
        if (start_point != null and end_point != null) {
            selection_flags |= live_state_selection_flag_has_endpoints;
            const history = std.math.cast(i32, handle.activeTranscriptRows()) orelse std.math.maxInt(i32);
            const start_coord = start_point.?.screen;
            const end_coord = end_point.?.screen;
            anchor_col = @intCast(start_coord.x);
            anchor_row = (std.math.cast(i32, start_coord.y) orelse std.math.maxInt(i32)) - history;
            focus_col = @intCast(end_coord.x);
            focus_row = (std.math.cast(i32, end_coord.y) orelse std.math.maxInt(i32)) - history;
        }
    }
    writer.writeU32(selection_flags) catch return -1;
    writer.writeU32(handle.selectionGestureState()) catch return -1;
    writer.writeI32(anchor_col) catch return -1;
    writer.writeI32(anchor_row) catch return -1;
    writer.writeI32(focus_col) catch return -1;
    writer.writeI32(focus_row) catch return -1;
    writer.writeU64(handle.last_frame_placements_generation +% handle.kitty_inventory_generation) catch return -1;

    var palette: [termux_palette_len]u32 = undefined;
    fillPalette(&palette, handle);
    for (palette) |color| {
        writer.writeU32(color) catch return -1;
    }
    return @intCast(writer.offset);
}

pub export fn termux_ghostty_session_get_columns(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return @intCast(handle.terminal.cols);
}

pub export fn termux_ghostty_session_get_rows(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return @intCast(handle.terminal.rows);
}

pub export fn termux_ghostty_session_get_active_rows(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return std.math.cast(i32, handle.activeRows()) orelse std.math.maxInt(i32);
}

pub export fn termux_ghostty_session_get_active_transcript_rows(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return std.math.cast(i32, handle.activeTranscriptRows()) orelse std.math.maxInt(i32);
}

pub export fn termux_ghostty_session_get_mode_bits(session: ?*const Session) u32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.modeBits();
}

/// Ends a synchronized output hold from the host. Ghostty has no clock, so the
/// caller owns the timeout that protects against a program that never sends
/// DECRST 2026. Clearing an inactive hold is a no-op.
pub export fn termux_ghostty_session_clear_synchronized_output(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    if (!handle.terminal.modes.get(.synchronized_output)) return;
    handle.terminal.modes.set(.synchronized_output, false);
    handle.markRenderStateDirty();
}

/// Returns true once for each DECSET 2026 request, including repeated `h`
/// while the hold is already active. Ghostty restarts its safety timer on
/// every request, so the host needs the repeats and not only the edge.
pub export fn termux_ghostty_session_take_synchronized_output_set(session: ?*Session) bool {
    const handle = session orelse return false;
    handle.lock();
    defer handle.unlock();
    const pending = handle.synchronized_output_set_pending;
    handle.synchronized_output_set_pending = false;
    return pending;
}

pub export fn termux_ghostty_session_get_cursor_row(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.cursorRow();
}

pub export fn termux_ghostty_session_get_cursor_col(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.cursorCol();
}

pub export fn termux_ghostty_session_get_cursor_style(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.cursorStyle();
}

pub export fn termux_ghostty_session_is_cursor_visible(session: ?*const Session) bool {
    const handle = session orelse return false;
    handle.lock();
    defer handle.unlock();
    return handle.cursorVisible();
}

pub export fn termux_ghostty_session_is_reverse_video(session: ?*const Session) bool {
    const handle = session orelse return false;
    handle.lock();
    defer handle.unlock();
    return handle.reverseVideo();
}

/// The explicit OSC 12 cursor colour override, or 0 when none is active. The theme/default
/// cursor and the configured cursor colour are resolved on the Java side so the renderer can
/// give the override precedence over the configured colour.
pub export fn termux_ghostty_session_get_cursor_override_color(session: ?*const Session) u32 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    const override = handle.terminal.colors.cursor.override orelse return 0;
    return rgbToArgb(override);
}

pub export fn termux_ghostty_session_is_alternate_buffer_active(session: ?*const Session) bool {
    const handle = session orelse return false;
    handle.lock();
    defer handle.unlock();
    return handle.alternateBufferActive();
}

pub export fn termux_ghostty_session_get_progress_state(session: ?*const Session) i32 {
    const handle = session orelse return @backingInt(ProgressState.none);
    handle.lock();
    defer handle.unlock();
    return @backingInt(handle.progress_state);
}

pub export fn termux_ghostty_session_get_progress_value(session: ?*const Session) i32 {
    const handle = session orelse return -1;
    handle.lock();
    defer handle.unlock();
    return handle.progress_value;
}

pub export fn termux_ghostty_session_get_progress_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    handle.lock();
    defer handle.unlock();
    return handle.progress_generation;
}

pub export fn termux_ghostty_session_clear_progress(session: ?*Session) void {
    const handle = session orelse return;
    handle.lock();
    defer handle.unlock();
    handle.clearProgress();
    handle.progress_changed = false;
}

pub export fn termux_ghostty_session_consume_notification_title(session: ?*Session) ?[*:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const title = handle.consumeNotificationTitle() orelse return null;
    ghostty_log.debug("core consumeNotificationTitle session=0x{x} bytes={}", .{ @intFromPtr(handle), title.len });
    return title.ptr;
}

pub export fn termux_ghostty_session_consume_notification_body(session: ?*Session) ?[*:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const body = handle.consumeNotificationBody() orelse return null;
    ghostty_log.debug("core consumeNotificationBody session=0x{x} bytes={}", .{ @intFromPtr(handle), body.len });
    return body.ptr;
}

pub fn termux_ghostty_session_consume_title(session: ?*Session) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const title = handle.consumeTitle();
    if (title) |owned| {
        ghostty_log.debug("core consumeTitle session=0x{x} bytes={}", .{ @intFromPtr(handle), owned.len });
    }
    return title;
}

pub fn termux_ghostty_session_consume_clipboard_text(session: ?*Session) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const text = handle.consumeClipboard();
    if (text) |owned| {
        ghostty_log.debug("core consumeClipboard session=0x{x} bytes={}", .{ @intFromPtr(handle), owned.len });
    }
    return text;
}

pub fn termux_ghostty_session_consume_pwd(session: ?*Session) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    const url = handle.consumePwd();
    if (url) |owned| {
        ghostty_log.debug("core consumePwd session=0x{x} bytes={}", .{ @intFromPtr(handle), owned.len });
    }
    return url;
}

fn selectionBehaviorFromCode(code: i32) ?ghostty.SelectionGesture.Behavior {
    return switch (code) {
        0 => .cell,
        1 => .word,
        2 => .line,
        3 => .output,
        else => null,
    };
}

pub export fn termux_ghostty_session_selection_revision(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    return handle.selection_revision;
}

pub export fn termux_ghostty_session_selection_press(
    session: ?*Session,
    column: i32,
    external_row: i32,
    xpos: f64,
    ypos: f64,
    has_time: bool,
    time_nanos: u64,
    max_distance: f64,
    repeat_interval: u64,
    behavior0: i32,
    behavior1: i32,
    behavior2: i32,
) i32 {
    const handle = session orelse return -1;
    const b0 = selectionBehaviorFromCode(behavior0) orelse .cell;
    const b1 = selectionBehaviorFromCode(behavior1) orelse .word;
    const b2 = selectionBehaviorFromCode(behavior2) orelse .line;
    return handle.selectionPress(
        column,
        external_row,
        xpos,
        ypos,
        has_time,
        time_nanos,
        max_distance,
        repeat_interval,
        .{ b0, b1, b2 },
    );
}

pub export fn termux_ghostty_session_selection_drag(
    session: ?*Session,
    column: i32,
    external_row: i32,
    xpos: f64,
    ypos: f64,
    rectangle: bool,
    columns: u32,
    cell_width: u32,
    padding_left: u32,
    screen_height: u32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionDrag(column, external_row, xpos, ypos, rectangle, .{
        .columns = columns,
        .cell_width = cell_width,
        .padding_left = padding_left,
        .screen_height = screen_height,
    });
}

pub export fn termux_ghostty_session_selection_autoscroll_tick(
    session: ?*Session,
    viewport_x: u32,
    viewport_y: u32,
    xpos: f64,
    ypos: f64,
    rectangle: bool,
    columns: u32,
    cell_width: u32,
    padding_left: u32,
    screen_height: u32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionAutoscrollTick(viewport_x, viewport_y, xpos, ypos, rectangle, .{
        .columns = columns,
        .cell_width = cell_width,
        .padding_left = padding_left,
        .screen_height = screen_height,
    });
}

pub export fn termux_ghostty_session_selection_release(
    session: ?*Session,
    has_pin: bool,
    column: i32,
    external_row: i32,
) void {
    const handle = session orelse return;
    handle.selectionRelease(has_pin, column, external_row);
}

pub export fn termux_ghostty_session_selection_clear(session: ?*Session) void {
    const handle = session orelse return;
    handle.selectionClear();
}

pub export fn termux_ghostty_session_selection_reset_gesture(session: ?*Session) void {
    const handle = session orelse return;
    handle.selectionResetGesture();
}

pub export fn termux_ghostty_session_selection_set_endpoint(
    session: ?*Session,
    which: i32,
    column: i32,
    external_row: i32,
    edge: i32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionSetEndpoint(which, column, external_row, edge);
}

pub fn termux_ghostty_session_selection_format(
    session: ?*Session,
    flags: u32,
) ?[:0]u8 {
    const handle = session orelse return null;
    return handle.selectionFormat(flags);
}

pub fn termux_ghostty_session_get_selected_text(
    session: ?*Session,
    start_column: i32,
    start_row: i32,
    end_column: i32,
    end_row: i32,
    trim: bool,
) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    return handle.selectedText(start_column, start_row, end_column, end_row, trim);
}

pub fn termux_ghostty_session_get_word_at_location(
    session: ?*Session,
    column: i32,
    row: i32,
) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    return handle.wordAtLocation(column, row);
}

pub fn termux_ghostty_session_get_transcript_text(
    session: ?*Session,
    join_lines: bool,
    trim: bool,
) ?[:0]u8 {
    const handle = session orelse return null;
    handle.lock();
    defer handle.unlock();
    return handle.transcriptText(join_lines, trim);
}

fn viewportCellLinkForRowCell(
    page: *ghostty.Page,
    row_y: usize,
    column: usize,
    raw_cell: ghostty.Cell,
) ?ViewportCellLink {
    if (!raw_cell.hyperlink) {
        return null;
    }

    const rac = page.getRowAndCell(column, row_y);
    const link_id = page.lookupHyperlink(rac.cell) orelse return null;
    const entry = page.hyperlink_set.get(page.memory, link_id);
    const uri = entry.uri.slice(page.memory);
    if (uri.len == 0) {
        return null;
    }

    return .{
        .id = link_id,
        .uri = uri,
    };
}

/// Encodes one Android key event with Ghostty's input encoder. The caller
/// decides whether to use this path; `kitty_flags` is the OR of the primary
/// and alternate-screen flags exposed to Java. Returns the number of bytes
/// written to `out`, or -1 when the event is invalid or does not fit.
pub fn termux_ghostty_encode_key(
    key_code: i32,
    key_modifiers: i32,
    action_value: i32,
    unshifted_codepoint: i32,
    utf8: []const u8,
    cursor_application: bool,
    keypad_application: bool,
    kitty_flags: i32,
    out: []u8,
) i32 {
    if (kitty_flags < 0 or kitty_flags > 31) return -1;
    if (unshifted_codepoint < 0 or unshifted_codepoint > 0x10FFFF) return -1;

    const action = keyActionFromJava(action_value) catch return -1;
    const flags: u5 = @intCast(kitty_flags);

    var options: ghostty.input.KeyEncodeOptions = .{
        .cursor_key_application = cursor_application,
        .keypad_key_application = keypad_application,
    };
    options.kitty_flags = @bitCast(flags);

    const event: ghostty.input.KeyEvent = .{
        .action = action,
        .key = keyFromAndroid(key_code),
        .mods = keyModsFromTerminal(key_modifiers),
        .utf8 = utf8,
        .unshifted_codepoint = @intCast(unshifted_codepoint),
    };

    var writer: std.Io.Writer = .fixed(out);
    ghostty.input.encodeKey(&writer, event, options) catch return -1;
    return @intCast(writer.buffered().len);
}

fn keyActionFromJava(value: i32) error{InvalidKeyAction}!ghostty.input.KeyAction {
    return switch (value) {
        0 => .release,
        1 => .press,
        2 => .repeat,
        else => error.InvalidKeyAction,
    };
}

fn keyModsFromTerminal(value: i32) ghostty.input.KeyMods {
    const bits: u32 = @bitCast(value);
    return .{
        .shift = (bits & 0x20000000) != 0,
        .ctrl = (bits & 0x40000000) != 0,
        .alt = (bits & 0x80000000) != 0,
        .num_lock = (bits & 0x10000000) != 0,
    };
}

/// Maps android.view.KeyEvent key codes to Ghostty's layout-independent key
/// enum. Printable writing-system keys are mapped too so that Kitty's
/// alternate-key reporting has the physical base key available.
fn keyFromAndroid(key_code: i32) ghostty.input.Key {
    return switch (key_code) {
        // Writing system keys.
        29...54 => @fromBackingInt(@intCast(@backingInt(ghostty.input.Key.key_a) + (key_code - 29))),
        7...16 => @fromBackingInt(@intCast(@backingInt(ghostty.input.Key.digit_0) + (key_code - 7))),
        55 => .comma,
        56 => .period,
        68 => .backquote,
        69 => .minus,
        70 => .equal,
        71 => .bracket_left,
        72 => .bracket_right,
        73 => .backslash,
        74 => .semicolon,
        75 => .quote,
        76 => .slash,

        // Functional keys.
        4, 111 => .escape, // BACK is mapped to Escape by TerminalView.
        57 => .alt_left,
        58 => .alt_right,
        59 => .shift_left,
        60 => .shift_right,
        61 => .tab,
        62 => .space,
        66, 23 => .enter, // DPAD_CENTER has always emitted CR here.
        67 => .backspace,
        82 => .context_menu,
        113 => .control_left,
        114 => .control_right,
        115 => .caps_lock,
        116 => .scroll_lock,
        117 => .meta_left,
        118 => .meta_right,

        // Control pad and arrows.
        19 => .arrow_up,
        20 => .arrow_down,
        21 => .arrow_left,
        22 => .arrow_right,
        92 => .page_up,
        93 => .page_down,
        112 => .delete,
        122 => .home,
        123 => .end,
        124 => .insert,
        120 => .print_screen,
        121 => .pause,

        // Function keys.
        131...142 => @fromBackingInt(@intCast(@backingInt(ghostty.input.Key.f1) + (key_code - 131))),

        // Numpad.
        143 => .num_lock,
        144...153 => @fromBackingInt(@intCast(@backingInt(ghostty.input.Key.numpad_0) + (key_code - 144))),
        154 => .numpad_divide,
        155 => .numpad_multiply,
        156 => .numpad_subtract,
        157 => .numpad_add,
        158 => .numpad_decimal,
        159 => .numpad_comma,
        160 => .numpad_enter,
        161 => .numpad_equal,

        else => .unidentified,
    };
}

const MouseSize = @FieldType(ghostty.input.MouseEncodeOptions, "size");

fn mouseActionFromJava(value: i32) error{InvalidMouseAction}!ghostty.input.MouseAction {
    return switch (value) {
        0 => .press,
        1 => .release,
        2 => .motion,
        else => error.InvalidMouseAction,
    };
}

fn mouseButtonFromJava(value: i32) error{InvalidMouseButton}!?ghostty.input.MouseButton {
    return switch (value) {
        0 => null,
        1 => .left,
        2 => .middle,
        3 => .right,
        4 => .four,
        5 => .five,
        6 => .six,
        7 => .seven,
        8 => .eight,
        9 => .nine,
        else => error.InvalidMouseButton,
    };
}

fn keyModsFromJava(value: i32) ghostty.input.KeyMods {
    return .{
        .shift = (value & (1 << 0)) != 0,
        .alt = (value & (1 << 1)) != 0,
        .ctrl = (value & (1 << 2)) != 0,
    };
}

fn mouseSizeFromJava(
    screen_width_px: i32,
    screen_height_px: i32,
    cell_width_px: i32,
    cell_height_px: i32,
    padding_top_px: i32,
    padding_right_px: i32,
    padding_bottom_px: i32,
    padding_left_px: i32,
) error{InvalidMouseSize}!MouseSize {
    return .{
        .screen = .{
            .width = parsePixelCount(screen_width_px) orelse return error.InvalidMouseSize,
            .height = parsePixelCount(screen_height_px) orelse return error.InvalidMouseSize,
        },
        .cell = .{
            .width = parsePixelCount(cell_width_px) orelse return error.InvalidMouseSize,
            .height = parsePixelCount(cell_height_px) orelse return error.InvalidMouseSize,
        },
        .padding = .{
            .top = parsePaddingPixels(padding_top_px) orelse return error.InvalidMouseSize,
            .right = parsePaddingPixels(padding_right_px) orelse return error.InvalidMouseSize,
            .bottom = parsePaddingPixels(padding_bottom_px) orelse return error.InvalidMouseSize,
            .left = parsePaddingPixels(padding_left_px) orelse return error.InvalidMouseSize,
        },
    };
}

fn parseCellCount(value: i32) ?u16 {
    if (value <= 0) {
        return null;
    }

    return std.math.cast(u16, value);
}

fn parseTranscriptRows(value: i32) ?usize {
    if (value < 0) {
        return null;
    }

    return std.math.cast(usize, value);
}

fn parsePixelCount(value: i32) ?u32 {
    if (value <= 0) {
        return null;
    }

    return std.math.cast(u32, value);
}

fn parsePaddingPixels(value: i32) ?u32 {
    if (value < 0) {
        return null;
    }

    return std.math.cast(u32, value);
}

fn estimatedScrollbackBytes(columns: u16, transcript_rows: usize) usize {
    if (transcript_rows == 0) {
        return 0;
    }

    const row_bytes = (@sizeOf(ghostty.Cell) * @as(usize, columns)) + @sizeOf(ghostty.page.Row) + 64;
    return std.math.mul(usize, row_bytes, transcript_rows) catch std.math.maxInt(usize);
}

fn defaultTerminalColors() ghostty.Terminal.Colors {
    const background = ghostty.color.RGB{ .r = 0x00, .g = 0x00, .b = 0x00 };
    const foreground = ghostty.color.RGB{ .r = 0xFF, .g = 0xFF, .b = 0xFF };
    const cursor = ghostty.color.RGB{ .r = 0xFF, .g = 0xFF, .b = 0xFF };
    return .{
        .background = .init(background),
        .foreground = .init(foreground),
        .cursor = .init(cursor),
        .palette = .default,
    };
}

fn utf16LengthForCodepoint(cp: u21) usize {
    return if (cp <= 0xFFFF) 1 else 2;
}

fn appendCodepointUtf16(list: *std.ArrayListUnmanaged(u16), alloc: std.mem.Allocator, cp: u21) !void {
    if (cp <= 0xFFFF) {
        try list.append(alloc, @intCast(cp));
        return;
    }

    const scalar: u32 = cp - 0x10000;
    try list.append(alloc, @intCast(0xD800 + (scalar >> 10)));
    try list.append(alloc, @intCast(0xDC00 + (scalar & 0x3FF)));
}

fn cellDisplayWidth(cell: ghostty.Cell) u8 {
    return switch (cell.wide) {
        .wide => 2,
        .spacer_tail, .spacer_head => 0,
        else => 1,
    };
}

fn rgbToArgb(rgb: ghostty.color.RGB) u32 {
    return 0xFF000000 | (@as(u32, rgb.r) << 16) | (@as(u32, rgb.g) << 8) | @as(u32, rgb.b);
}

fn argbToRgb(argb: u32) ghostty.color.RGB {
    return .{
        .r = @intCast((argb >> 16) & 0xFF),
        .g = @intCast((argb >> 8) & 0xFF),
        .b = @intCast(argb & 0xFF),
    };
}

fn encodeTermuxColor(color: ghostty.Style.Color, default_index: u32) u32 {
    return switch (color) {
        .none => default_index,
        .palette => |index| index,
        .rgb => |rgb| rgbToArgb(rgb),
    };
}

fn encodeTermuxUnderlineColor(style: ghostty.Style) u32 {
    return switch (style.underline_color) {
        .none => 0,
        .palette => |index| index,
        .rgb => |rgb| rgbToArgb(rgb),
    };
}

fn encodeTermuxStyle(cell: ghostty.Cell, style: ghostty.Style) u64 {
    var effect: u16 = 0;
    if (style.flags.bold) effect |= text_style_bold;
    if (style.flags.italic) effect |= text_style_italic;
    if (style.flags.faint) effect |= text_style_dim;
    if (style.flags.blink) effect |= text_style_blink;
    if (style.flags.inverse) effect |= text_style_inverse;
    if (style.flags.invisible) effect |= text_style_invisible;
    if (style.flags.strikethrough) effect |= text_style_strikethrough;
    if (style.flags.overline) effect |= text_style_overline;
    const underline_style: u16 = switch (style.flags.underline) {
        .none => 0,
        .single => 1,
        .double => 2,
        .curly => 3,
        .dotted => 4,
        .dashed => 5,
    };
    if (underline_style != 0) {
        effect |= text_style_underline;
        effect |= underline_style << text_style_underline_style_shift;
    }
    if (style.underline_color != .none) effect |= text_style_underline_color;

    const foreground = encodeTermuxColor(style.fg_color, termux_default_foreground);
    const background = encodeBackgroundColor(cell, style);

    var result: u64 = effect;
    if ((foreground & 0xFF000000) == 0xFF000000) {
        result |= (1 << 9) | ((@as(u64, foreground & 0x00FFFFFF)) << 40);
    } else {
        result |= (@as(u64, foreground & 0x1FF) << 40);
    }
    if ((background & 0xFF000000) == 0xFF000000) {
        result |= (1 << 10) | ((@as(u64, background & 0x00FFFFFF)) << 16);
    } else {
        result |= (@as(u64, background & 0x1FF) << 16);
    }
    return result;
}

fn encodeBackgroundColor(cell: ghostty.Cell, style: ghostty.Style) u32 {
    return switch (cell.content_tag) {
        .bg_color_palette => cell.content.color_palette.data,
        .bg_color_rgb => rgbToArgb(.{
            .r = cell.content.color_rgb.r,
            .g = cell.content.color_rgb.g,
            .b = cell.content.color_rgb.b,
        }),
        else => encodeTermuxColor(style.bg_color, termux_default_background),
    };
}

fn fillPalette(out: *[termux_palette_len]u32, session: *const Session) void {
    var index: usize = 0;
    for (session.terminal.colors.palette.current) |rgb| {
        out[index] = rgbToArgb(rgb);
        index += 1;
    }

    const foreground = session.terminal.colors.foreground.get() orelse ghostty.color.RGB{ .r = 0xFF, .g = 0xFF, .b = 0xFF };
    const background = session.terminal.colors.background.get() orelse ghostty.color.RGB{ .r = 0x00, .g = 0x00, .b = 0x00 };
    const cursor = session.terminal.colors.cursor.get() orelse foreground;
    out[index] = rgbToArgb(foreground);
    out[index + 1] = rgbToArgb(background);
    out[index + 2] = rgbToArgb(cursor);
}

const BufferWriter = struct {
    bytes: []u8,
    offset: usize = 0,

    fn init(bytes: []u8) BufferWriter {
        return .{ .bytes = bytes };
    }

    fn write(self: *BufferWriter, value: anytype) !void {
        const bytes = std.mem.asBytes(&value);
        if (self.offset + bytes.len > self.bytes.len) {
            return error.NoSpaceLeft;
        }
        @memcpy(self.bytes[self.offset .. self.offset + bytes.len], bytes);
        self.offset += bytes.len;
    }

    fn writeU8(self: *BufferWriter, value: u8) !void {
        try self.write(value);
    }

    fn writeU16(self: *BufferWriter, value: u16) !void {
        try self.write(value);
    }

    fn writeU32(self: *BufferWriter, value: u32) !void {
        try self.write(value);
    }

    fn writeI32(self: *BufferWriter, value: i32) !void {
        try self.write(value);
    }

    fn writeU64(self: *BufferWriter, value: u64) !void {
        try self.write(value);
    }

    fn writeBytes(self: *BufferWriter, value: []const u8) !void {
        if (self.offset + value.len > self.bytes.len) {
            return error.NoSpaceLeft;
        }

        @memcpy(self.bytes[self.offset .. self.offset + value.len], value);
        self.offset += value.len;
    }
};

const ExpectedViewportLink = struct {
    row: u32,
    start_column: u32,
    end_column_exclusive: u32,
    url: []const u8,
};

fn appendTestBytes(session: *Session, bytes: []const u8) u32 {
    return termux_ghostty_session_append(session, bytes.ptr, bytes.len);
}

fn expectViewportLinks(
    session: *Session,
    expected_top_row: i32,
    expected_rows: u32,
    expected_columns: u32,
    expected_segments: []const ExpectedViewportLink,
) !void {
    var buffer: [4096]u8 = undefined;
    const written_i32 = termux_ghostty_session_fill_viewport_links(session, buffer[0..].ptr, buffer.len);
    try testing.expect(written_i32 > 0);

    const written: usize = @intCast(written_i32);
    var offset: usize = 0;
    try testing.expectEqual(viewport_link_magic, readU32Native(buffer[0..written], &offset));
    try testing.expectEqual(expected_top_row, readI32Native(buffer[0..written], &offset));
    try testing.expectEqual(expected_rows, readU32Native(buffer[0..written], &offset));
    try testing.expectEqual(expected_columns, readU32Native(buffer[0..written], &offset));

    const segment_count = readU32Native(buffer[0..written], &offset);
    const string_table_bytes = readU32Native(buffer[0..written], &offset);
    try testing.expectEqual(expected_segments.len, segment_count);

    const records_start = offset;
    const string_table_start = records_start + (segment_count * viewport_link_record_bytes);
    try testing.expectEqual(written, string_table_start + string_table_bytes);
    const string_table = buffer[string_table_start..written];

    for (expected_segments, 0..) |expected, index| {
        var record_offset = records_start + (index * viewport_link_record_bytes);
        const row = readU32Native(buffer[0..written], &record_offset);
        const start_column = readU32Native(buffer[0..written], &record_offset);
        const end_column_exclusive = readU32Native(buffer[0..written], &record_offset);
        const string_offset = readU32Native(buffer[0..written], &record_offset);
        const string_length = readU32Native(buffer[0..written], &record_offset);
        const flags = readU32Native(buffer[0..written], &record_offset);
        const underline_color = readU32Native(buffer[0..written], &record_offset);
        try testing.expectEqual(@as(u32, 0), flags & ~@as(u32, viewport_link_flag_skip_underline));
        _ = underline_color;

        try testing.expectEqual(expected.row, row);
        try testing.expectEqual(expected.start_column, start_column);
        try testing.expectEqual(expected.end_column_exclusive, end_column_exclusive);
        try testing.expectEqualSlices(u8, expected.url, string_table[string_offset .. string_offset + string_length]);
    }
}

fn readU32Native(bytes: []const u8, offset: *usize) u32 {
    const start = offset.*;
    offset.* = start + @sizeOf(u32);
    const raw: [4]u8 = .{ bytes[start], bytes[start + 1], bytes[start + 2], bytes[start + 3] };
    return @bitCast(raw);
}

fn readI32Native(bytes: []const u8, offset: *usize) i32 {
    const start = offset.*;
    offset.* = start + @sizeOf(i32);
    const raw: [4]u8 = .{ bytes[start], bytes[start + 1], bytes[start + 2], bytes[start + 3] };
    return @bitCast(raw);
}

fn expectOwnedText(actual: ?[*:0]u8, expected: ?[]const u8) !void {
    if (expected) |expected_text| {
        const owned_ptr = actual orelse return error.ExpectedText;
        const owned = std.mem.span(owned_ptr);
        defer native_allocator.free(owned);
        try testing.expectEqualSlices(u8, expected_text, owned);
        return;
    }

    if (actual) |owned_ptr| {
        const owned = std.mem.span(owned_ptr);
        defer native_allocator.free(owned);
        try testing.expectEqual(@as(usize, 0), owned.len);
        return;
    }

    try testing.expect(actual == null);
}

test "session enables Unicode grapheme widths for emoji" {
    const cases = [_]struct {
        text: []const u8,
        expected_cursor_column: usize,
    }{
        .{ .text = "👩‍💻x", .expected_cursor_column = 3 },
        .{ .text = "⚙️x", .expected_cursor_column = 3 },
        .{ .text = "👍🏽x", .expected_cursor_column = 3 },
        .{ .text = "🇺🇸x", .expected_cursor_column = 3 },
    };

    for (cases, 0..) |case, index| {
        const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
        defer termux_ghostty_session_destroy(session);

        _ = appendTestBytes(session, case.text);

        if (index == 0) {
            try testing.expect(session.terminal.modes.get(.grapheme_cluster));
        }
        try testing.expectEqual(case.expected_cursor_column, @as(usize, session.terminal.screens.active.cursor.x));
    }
}

test "osc 7 stores reported working directory" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const result = appendTestBytes(session, "\x1B]7;file://host/home/u/my%20dir\x07");
    try testing.expect((result & append_result_pwd_changed) != 0);
    const url = termux_ghostty_session_consume_pwd(session) orelse return error.ExpectedText;
    defer native_allocator.free(url);
    try testing.expectEqualSlices(u8, "file://host/home/u/my%20dir", url);
    try testing.expect(termux_ghostty_session_consume_pwd(session) == null);
}

test "osc 9 stores pending desktop notification body" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const result = appendTestBytes(session, "\x1B]9;Build finished\x07");
    try testing.expect((result & append_result_desktop_notification) != 0);
    try expectOwnedText(termux_ghostty_session_consume_notification_title(session), null);
    try expectOwnedText(termux_ghostty_session_consume_notification_body(session), "Build finished");
}

test "osc 777 stores pending desktop notification title and body" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const result = appendTestBytes(session, "\x1B]777;notify;Build;Finished\x1B\\");
    try testing.expect((result & append_result_desktop_notification) != 0);
    try expectOwnedText(termux_ghostty_session_consume_notification_title(session), "Build");
    try expectOwnedText(termux_ghostty_session_consume_notification_body(session), "Finished");
    try testing.expect(termux_ghostty_session_consume_notification_title(session) == null);
    try testing.expect(termux_ghostty_session_consume_notification_body(session) == null);
}

test "osc 9;4 set stores progress state and value" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const result = appendTestBytes(session, "\x1B]9;4;1;50\x07");
    try testing.expect((result & append_result_progress) != 0);
    try testing.expectEqual(@as(i32, @backingInt(ProgressState.set)), termux_ghostty_session_get_progress_state(session));
    try testing.expectEqual(@as(i32, 50), termux_ghostty_session_get_progress_value(session));
    try testing.expectEqual(@as(u64, 1), termux_ghostty_session_get_progress_generation(session));
}

test "terminal modes expose alternate screen and hidden cursor" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    try testing.expect(termux_ghostty_session_is_cursor_visible(session));
    try testing.expectEqual(@as(u32, 0), termux_ghostty_session_get_mode_bits(session) & mode_alternate_buffer);

    _ = appendTestBytes(session, "\x1B[?1049h");
    try testing.expect((termux_ghostty_session_get_mode_bits(session) & mode_alternate_buffer) != 0);

    _ = appendTestBytes(session, "\x1B[?25l");
    try testing.expect(!termux_ghostty_session_is_cursor_visible(session));
}

test "declscusr maps blinking and steady styles" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B[1 q");
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_get_cursor_style(session));
    try testing.expect(session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[2 q");
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_get_cursor_style(session));
    try testing.expect(!session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[3 q");
    try testing.expectEqual(@as(i32, 1), termux_ghostty_session_get_cursor_style(session));
    try testing.expect(session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[4 q");
    try testing.expectEqual(@as(i32, 1), termux_ghostty_session_get_cursor_style(session));
    try testing.expect(!session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[5 q");
    try testing.expectEqual(@as(i32, 2), termux_ghostty_session_get_cursor_style(session));
    try testing.expect(session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[6 q");
    try testing.expectEqual(@as(i32, 2), termux_ghostty_session_get_cursor_style(session));
    try testing.expect(!session.terminal.modes.get(.cursor_blinking));
}

test "default cursor style applies to default requests and resets" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_get_cursor_style(session));
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_default_cursor_style(session, 2));
    try testing.expectEqual(@as(i32, 2), termux_ghostty_session_get_cursor_style(session));
    try testing.expectEqual(@as(i32, -1), termux_ghostty_session_set_default_cursor_style(session, 99));

    // An explicit DECSCUSR style must survive a change to the configured default.
    _ = appendTestBytes(session, "\x1B[1 q");
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_get_cursor_style(session));
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_default_cursor_style(session, 1));
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_get_cursor_style(session));

    // DECSCUSR 0, soft reset and full reset all return to the configured default.
    _ = appendTestBytes(session, "\x1B[0 q");
    try testing.expectEqual(@as(i32, 1), termux_ghostty_session_get_cursor_style(session));

    _ = appendTestBytes(session, "\x1B[5 q");
    _ = appendTestBytes(session, "\x1B[!p");
    try testing.expectEqual(@as(i32, 1), termux_ghostty_session_get_cursor_style(session));

    _ = appendTestBytes(session, "\x1B[2 q");
    termux_ghostty_session_reset(session);
    try testing.expectEqual(@as(i32, 1), termux_ghostty_session_get_cursor_style(session));
}

test "default cursor blink follows configured default without overriding explicit styles" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    try testing.expect(!session.terminal.modes.get(.cursor_blinking));
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_default_cursor_blink(session, true));
    try testing.expect(session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[2 q");
    try testing.expect(!session.terminal.modes.get(.cursor_blinking));
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_default_cursor_blink(session, false));
    try testing.expect(!session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[0 q");
    try testing.expect(!session.terminal.modes.get(.cursor_blinking));
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_default_cursor_blink(session, true));
    try testing.expect(session.terminal.modes.get(.cursor_blinking));

    _ = appendTestBytes(session, "\x1B[4 q");
    termux_ghostty_session_reset(session);
    try testing.expect(session.terminal.modes.get(.cursor_blinking));
}

test "osc 9;4 remove clears progress state" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B]9;4;3\x07");
    const result = appendTestBytes(session, "\x1B]9;4;0\x07");
    try testing.expect((result & append_result_progress) != 0);
    try testing.expectEqual(@as(i32, @backingInt(ProgressState.none)), termux_ghostty_session_get_progress_state(session));
    try testing.expectEqual(@as(i32, -1), termux_ghostty_session_get_progress_value(session));
    try testing.expect(termux_ghostty_session_get_progress_generation(session) >= 2);
}

test "reset clears progress and pending notification state" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B]777;notify;Build;Finished\x1B\\");
    _ = appendTestBytes(session, "\x1B]9;4;2;75\x07");

    termux_ghostty_session_reset(session);

    try testing.expect(termux_ghostty_session_consume_notification_title(session) == null);
    try testing.expect(termux_ghostty_session_consume_notification_body(session) == null);
    try testing.expectEqual(@as(i32, @backingInt(ProgressState.none)), termux_ghostty_session_get_progress_state(session));
    try testing.expectEqual(@as(i32, -1), termux_ghostty_session_get_progress_value(session));
}

test "focus reporting is gated and tracks current state" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    var out: [64]u8 = undefined;
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_focus(session, false));
    try testing.expectEqual(
        @as(usize, 0),
        termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len),
    );

    _ = appendTestBytes(session, "\x1B[?1004h");
    const enabled_written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, "\x1B[O", out[0..enabled_written]);

    try testing.expectEqual(@as(i32, 1), termux_ghostty_session_set_focus(session, true));
    const gained_written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, "\x1B[I", out[0..gained_written]);

    _ = appendTestBytes(session, "\x1B[?1004l");
    try testing.expectEqual(
        @as(usize, 0),
        termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len),
    );
    try testing.expectEqual(@as(i32, 0), termux_ghostty_session_set_focus(session, false));
}

test "queue mouse event updates pressed state and emits sgr bytes" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    session.terminal.flags.mouse_event = .button;
    session.terminal.flags.mouse_format = .sgr;

    const press_expected = "\x1B[<0;1;1M";
    try testing.expectEqual(
        @as(i32, @intCast(press_expected.len)),
        termux_ghostty_session_queue_mouse_event(session, 0, 1, 0, 5, 15, 100, 105, 10, 20, 5, 0, 0, 0),
    );
    try testing.expect(session.hasPressedMouseButtons());
    try testing.expect(session.mouse_last_cell_valid);
    try testing.expectEqual(@as(@TypeOf(session.mouse_last_cell.x), 0), session.mouse_last_cell.x);
    try testing.expectEqual(@as(@TypeOf(session.mouse_last_cell.y), 0), session.mouse_last_cell.y);

    var out: [64]u8 = undefined;
    const press_written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, press_expected, out[0..press_written]);

    const release_expected = "\x1B[<0;1;1m";
    try testing.expectEqual(
        @as(i32, @intCast(release_expected.len)),
        termux_ghostty_session_queue_mouse_event(session, 1, 1, 0, 5, 15, 100, 105, 10, 20, 5, 0, 0, 0),
    );
    try testing.expect(!session.hasPressedMouseButtons());

    const release_written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, release_expected, out[0..release_written]);
}

test "queue mouse event wheel buttons do not persist" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    session.terminal.flags.mouse_event = .normal;
    session.terminal.flags.mouse_format = .sgr;

    const expected = "\x1B[<64;1;1M";
    try testing.expectEqual(
        @as(i32, @intCast(expected.len)),
        termux_ghostty_session_queue_mouse_event(session, 0, 4, 0, 5, 15, 100, 105, 10, 20, 5, 0, 0, 0),
    );
    try testing.expect(!session.hasPressedMouseButtons());

    var out: [64]u8 = undefined;
    const written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, expected, out[0..written]);
}

test "queue mouse event ignores out of viewport motion without buttons" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    session.terminal.flags.mouse_event = .any;
    session.terminal.flags.mouse_format = .sgr;

    try testing.expectEqual(
        @as(i32, 0),
        termux_ghostty_session_queue_mouse_event(session, 2, 0, 0, -1, 15, 100, 105, 10, 20, 5, 0, 0, 0),
    );
    try testing.expect(!session.mouse_last_cell_valid);
}

test "queue mouse event encodes sgr pixels with padding" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    session.terminal.flags.mouse_event = .normal;
    session.terminal.flags.mouse_format = .sgr_pixels;

    const expected = "\x1B[<0;15;20M";
    try testing.expectEqual(
        @as(i32, @intCast(expected.len)),
        termux_ghostty_session_queue_mouse_event(session, 0, 1, 0, 15, 25, 100, 105, 10, 20, 5, 0, 0, 0),
    );

    var out: [64]u8 = undefined;
    const written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, expected, out[0..written]);
}

test "queue mouse event motion deduplicates by cell" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    session.terminal.flags.mouse_event = .any;
    session.terminal.flags.mouse_format = .sgr;

    const expected = "\x1B[<35;1;1M";
    try testing.expectEqual(
        @as(i32, @intCast(expected.len)),
        termux_ghostty_session_queue_mouse_event(session, 2, 0, 0, 5, 15, 100, 105, 10, 20, 5, 0, 0, 0),
    );
    try testing.expect(session.mouse_last_cell_valid);

    try testing.expectEqual(
        @as(i32, 0),
        termux_ghostty_session_queue_mouse_event(session, 2, 0, 0, 9, 19, 100, 105, 10, 20, 5, 0, 0, 0),
    );

    var out: [64]u8 = undefined;
    const written = termux_ghostty_session_drain_pending_output(session, out[0..].ptr, out.len);
    try testing.expectEqualSlices(u8, expected, out[0..written]);
}

test "fill viewport links serializes single osc8 segment" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B]8;;https://example.com\x07abc\x1B]8;;\x07");

    try expectViewportLinks(session, 0, 5, 10, &.{
        .{
            .row = 0,
            .start_column = 0,
            .end_column_exclusive = 3,
            .url = "https://example.com",
        },
    });
}

test "fill viewport links serializes wrapped osc8 segments" {
    const session = termux_ghostty_session_create(4, 2, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B]8;;https://wrapped.example\x07abcdef\x1B]8;;\x07");

    try expectViewportLinks(session, 0, 2, 4, &.{
        .{
            .row = 0,
            .start_column = 0,
            .end_column_exclusive = 4,
            .url = "https://wrapped.example",
        },
        .{
            .row = 1,
            .start_column = 0,
            .end_column_exclusive = 2,
            .url = "https://wrapped.example",
        },
    });
}

test "fill viewport links keeps adjacent osc8 links separate" {
    const session = termux_ghostty_session_create(10, 2, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B]8;;https://one.example\x07ab\x1B]8;;\x07" ++ "\x1B]8;;https://two.example\x07cd\x1B]8;;\x07");

    try expectViewportLinks(session, 0, 2, 10, &.{
        .{
            .row = 0,
            .start_column = 0,
            .end_column_exclusive = 2,
            .url = "https://one.example",
        },
        .{
            .row = 0,
            .start_column = 2,
            .end_column_exclusive = 4,
            .url = "https://two.example",
        },
    });
}

test "fill viewport links tracks scrolled viewport rows" {
    const session = termux_ghostty_session_create(4, 2, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "\x1B]8;;https://one.example\x07a\x1B]8;;\x07\r\n" ++ "\x1B]8;;https://two.example\x07b\x1B]8;;\x07\r\n" ++ "\x1B]8;;https://three.example\x07c\x1B]8;;\x07");
    _ = termux_ghostty_session_set_viewport_top_row(session, -1);

    try expectViewportLinks(session, -1, 2, 4, &.{
        .{
            .row = 0,
            .start_column = 0,
            .end_column_exclusive = 1,
            .url = "https://one.example",
        },
        .{
            .row = 1,
            .start_column = 0,
            .end_column_exclusive = 1,
            .url = "https://two.example",
        },
    });
}

test "append shifts scrolled-up viewport into history" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "a\nb\nc\nd\ne\nf\ng\nh\n");
    try testing.expectEqual(@as(usize, 4), session.activeTranscriptRows());
    _ = termux_ghostty_session_set_viewport_top_row(session, -2);
    try testing.expectEqual(@as(i32, -2), session.viewport_top_row);

    _ = appendTestBytes(session, "i\nj\n");
    try testing.expectEqual(@as(usize, 6), session.activeTranscriptRows());
    try testing.expectEqual(@as(i32, -4), session.viewport_top_row);
}

test "append viewport shift tracks growing history" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "a\nb\nc\nd\ne\nf\n");
    _ = termux_ghostty_session_set_viewport_top_row(session, -1);

    _ = appendTestBytes(session, "g\nh\ni\n");
    try testing.expectEqual(@as(usize, 5), session.activeTranscriptRows());
    try testing.expectEqual(@as(i32, -4), session.viewport_top_row);
}

test "append while at bottom keeps viewport at bottom" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "a\nb\nc\nd\ne\nf\ng\nh\n");
    try testing.expectEqual(@as(i32, 0), session.viewport_top_row);

    _ = appendTestBytes(session, "i\nj\nk\n");
    try testing.expectEqual(@as(i32, 0), session.viewport_top_row);
}

test "incremental scrollback compression follows activity" {
    const session = termux_ghostty_session_create(80, 24, 10_000, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const initial_activity = termux_ghostty_session_compression_activity(session);
    for (0..4_000) |_| {
        _ = appendTestBytes(session, "repeated and compressible terminal history\r\n");
    }
    try testing.expect(initial_activity != termux_ghostty_session_compression_activity(session));

    var steps: usize = 0;
    while (true) : (steps += 1) {
        try testing.expect(steps < 10_000);
        switch (termux_ghostty_session_compress_scrollback(session)) {
            compression_result_pending => continue,
            compression_result_complete => break,
            else => return error.CompressionUnsupported,
        }
    }
}

test "state snapshot restores terminal and unfinished stream" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "before\r\n\x1B[31");
    var snapshot_len: usize = 0;
    const snapshot = termux_ghostty_session_capture_state_snapshot(session, &snapshot_len) orelse
        return error.OutOfMemory;
    defer termux_ghostty_session_free_state_snapshot(snapshot, snapshot_len);

    _ = appendTestBytes(session, "mafter");
    try testing.expectEqual(
        @as(i32, 0),
        termux_ghostty_session_restore_state_snapshot(session, snapshot, snapshot_len),
    );
    _ = appendTestBytes(session, "mrestored");

    const transcript = termux_ghostty_session_get_transcript_text(session, true, true) orelse
        return error.OutOfMemory;
    defer native_allocator.free(transcript);
    try testing.expectEqualStrings("before\nrestored", transcript);
}

test "state snapshot restore rejects malformed bytes transactionally" {
    const session = termux_ghostty_session_create(10, 5, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    _ = appendTestBytes(session, "preserved");
    const invalid = "not a snapshot";
    try testing.expectError(error.InvalidMagic, session.restoreStateSnapshot(invalid));

    const transcript = termux_ghostty_session_get_transcript_text(session, true, true) orelse
        return error.OutOfMemory;
    defer native_allocator.free(transcript);
    try testing.expectEqualStrings("preserved", transcript);
}

fn transmitBlankKittyImage(session: *Session, id: u32, w: u32, h: u32, cols: u32, rows: u32) !void {
    const b64_len = (@as(usize, w) * h * 4 / 3) * 4;
    const payload = try native_allocator.alloc(u8, b64_len);
    defer native_allocator.free(payload);
    @memset(payload, 'A');
    var hdr_buf: [128]u8 = undefined;
    var off: usize = 0;
    while (off < b64_len) {
        const end = @min(off + 4096, b64_len);
        const more: u8 = if (end < b64_len) '1' else '0';
        const hdr = if (off == 0)
            try std.fmt.bufPrint(&hdr_buf, "\x1b_Ga=T,f=32,s={},v={},i={},c={},r={},q=2,m={c};", .{ w, h, id, cols, rows, more })
        else
            try std.fmt.bufPrint(&hdr_buf, "\x1b_Gm={c};", .{more});
        _ = appendTestBytes(session, hdr);
        _ = appendTestBytes(session, payload[off..end]);
        _ = appendTestBytes(session, "\x1b\\");
        off = end;
    }
    _ = appendTestBytes(session, "\r\n");
}

test "state snapshot restore keeps multiple large kitty images" {
    const source = termux_ghostty_session_create(71, 65, 2000, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(source);
    try transmitBlankKittyImage(source, 101, 900, 2000, 27, 30);
    try transmitBlankKittyImage(source, 102, 900, 2000, 27, 30);
    try testing.expectEqual(@as(usize, 2), source.terminal.screens.active.kitty_images.images.count());

    const snapshot = try source.captureStateSnapshot();
    defer native_allocator.free(snapshot);

    const restored = termux_ghostty_session_create(71, 65, 2000, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(restored);
    try restored.restoreStateSnapshot(snapshot);

    const storage = &restored.terminal.screens.active.kitty_images;
    try testing.expectEqual(@as(usize, 2), storage.images.count());
    try testing.expectEqual(@as(usize, 2), storage.placements.count());
}
