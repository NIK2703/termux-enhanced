const std = @import("std");
const testing = std.testing;
const ghostty = @import("ghostty-vt");
const ghostty_log = @import("android_log.zig");

// Android Scudo rejects the 8-byte pointers returned by c_allocator's posix_memalign path.
const native_allocator = std.heap.c_allocator;
const state_snapshot_continuation_max_bytes = ghostty.apc.Protocol.maxDefaultBytes();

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

const snapshot_magic: u32 = 0x54475836;
const snapshot_flag_full_rebuild: u32 = 1 << 0;
const snapshot_row_flag_line_wrap: u32 = 1 << 0;
const snapshot_row_flag_cell_layout: u32 = 1 << 1;
const snapshot_metadata_palette: u32 = 1 << 0;
const snapshot_metadata_render: u32 = 1 << 1;
const snapshot_metadata_mode_bits: u32 = 1 << 2;
const snapshot_metadata_images: u32 = 1 << 3;
const snapshot_metadata_selection: u32 = 1 << 4;
const snapshot_selection_header_bytes: usize = @sizeOf(u64) + @sizeOf(u32) + @sizeOf(u32) + (4 * @sizeOf(i32)) + @sizeOf(u32);
const snapshot_selection_flags_present: u32 = 1 << 0;
const snapshot_selection_flags_rectangle: u32 = 1 << 1;
const snapshot_selection_flags_reversed: u32 = 1 << 2;
const snapshot_selection_flags_has_endpoints: u32 = 1 << 3;
const selection_default_word_boundaries = [_]u21{ 0, ' ', '\t', '\'', '"', '\u{2502}', '`', '|', ':', ';', ',', '(', ')', '[', ']', '{', '}', '<', '>', '$' };
const selection_default_line_whitespace = [_]u21{ 0, ' ', '\t' };
const selection_format_flag_trim: u32 = 1 << 0;
const selection_format_flag_unwrap: u32 = 1 << 1;
const selection_format_emit_shift: u5 = 2;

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
const snapshot_header_bytes: usize = @sizeOf(u32) + @sizeOf(i32) + (5 * @sizeOf(u32));
const snapshot_render_metadata_bytes: usize = (3 * @sizeOf(i32)) + (2 * @sizeOf(u32));
const snapshot_mode_bits_bytes: usize = @sizeOf(u32);
const snapshot_row_header_bytes: usize = 2 * @sizeOf(u32) + @sizeOf(u64);
const snapshot_images_header_bytes: usize = 4 * @sizeOf(u32) + 2 * @sizeOf(u64);
const snapshot_image_placement_bytes: usize = @sizeOf(SnapshotImagePlacement);
const snapshot_image_payload_bytes: usize = 8 * @sizeOf(u32);
const kitty_image_storage_limit: usize = 64 * 1024 * 1024;

const ImageLayerBelowBackground: u8 = 0;
const ImageLayerBelowText: u8 = 1;
const ImageLayerAboveText: u8 = 2;

const SnapshotImagePlacement = extern struct {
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

const SnapshotImagePayload = struct {
    image_id: u32,
    image_generation: u64,
    transport_format: u32,
    width: u32,
    height: u32,
    offset_in_section: u32,
    length: u32,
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
const FNV_OFFSET_BASIS: u64 = 0xcbf29ce484222325;
const FNV_PRIME: u64 = 0x100000001b3;

inline fn mixHash(hash: u64, value: u64) u64 {
    return (hash ^ value) *% FNV_PRIME;
}
const viewport_link_magic: u32 = 0x54474c31;
const viewport_link_header_bytes: usize = @sizeOf(u32) + @sizeOf(i32) + (4 * @sizeOf(u32));
const viewport_link_record_bytes: usize = 5 * @sizeOf(u32);
const log_append_summary = false;
const log_fill_snapshot_summary = false;
const log_fill_snapshot_rows = false;
const perf_log_interval_frames: u64 = 120;
const slow_scroll_sync_ns: u64 = 1_000_000;
const slow_render_state_update_ns: u64 = 4_000_000;
const slow_snapshot_serialize_ns: u64 = 4_000_000;

const RenderStateTiming = struct {
    scroll_sync_ns: u64,
    render_state_update_ns: u64,
};

const SerializedRenderMetadata = struct {
    cursor_col: i32,
    cursor_row: i32,
    cursor_style: i32,
    cursor_visible: bool,
    reverse_video: bool,
};

const SnapshotMetadata = struct {
    flags: u32 = 0,
    render: SerializedRenderMetadata = .{
        .cursor_col = 0,
        .cursor_row = 0,
        .cursor_style = 0,
        .cursor_visible = false,
        .reverse_video = false,
    },
    mode_bits: u32 = 0,
    palette: [termux_palette_len]u32 = @splat(0),
    selection_revision: u64 = 0,
    selection_state: u32 = 0,
};

const ViewportLinkRecord = struct {
    row: u32,
    start_column: u32,
    end_column_exclusive: u32,
    string_offset: u32,
    string_length: u32,
};

const ViewportLinkStringEntry = struct {
    uri: []const u8,
    offset: u32,
};

const ViewportCellLink = struct {
    id: ghostty.size.HyperlinkCountInt,
    uri: []const u8,
};

const FramePerfCounters = struct {
    frames: u64 = 0,
    full_rebuilds: u64 = 0,
    partial_updates: u64 = 0,
    dirty_rows_total: u64 = 0,
    max_dirty_rows: u32 = 0,
    scroll_sync_ns_total: u64 = 0,
    render_state_update_ns_total: u64 = 0,
    snapshot_serialize_ns_total: u64 = 0,
    kitty_rebuilds: u64 = 0,
    kitty_placement_ns_total: u64 = 0,
    kitty_payload_write_ns_total: u64 = 0,
    last_kitty_placements: u32 = 0,
    last_kitty_payloads: u32 = 0,
    last_kitty_payload_bytes: u32 = 0,
    last_kitty_placements_generation: u64 = 0,
    last_kitty_section: bool = false,

    fn record(
        self: *FramePerfCounters,
        dirty: ghostty.RenderState.Dirty,
        dirty_rows: u32,
        timing: RenderStateTiming,
        snapshot_serialize_ns: u64,
    ) void {
        self.frames += 1;
        switch (dirty) {
            .full => self.full_rebuilds += 1,
            .partial => self.partial_updates += 1,
            .false => {},
        }
        self.dirty_rows_total += dirty_rows;
        self.max_dirty_rows = @max(self.max_dirty_rows, dirty_rows);
        self.scroll_sync_ns_total += timing.scroll_sync_ns;
        self.render_state_update_ns_total += timing.render_state_update_ns;
        self.snapshot_serialize_ns_total += snapshot_serialize_ns;
    }
};

pub const Session = struct {
    alloc: std.mem.Allocator,
    terminal: ghostty.Terminal,
    handler: Handler,
    stream: ghostty.Stream(*Handler),
    render_state: ghostty.RenderState = .empty,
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
    serialized_metadata_valid: bool = false,
    last_serialized_render_metadata: SerializedRenderMetadata = .{
        .cursor_col = 0,
        .cursor_row = 0,
        .cursor_style = 0,
        .cursor_visible = false,
        .reverse_video = false,
    },
    last_serialized_mode_bits: u32 = 0,
    last_serialized_palette: [termux_palette_len]u32 = @splat(0),
    frame_perf: FramePerfCounters = .{},
    mouse_pressed_buttons: u16 = 0,
    mouse_last_cell: ghostty.Coordinate = .{ .x = 0, .y = 0 },
    mouse_last_cell_valid: bool = false,
    kitty_placements_valid: bool = false,
    kitty_serialized_placements_generation: u64 = 0,
    kitty_pending_placements_generation: u64 = 0,
    kitty_section_pending: bool = false,
    kitty_sent_screen_alt: bool = false,
    kitty_sent_screen_initialized: bool = false,
    /// Monotonic counter for the live image-id inventory sent with an images section.
    kitty_inventory_generation: u64 = 0,
    kitty_inventory_storage_generation: u64 = 0,
    kitty_inventory_alt: bool = false,
    kitty_inventory_valid: bool = false,
    kitty_inventory_changed: bool = false,
    sent_images: std.AutoHashMapUnmanaged(u32, u64) = .empty,
    /// Sorted ids currently present in the active screen's image storage.
    kitty_live_images: std.ArrayListUnmanaged(u32) = .empty,
    scratch_kitty_live_images: std.ArrayListUnmanaged(u32) = .empty,
    scratch_kitty_placements: std.ArrayListUnmanaged(SnapshotImagePlacement) = .empty,
    scratch_kitty_payloads: std.ArrayListUnmanaged(SnapshotImagePayload) = .empty,
    /// True after the running program sends CSI > u, CSI < u or CSI = u. The
    /// default flags pushed at startup intentionally do not set this: they
    /// only answer CSI ? u, while full Kitty key encoding is opt-in.
    kitty_keyboard_explicit: bool = false,
    selection_gesture: ghostty.SelectionGesture = .init,
    selection_revision: u64 = 0,
    last_serialized_selection_revision: u64 = 0,
    last_serialized_selection_state: u32 = 0,
    last_serialized_selection_top_row: i32 = 0,

    fn deinit(self: *Session) void {
        self.selection_gesture.deinit(&self.terminal);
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
        self.scratch_kitty_payloads.deinit(self.alloc);
        self.kitty_live_images.deinit(self.alloc);
        self.scratch_kitty_live_images.deinit(self.alloc);
        self.sent_images.deinit(self.alloc);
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
        self.kitty_section_pending = false;
        self.kitty_sent_screen_initialized = false;
        self.kitty_inventory_valid = false;
        if (self.sent_images.capacity() > 0) {
            self.sent_images.clearRetainingCapacity();
        }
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
        self.serialized_metadata_valid = false;
        self.resetTransientState();
        self.prompt_rows_seen = true;
        self.markPromptRowsChanged();
        self.requestFullSnapshotRefresh();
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
        // Selection-only updates are rendered from the snapshot selection block,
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
        const gesture = &self.selection_gesture;
        var state: u32 = 0;
        const autoscroll: u32 = switch (gesture.left_drag_autoscroll) {
            .none => 0,
            .up => 1,
            .down => 2,
        };
        state |= autoscroll & 0x3;
        if (gesture.left_click_dragged) state |= 1 << 2;
        const click_count: u32 = @intCast(@min(gesture.left_click_count, 3));
        state |= click_count << 3;
        const behavior_code: u32 = @intCast(selectionBehaviorCode(gesture.left_click_behavior));
        state |= behavior_code << 5;
        if (self.terminal.screens.active.selection != null) state |= 1 << 7;
        return state;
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

    fn selectionDeepPress(self: *Session) i32 {
        const before_revision = self.selection_revision;
        const before_state = self.selectionGestureState();
        const had_anchor = self.selection_gesture.validatedLeftClickPin(&self.terminal.screens) != null;
        const result = self.selection_gesture.deepPress(&self.terminal, .{
            .word_boundary_codepoints = &selection_default_word_boundaries,
        });
        if (result) |sel| {
            const rc = self.applySelection(sel, true);
            self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
            return rc;
        }
        // A valid anchor with no word under it consumes the gesture and
        // clears any existing selection.
        if (!had_anchor) {
            self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
            return 0;
        }
        const rc = self.applySelection(null, true);
        self.bumpSelectionRevisionOnGestureState(before_revision, before_state);
        return rc;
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

    fn selectionSelectWord(self: *Session, column: i32, external_row: i32) i32 {
        const pin = self.strictScreenPin(column, external_row) orelse return 0;
        const result = self.terminal.screens.active.selectWord(pin, &selection_default_word_boundaries);
        return self.applySelection(result, true);
    }

    fn selectionSelectLine(self: *Session, column: i32, external_row: i32) i32 {
        const pin = self.strictScreenPin(column, external_row) orelse return 0;
        const result = self.terminal.screens.active.selectLine(.{
            .pin = pin,
            .whitespace = &selection_default_line_whitespace,
            .semantic_prompt_boundary = true,
        });
        return self.applySelection(result, true);
    }

    fn selectionSelectAll(self: *Session) i32 {
        const result = self.terminal.screens.active.selectAll();
        return self.applySelection(result, true);
    }

    fn selectionSelectOutput(self: *Session, column: i32, external_row: i32) i32 {
        const pin = self.strictScreenPin(column, external_row) orelse return 0;
        const result = self.terminal.screens.active.selectOutput(pin);
        return self.applySelection(result, true);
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

    fn selectionAdjust(self: *Session, adjustment_code: i32) i32 {
        const screen = self.terminal.screens.active;
        const current = screen.selection orelse return 0;
        const adjustment: ghostty.Selection.Adjustment = switch (adjustment_code) {
            0 => .left,
            1 => .right,
            2 => .up,
            3 => .down,
            4 => .home,
            5 => .end,
            6 => .page_up,
            7 => .page_down,
            8 => .beginning_of_line,
            9 => .end_of_line,
            else => return 0,
        };
        var updated = current;
        updated.adjust(screen, adjustment);
        return self.applySelection(updated, false);
    }

    fn selectionFormat(self: *Session, flags: u32) ?[:0]u8 {
        const screen = self.terminal.screens.active;
        const sel = screen.selection orelse return null;
        const emit_value: u32 = (flags >> selection_format_emit_shift) & 0x3;
        const emit: ghostty.formatter.Format = switch (emit_value) {
            0 => .plain,
            1 => .vt,
            2 => .html,
            else => .plain,
        };
        var aw: std.Io.Writer.Allocating = .init(self.alloc);
        defer aw.deinit();
        var formatter = ghostty.formatter.ScreenFormatter.init(screen, .{
            .emit = emit,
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

    fn requestFullSnapshotRefresh(self: *Session) void {
        self.render_state.dirty = .full;
        self.serialized_metadata_valid = false;
        self.kitty_placements_valid = false;
        self.kitty_section_pending = false;
        self.kitty_inventory_valid = false;
        if (self.sent_images.capacity() > 0) {
            self.sent_images.clearRetainingCapacity();
        }
    }

    fn updateRenderStateIfNeeded(self: *Session) !RenderStateTiming {
        if (!self.render_state_needs_update) {
            return .{
                .scroll_sync_ns = 0,
                .render_state_update_ns = 0,
            };
        }

        const scroll_start_ns = nanoTimestamp();
        self.syncViewportToExternalTopRow(self.viewport_top_row);
        const scroll_sync_ns = elapsedNanos(scroll_start_ns);

        const render_update_start_ns = nanoTimestamp();
        try self.render_state.update(self.alloc, &self.terminal);
        self.render_state_needs_update = false;
        return .{
            .scroll_sync_ns = scroll_sync_ns,
            .render_state_update_ns = elapsedNanos(render_update_start_ns),
        };
    }

    fn dirtyRowCount(self: *const Session) u32 {
        return switch (self.render_state.dirty) {
            .false => 0,
            .full => std.math.cast(u32, self.render_state.rows) orelse std.math.maxInt(u32),
            .partial => blk: {
                const row_data = self.render_state.row_data.slice();
                var count: u32 = 0;
                for (row_data.items(.dirty)) |dirty| {
                    if (dirty) count += 1;
                }
                break :blk count;
            },
        };
    }

    fn partialDirtyRowCount(self: *const Session) u32 {
        return switch (self.render_state.dirty) {
            .partial => self.dirtyRowCount(),
            else => 0,
        };
    }

    fn shouldSerializeRow(self: *const Session, row_index: usize) bool {
        return switch (self.render_state.dirty) {
            .full => true,
            .partial => self.render_state.row_data.slice().items(.dirty)[row_index],
            .false => false,
        };
    }

    fn clearRenderStateDirty(self: *Session) void {
        self.render_state.dirty = .false;
        const row_data = self.render_state.row_data.slice();
        for (row_data.items(.dirty)) |*dirty| {
            dirty.* = false;
        }
    }

    fn logSnapshotPerfIfNeeded(
        self: *Session,
        top_row: i32,
        required_bytes: usize,
        dirty_rows: u32,
        timing: RenderStateTiming,
        snapshot_serialize_ns: u64,
    ) void {
        self.frame_perf.record(self.render_state.dirty, dirty_rows, timing, snapshot_serialize_ns);

        const slow = timing.scroll_sync_ns >= slow_scroll_sync_ns or timing.render_state_update_ns >= slow_render_state_update_ns or snapshot_serialize_ns >= slow_snapshot_serialize_ns;
        const periodic = ghostty_log.enabled() and (self.frame_perf.frames % perf_log_interval_frames) == 0;
        if (!slow and !periodic) {
            return;
        }

        const dirty_state = switch (self.render_state.dirty) {
            .false => "false",
            .partial => "partial",
            .full => "full",
        };
        const frame_count = self.frame_perf.frames;
        const avg_dirty_rows = if (frame_count == 0) 0 else self.frame_perf.dirty_rows_total / frame_count;
        const avg_scroll_us = if (frame_count == 0) 0 else (self.frame_perf.scroll_sync_ns_total / frame_count) / 1_000;
        const avg_render_update_us = if (frame_count == 0) 0 else (self.frame_perf.render_state_update_ns_total / frame_count) / 1_000;
        const avg_serialize_us = if (frame_count == 0) 0 else (self.frame_perf.snapshot_serialize_ns_total / frame_count) / 1_000;

        if (slow) {
            ghostty_log.warn("core perf fillSnapshot session=0x{x} topRow={} dirty={s} dirtyRows={} requiredBytes={} scrollUs={} renderUpdateUs={} serializeUs={} avgDirtyRows={} full={} partial={} imgPlacements={} imgPayloads={} imgPayloadBytes={} imgGen={} imgSection={} imgRebuilds={} imgPlacementUs={} imgWriteUs={}", .{
                @intFromPtr(self),
                top_row,
                dirty_state,
                dirty_rows,
                required_bytes,
                timing.scroll_sync_ns / 1_000,
                timing.render_state_update_ns / 1_000,
                snapshot_serialize_ns / 1_000,
                avg_dirty_rows,
                self.frame_perf.full_rebuilds,
                self.frame_perf.partial_updates,
                self.frame_perf.last_kitty_placements,
                self.frame_perf.last_kitty_payloads,
                self.frame_perf.last_kitty_payload_bytes,
                self.frame_perf.last_kitty_placements_generation,
                self.frame_perf.last_kitty_section,
                self.frame_perf.kitty_rebuilds,
                self.frame_perf.kitty_placement_ns_total / 1_000,
                self.frame_perf.kitty_payload_write_ns_total / 1_000,
            });
            return;
        }

        ghostty_log.debug("core perf fillSnapshot session=0x{x} frames={} avgDirtyRows={} maxDirtyRows={} full={} partial={} avgScrollUs={} avgRenderUpdateUs={} avgSerializeUs={} lastTopRow={} lastDirty={s} lastDirtyRows={} requiredBytes={} imgPlacements={} imgPayloads={} imgPayloadBytes={} imgGen={} imgSection={} imgRebuilds={}", .{
            @intFromPtr(self),
            frame_count,
            avg_dirty_rows,
            self.frame_perf.max_dirty_rows,
            self.frame_perf.full_rebuilds,
            self.frame_perf.partial_updates,
            avg_scroll_us,
            avg_render_update_us,
            avg_serialize_us,
            top_row,
            dirty_state,
            dirty_rows,
            required_bytes,
            self.frame_perf.last_kitty_placements,
            self.frame_perf.last_kitty_payloads,
            self.frame_perf.last_kitty_payload_bytes,
            self.frame_perf.last_kitty_placements_generation,
            self.frame_perf.last_kitty_section,
            self.frame_perf.kitty_rebuilds,
        });
    }

    fn currentRenderMetadata(self: *const Session) SerializedRenderMetadata {
        return .{
            .cursor_col = self.cursorCol(),
            .cursor_row = self.cursorRow(),
            .cursor_style = self.cursorStyle(),
            .cursor_visible = self.cursorVisible(),
            .reverse_video = self.reverseVideo(),
        };
    }

    fn buildSnapshotMetadata(self: *const Session, full_rebuild: bool) SnapshotMetadata {
        var metadata: SnapshotMetadata = .{};
        metadata.render = self.currentRenderMetadata();
        metadata.mode_bits = self.modeBits();

        if (full_rebuild or !self.serialized_metadata_valid or !std.meta.eql(metadata.render, self.last_serialized_render_metadata)) {
            metadata.flags |= snapshot_metadata_render;
        }
        if (full_rebuild or !self.serialized_metadata_valid or metadata.mode_bits != self.last_serialized_mode_bits) {
            metadata.flags |= snapshot_metadata_mode_bits;
        }

        fillSnapshotPalette(&metadata.palette, self);
        if (full_rebuild or !self.serialized_metadata_valid or !std.mem.eql(u32, metadata.palette[0..], self.last_serialized_palette[0..])) {
            metadata.flags |= snapshot_metadata_palette;
        }
        metadata.selection_revision = self.selection_revision;
        metadata.selection_state = self.selectionGestureState();
        if (full_rebuild or !self.serialized_metadata_valid or
            metadata.selection_revision != self.last_serialized_selection_revision or
            metadata.selection_state != self.last_serialized_selection_state or
            self.viewport_top_row != self.last_serialized_selection_top_row)
        {
            metadata.flags |= snapshot_metadata_selection;
        }

        return metadata;
    }

    fn commitSerializedMetadata(self: *Session, metadata: *const SnapshotMetadata) !void {
        if ((metadata.flags & snapshot_metadata_render) != 0) {
            self.last_serialized_render_metadata = metadata.render;
        }
        if ((metadata.flags & snapshot_metadata_mode_bits) != 0) {
            self.last_serialized_mode_bits = metadata.mode_bits;
        }
        if ((metadata.flags & snapshot_metadata_palette) != 0) {
            self.last_serialized_palette = metadata.palette;
        }
        if ((metadata.flags & snapshot_metadata_selection) != 0) {
            self.last_serialized_selection_revision = metadata.selection_revision;
            self.last_serialized_selection_state = metadata.selection_state;
            self.last_serialized_selection_top_row = self.viewport_top_row;
        }
        if ((metadata.flags & snapshot_metadata_images) != 0) {
            // Update sent_images only for payload records that were actually written.
            // Visible images without a payload (still pending in native) remain unsent so
            // the next snapshot includes the section once their pixels are available.
            for (self.scratch_kitty_payloads.items) |payload| {
                self.sent_images.putAssumeCapacity(payload.image_id, payload.image_generation);
            }
            // Drop map entries for images that are no longer in the visible placement list.
            var it = self.sent_images.iterator();
            while (it.next()) |entry| {
                const image_id = entry.key_ptr.*;
                var visible = false;
                for (self.scratch_kitty_placements.items) |placement| {
                    if (placement.image_id == image_id) {
                        visible = true;
                        break;
                    }
                }
                if (!visible) {
                    _ = self.sent_images.remove(image_id);
                }
            }
            self.kitty_placements_valid = true;
            self.kitty_serialized_placements_generation = self.kitty_pending_placements_generation;
            self.kitty_section_pending = false;
            self.kitty_inventory_changed = false;
        }
        self.serialized_metadata_valid = true;
    }

    fn snapshotRequiredBytes(self: *Session, metadata: *const SnapshotMetadata) !usize {
        const rows: usize = self.render_state.rows;

        var total: usize = snapshot_header_bytes;
        if ((metadata.flags & snapshot_metadata_palette) != 0) {
            total += termux_palette_len * @sizeOf(u32);
        }
        if ((metadata.flags & snapshot_metadata_render) != 0) {
            total += snapshot_render_metadata_bytes;
        }
        if ((metadata.flags & snapshot_metadata_mode_bits) != 0) {
            total += snapshot_mode_bits_bytes;
        }
        total += @as(usize, self.partialDirtyRowCount()) * @sizeOf(u32);
        for (0..rows) |row_index| {
            if (!self.shouldSerializeRow(row_index)) {
                continue;
            }

            total = (total + 7) & ~@as(usize, 7);
            total += try self.snapshotRowRequiredBytes(row_index);
        }
        if ((metadata.flags & snapshot_metadata_selection) != 0) {
            total = (total + 7) & ~@as(usize, 7);
            total += snapshot_selection_header_bytes + rows * (2 * @sizeOf(i32));
        }
        if ((metadata.flags & snapshot_metadata_images) != 0) {
            total = (total + 7) & ~@as(usize, 7);
            total += self.kittyImagesRequiredBytes();
        }

        return total;
    }

    fn snapshotRowRequiredBytes(self: *const Session, row_index: usize) !usize {
        const cols: usize = self.render_state.cols;
        const row_data = self.render_state.row_data.slice();
        const row_cells = row_data.items(.cells);
        const cells = row_cells[row_index].slice();
        const raw_cells = cells.items(.raw);
        const grapheme_cells = cells.items(.grapheme);

        var chars: usize = 0;
        var has_cell_layout = false;
        for (0..cols) |column| {
            const raw_cell = raw_cells[column];
            const width = snapshotCellWidth(raw_cell);
            if (width == 0) {
                // Wide spacer tail/head: serialized with width 0 and length 0.
                has_cell_layout = true;
                continue;
            }
            if (!raw_cell.hasText() or raw_cell.codepoint() == ghostty.kitty.graphics.unicode.placeholder) {
                // A cell that occupies display columns but carries no text (background-only
                // cell, empty codepoint or Kitty unicode placeholder) is serialized as spaces.
                // The packed row text must keep one grapheme cluster per displayed column;
                // emitting no char here shifts every later cell left in the renderer.
                chars += width;
                if (width != 1) has_cell_layout = true;
                continue;
            }

            var length: usize = utf16LengthForCodepoint(raw_cell.codepoint());
            if (raw_cell.hasGrapheme()) {
                for (grapheme_cells[column]) |cp| {
                    length += utf16LengthForCodepoint(cp);
                }
            }
            chars += length;
            if (width != 1 or length != 1) has_cell_layout = true;
        }

        // Row header (charsUsed u32, flags u32, contentHash u64). Simple rows omit the
        // cell-layout arrays entirely; complex rows carry lengths (u16*cols) and widths
        // (u8*cols) before the 8-byte-aligned styles array.
        const layout_bytes: usize = if (has_cell_layout) (cols * 2) + (cols * 1) else 0;
        const base_size = snapshot_row_header_bytes + layout_bytes;
        const styles_padding = (8 - (base_size % 8)) % 8;
        return base_size + styles_padding + (cols * 8) + (cols * 4) + (chars * 2);
    }

    fn kittyPixelFormat(image: anytype) u32 {
        return switch (image.format) {
            .rgb => 1,
            .rgba => 0,
            else => 0,
        };
    }

    fn kittyImageLayerValue(layer: ghostty.RenderState.ImageLayer) u8 {
        return switch (layer) {
            .below_background => ImageLayerBelowBackground,
            .below_text => ImageLayerBelowText,
            .above_text => ImageLayerAboveText,
        };
    }

    fn rebuildKittyPlacements(self: *Session) !void {
        self.scratch_kitty_placements.clearRetainingCapacity();
        const storage = &self.terminal.screens.active.kitty_images;
        if (self.terminal.cols == 0 or self.terminal.rows == 0) {
            return;
        }

        var it = self.render_state.imagePlacementIterator();
        while (it.next()) |p| {
            if (p.image_id == 0) continue;
            if (p.width == 0 or p.height == 0) continue;
            const image = storage.images.getPtr(p.image_id) orelse continue;
            if (image.width == 0 or image.height == 0) continue;
            const pixel_format = kittyPixelFormat(image);
            try self.scratch_kitty_placements.append(self.alloc, .{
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
                .pixel_format = pixel_format,
                .layer = kittyImageLayerValue(p.layer),
                .z = p.z,
            });
        }

        // Keep the iterator order for equal (layer, z). Java relies on this order and does not sort.
        std.mem.sort(SnapshotImagePlacement, self.scratch_kitty_placements.items, {}, struct {
            fn lessThan(_: void, a: SnapshotImagePlacement, b: SnapshotImagePlacement) bool {
                if (a.layer != b.layer) return a.layer < b.layer;
                return a.z < b.z;
            }
        }.lessThan);
    }

    fn hasSentImage(self: *const Session, placement: *const SnapshotImagePlacement) bool {
        const sent_generation = self.sent_images.get(placement.image_id) orelse return false;
        return sent_generation == placement.image_generation;
    }

    fn prepareKittyImages(self: *Session, full_rebuild: bool, full_render_rebuild: bool) !void {
        self.scratch_kitty_payloads.clearRetainingCapacity();

        // Kitty image ids and generations belong to the active screen storage. Switching screens
        // must drop the sent map so identical ids on the other screen cannot look already sent.
        const alternate = self.alternateBufferActive();
        if (!self.kitty_sent_screen_initialized) {
            self.kitty_sent_screen_initialized = true;
            self.kitty_sent_screen_alt = alternate;
        } else if (self.kitty_sent_screen_alt != alternate) {
            self.kitty_sent_screen_alt = alternate;
            self.kitty_placements_valid = false;
            self.kitty_inventory_valid = false;
            if (self.sent_images.capacity() > 0) {
                self.sent_images.clearRetainingCapacity();
            }
        }

        // Image ids are screen-local storage keys. An authoritative live-id list lets Java drop
        // decoded bitmaps/payloads of deleted images while keeping scrollback images (still in
        // storage) warm. Scrolling/resizing only moves pins and does not change `generation`.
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
                self.kitty_inventory_changed = true;
            }
        }

        const placements_generation = self.render_state.imagePlacementsGeneration();
        const must_rebuild = full_rebuild or full_render_rebuild or
            !self.kitty_placements_valid or
            placements_generation != self.kitty_serialized_placements_generation;
        if (must_rebuild) {
            const placement_start_ns = nanoTimestamp();
            try self.rebuildKittyPlacements();
            self.frame_perf.kitty_rebuilds += 1;
            self.frame_perf.kitty_placement_ns_total += elapsedNanos(placement_start_ns);
        }
        self.kitty_pending_placements_generation = placements_generation;

        if (self.scratch_kitty_placements.items.len > 0) {
            const payload_storage = &self.terminal.screens.active.kitty_images;
            for (self.scratch_kitty_placements.items) |placement| {
                if (self.hasSentImage(&placement)) continue;
                var duplicate = false;
                for (self.scratch_kitty_payloads.items) |payload| {
                    if (payload.image_id == placement.image_id) {
                        duplicate = true;
                        break;
                    }
                }
                if (duplicate) continue;

                const image = payload_storage.images.getPtr(placement.image_id) orelse continue;
                const render_data = image.renderData();
                const pixel_bytes = render_data.bytes() orelse continue;
                if (pixel_bytes.len == 0) continue;
                if (image.width == 0 or image.height == 0) continue;
                const transport_format = kittyPixelFormat(image);
                const bytes_per_pixel: usize = if (transport_format == 1) 3 else 4;
                const expected_len = @as(usize, image.width) * @as(usize, image.height) * bytes_per_pixel;
                if (pixel_bytes.len < expected_len) continue;
                const length = std.math.cast(u32, expected_len) orelse continue;
                try self.scratch_kitty_payloads.append(self.alloc, .{
                    .image_id = placement.image_id,
                    .image_generation = placement.image_generation,
                    .transport_format = transport_format,
                    .width = image.width,
                    .height = image.height,
                    .offset_in_section = 0,
                    .length = length,
                });
            }
        }

        var payload_offset: usize = 0;
        for (self.scratch_kitty_payloads.items) |*payload| {
            payload.offset_in_section = std.math.cast(u32, payload_offset) orelse return error.InvalidSnapshotRow;
            payload_offset += payload.length;
        }
        self.frame_perf.last_kitty_placements = std.math.cast(u32, self.scratch_kitty_placements.items.len) orelse std.math.maxInt(u32);
        self.frame_perf.last_kitty_payloads = std.math.cast(u32, self.scratch_kitty_payloads.items.len) orelse std.math.maxInt(u32);
        self.frame_perf.last_kitty_payload_bytes = std.math.cast(u32, payload_offset) orelse std.math.maxInt(u32);
        self.frame_perf.last_kitty_placements_generation = placements_generation;
        self.frame_perf.last_kitty_section = full_rebuild or full_render_rebuild or must_rebuild or
            self.scratch_kitty_payloads.items.len > 0 or self.kitty_section_pending
            or self.kitty_inventory_changed;

        if (self.scratch_kitty_payloads.items.len > 0) {
            const additional: u32 = std.math.cast(u32, self.scratch_kitty_payloads.items.len) orelse return error.InvalidSnapshotRow;
            try self.sent_images.ensureUnusedCapacity(self.alloc, additional);
        }
    }

    fn kittySectionIncluded(self: *const Session) bool {
        return self.frame_perf.last_kitty_section;
    }

    fn kittyImagesRequiredBytes(self: *const Session) usize {
        var total: usize = snapshot_images_header_bytes;
        total += self.scratch_kitty_placements.items.len * snapshot_image_placement_bytes;
        total = (total + 7) & ~@as(usize, 7);
        total += self.scratch_kitty_payloads.items.len * snapshot_image_payload_bytes;
        total = (total + 7) & ~@as(usize, 7);
        total += self.kitty_live_images.items.len * @sizeOf(u32);
        total = (total + 7) & ~@as(usize, 7);
        for (self.scratch_kitty_payloads.items) |payload| {
            total += payload.length;
        }
        return total;
    }

    fn writeSnapshotSelection(self: *Session, writer: *BufferWriter) !void {
        const screen = self.terminal.screens.active;
        const rows: usize = self.render_state.rows;
        try writer.writeU64(self.selection_revision);

        var flags: u32 = 0;
        var anchor_col: i32 = -1;
        var anchor_row: i32 = -1;
        var focus_col: i32 = -1;
        var focus_row: i32 = -1;
        if (screen.selection) |sel| {
            flags |= snapshot_selection_flags_present;
            if (sel.rectangle) flags |= snapshot_selection_flags_rectangle;
            switch (sel.order(screen)) {
                .forward, .mirrored_forward => {},
                .reverse, .mirrored_reverse => flags |= snapshot_selection_flags_reversed,
            }
            const start_point = screen.pages.pointFromPin(.screen, sel.start());
            const end_point = screen.pages.pointFromPin(.screen, sel.end());
            if (start_point != null and end_point != null) {
                flags |= snapshot_selection_flags_has_endpoints;
                const history = std.math.cast(i32, self.activeTranscriptRows()) orelse std.math.maxInt(i32);
                const start_coord = start_point.?.screen;
                const end_coord = end_point.?.screen;
                anchor_col = @intCast(start_coord.x);
                anchor_row = (std.math.cast(i32, start_coord.y) orelse std.math.maxInt(i32)) - history;
                focus_col = @intCast(end_coord.x);
                focus_row = (std.math.cast(i32, end_coord.y) orelse std.math.maxInt(i32)) - history;
            }
        }

        try writer.writeU32(flags);
        try writer.writeU32(self.selectionGestureState());
        try writer.writeI32(anchor_col);
        try writer.writeI32(anchor_row);
        try writer.writeI32(focus_col);
        try writer.writeI32(focus_row);
        const row_count: u32 = std.math.cast(u32, rows) orelse return error.InvalidSnapshotRow;
        try writer.writeU32(row_count);

        const row_data = self.render_state.row_data.slice();
        const row_selections = row_data.items(.selection);
        const has_selection = screen.selection != null;
        for (0..rows) |row_index| {
            var start_col: i32 = -1;
            var end_col: i32 = -1;
            if (has_selection and row_index < row_selections.len) {
                if (row_selections[row_index]) |range| {
                    start_col = @intCast(range[0]);
                    end_col = @intCast(range[1]);
                }
            }
            try writer.writeI32(start_col);
            try writer.writeI32(end_col);
        }
    }

    fn writeKittyImages(self: *Session, writer: *BufferWriter) !void {
        const placement_count: u32 = std.math.cast(u32, self.scratch_kitty_placements.items.len) orelse return error.InvalidSnapshotRow;
        const payload_count: u32 = std.math.cast(u32, self.scratch_kitty_payloads.items.len) orelse return error.InvalidSnapshotRow;
        const live_image_count: u32 = std.math.cast(u32, self.kitty_live_images.items.len) orelse return error.InvalidSnapshotRow;
        try writer.writeU32(placement_count);
        try writer.writeU32(payload_count);
        try writer.writeU64(self.kitty_pending_placements_generation);
        try writer.writeU64(self.kitty_inventory_generation);
        try writer.writeU32(live_image_count);
        try writer.writeU32(0);

        for (self.scratch_kitty_placements.items) |placement| {
            try writer.writeU32(placement.image_id);
            try writer.writeU32(placement.placement_id);
            try writer.writeU64(placement.image_generation);
            try writer.writeI32(placement.x);
            try writer.writeI32(placement.y);
            try writer.writeU32(placement.cols);
            try writer.writeU32(placement.rows);
            try writer.writeU32(placement.offset_x);
            try writer.writeU32(placement.offset_y);
            try writer.writeU32(placement.dest_width);
            try writer.writeU32(placement.dest_height);
            try writer.writeU32(placement.source_x);
            try writer.writeU32(placement.source_y);
            try writer.writeU32(placement.source_width);
            try writer.writeU32(placement.source_height);
            try writer.writeU32(placement.image_width);
            try writer.writeU32(placement.image_height);
            try writer.writeU32(placement.pixel_format);
            try writer.writeU8(placement.layer);
            try writer.writeU8(0);
            try writer.writeU8(0);
            try writer.writeU8(0);
            try writer.writeI32(placement.z);
            // Match @sizeOf(SnapshotImagePlacement): extern struct rounds up to 8 bytes.
            try writer.writeU32(0);
        }

        while (writer.offset % 8 != 0) {
            try writer.writeU8(0);
        }
        for (self.scratch_kitty_payloads.items) |payload| {
            try writer.writeU32(payload.image_id);
            try writer.writeU32(payload.transport_format);
            try writer.writeU32(payload.width);
            try writer.writeU32(payload.height);
            try writer.writeU64(payload.image_generation);
            try writer.writeU32(payload.offset_in_section);
            try writer.writeU32(payload.length);
        }
        for (self.kitty_live_images.items) |image_id| {
            try writer.writeU32(image_id);
        }
        while (writer.offset % 8 != 0) {
            try writer.writeU8(0);
        }

        if (self.scratch_kitty_payloads.items.len > 0) {
            const payload_start_ns = nanoTimestamp();
            const storage = &self.terminal.screens.active.kitty_images;
            for (self.scratch_kitty_payloads.items) |payload| {
                const image = storage.images.getPtr(payload.image_id) orelse return error.InvalidSnapshotRow;
                if (image.generation != payload.image_generation) return error.InvalidSnapshotRow;
                const render_data = image.renderData();
                const pixel_bytes = render_data.bytes() orelse return error.InvalidSnapshotRow;
                if (pixel_bytes.len < payload.length) return error.InvalidSnapshotRow;
                try writer.writeBytes(pixel_bytes[0..payload.length]);
            }
            self.frame_perf.kitty_payload_write_ns_total += elapsedNanos(payload_start_ns);
        }
    }

    fn writeSnapshotRow(self: *Session, writer: *BufferWriter, row_index: usize) !void {
        const cols: usize = self.render_state.cols;
        self.scratch_utf16.clearRetainingCapacity();
        try self.scratch_utf16.ensureTotalCapacity(self.alloc, cols);
        try self.scratch_cell_lengths.resize(self.alloc, cols);
        try self.scratch_cell_widths.resize(self.alloc, cols);
        try self.scratch_cell_styles.resize(self.alloc, cols);
        try self.scratch_cell_underline_colors.resize(self.alloc, cols);

        const row_data = self.render_state.row_data.slice();
        const row_rows = row_data.items(.raw);
        const row_pins = row_data.items(.pin);
        const row_cells = row_data.items(.cells);
        const row_pin = row_pins[row_index];
        const cells = row_cells[row_index].slice();
        const raw_cells = cells.items(.raw);
        const grapheme_cells = cells.items(.grapheme);
        if (raw_cells.len < cols or grapheme_cells.len < cols) {
            ghostty_log.err("core fillSnapshot cell data mismatch session=0x{x} row={} renderCols={} raw={} grapheme={}", .{
                @intFromPtr(self),
                row_index,
                cols,
                raw_cells.len,
                grapheme_cells.len,
            });
            return error.InvalidSnapshotRow;
        }
        if (log_fill_snapshot_rows) {
            ghostty_log.debug("core fillSnapshot row session=0x{x} row={} wrap={} managedTextCols={}", .{
                @intFromPtr(self),
                row_index,
                row_rows[row_index].wrap,
                raw_cells.len,
            });
        }

        var has_cell_layout = false;
        for (0..cols) |column| {
            const raw_cell = raw_cells[column];
            const effective_style: ghostty.Style = if (raw_cell.hasStyling()) row_pin.style(&raw_cell) else .{};
            const width = snapshotCellWidth(raw_cell);
            const cell_start = self.scratch_utf16.items.len;
            self.scratch_cell_widths.items[column] = width;
            self.scratch_cell_styles.items[column] = encodeTermuxStyle(raw_cell, effective_style);
            self.scratch_cell_underline_colors.items[column] = encodeTermuxUnderlineColor(effective_style);

            if (width == 0) {
                self.scratch_cell_lengths.items[column] = 0;
                has_cell_layout = true;
                continue;
            }
            if (!raw_cell.hasText() or raw_cell.codepoint() == ghostty.kitty.graphics.unicode.placeholder) {
                // Serialize one space per displayed column: a background-only or placeholder
                // cell still owns its column, and the packed text is walked sequentially by
                // the renderer. Omitting it here shifts every following glyph left.
                for (0..width) |_| {
                    try self.scratch_utf16.append(self.alloc, ' ');
                }
                self.scratch_cell_lengths.items[column] = @intCast(width);
                if (width != 1) has_cell_layout = true;
                continue;
            }

            try appendCodepointUtf16(&self.scratch_utf16, self.alloc, raw_cell.codepoint());
            if (raw_cell.hasGrapheme()) {
                for (grapheme_cells[column]) |cp| {
                    try appendCodepointUtf16(&self.scratch_utf16, self.alloc, cp);
                }
            }

            const length = self.scratch_utf16.items.len - cell_start;
            const length_u16 = std.math.cast(u16, length) orelse return error.InvalidSnapshotRow;
            self.scratch_cell_lengths.items[column] = length_u16;
            if (width != 1 or length_u16 != 1) has_cell_layout = true;
        }

        if (self.scratch_cell_lengths.items.len != cols or self.scratch_cell_widths.items.len != cols or self.scratch_cell_styles.items.len != cols or self.scratch_cell_underline_colors.items.len != cols) {
            ghostty_log.err(
                "core fillSnapshot cell scratch mismatch session=0x{x} row={} cols={} lengths={} widths={} styles={} underlineColors={}",
                .{
                    @intFromPtr(self),
                    row_index,
                    cols,
                    self.scratch_cell_lengths.items.len,
                    self.scratch_cell_widths.items.len,
                    self.scratch_cell_styles.items.len,
                    self.scratch_cell_underline_colors.items.len,
                },
            );
            return error.InvalidSnapshotRow;
        }

        // Fixed hash field order: charsUsed, cols, wrap, hasCellLayout, UTF-16 text,
        // styles, underline colours, then (for complex rows) cell lengths and widths.
        // Cell text starts are derived from the sequential lengths and are not hashed.
        var hash: u64 = FNV_OFFSET_BASIS;
        hash = mixHash(hash, @as(u64, self.scratch_utf16.items.len));
        hash = mixHash(hash, @as(u64, cols));
        hash = mixHash(hash, @as(u64, @intFromBool(row_rows[row_index].wrap)));
        hash = mixHash(hash, @as(u64, @intFromBool(has_cell_layout)));

        for (self.scratch_utf16.items) |char| {
            hash = mixHash(hash, @as(u64, char));
        }
        for (self.scratch_cell_styles.items) |style| {
            hash = mixHash(hash, style);
        }
        for (self.scratch_cell_underline_colors.items) |color| {
            hash = mixHash(hash, color);
        }
        if (has_cell_layout) {
            for (self.scratch_cell_lengths.items) |length| {
                hash = mixHash(hash, @as(u64, length));
            }
            for (self.scratch_cell_widths.items) |width| {
                hash = mixHash(hash, @as(u64, width));
            }
        }

        const row_flags: u32 =
            (if (row_rows[row_index].wrap) snapshot_row_flag_line_wrap else 0)
            | (if (has_cell_layout) snapshot_row_flag_cell_layout else 0);
        try writer.writeU32(std.math.cast(u32, self.scratch_utf16.items.len) orelse return error.InvalidSnapshotRow);
        try writer.writeU32(row_flags);
        try writer.writeU64(hash);
        if (has_cell_layout) {
            for (self.scratch_cell_lengths.items) |length| {
                try writer.writeU16(length);
            }
            for (self.scratch_cell_widths.items) |width| {
                try writer.writeU8(width);
            }
            while (writer.offset % 8 != 0) {
                try writer.writeU8(0);
            }
        }
        for (self.scratch_cell_styles.items) |style| {
            try writer.writeU64(style);
        }
        for (self.scratch_cell_underline_colors.items) |color| {
            try writer.writeU32(color);
        }
        for (self.scratch_utf16.items) |unit| {
            try writer.writeU16(unit);
        }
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
                const display_width = snapshotCellWidth(raw_cell);
                if (display_width == 0) {
                    column += 1;
                    continue;
                }

                const link = viewportCellLinkForRowCell(page, pin.y, column, raw_cell);
                if (active_link) |current| {
                    if (link == null or link.?.id != current.id) {
                        try self.appendViewportLinkRecord(row_index, active_segment_start, column, current.uri, &string_table_bytes);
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
                try self.appendViewportLinkRecord(row_index, active_segment_start, cols, current.uri, &string_table_bytes);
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
        string_table_bytes: *usize,
    ) !void {
        if (end_column_exclusive <= start_column or uri.len == 0) {
            return;
        }

        const string_ref = try self.internViewportLinkUri(uri, string_table_bytes);
        try self.scratch_viewport_link_records.append(self.alloc, .{
            .row = std.math.cast(u32, row_index) orelse return error.InvalidViewportLinks,
            .start_column = std.math.cast(u32, start_column) orelse return error.InvalidViewportLinks,
            .end_column_exclusive = std.math.cast(u32, end_column_exclusive) orelse return error.InvalidViewportLinks,
            .string_offset = string_ref.offset,
            .string_length = string_ref.length,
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
        switch (style) {
            .default => {
                self.session.terminal.screens.active.cursor.cursor_style = .block;
                self.session.terminal.modes.set(.cursor_blinking, true);
            },
            .blinking_block => {
                self.session.terminal.screens.active.cursor.cursor_style = .block;
                self.session.terminal.modes.set(.cursor_blinking, true);
            },
            .steady_block => {
                self.session.terminal.screens.active.cursor.cursor_style = .block;
                self.session.terminal.modes.set(.cursor_blinking, false);
            },
            .blinking_underline => {
                self.session.terminal.screens.active.cursor.cursor_style = .underline;
                self.session.terminal.modes.set(.cursor_blinking, true);
            },
            .steady_underline => {
                self.session.terminal.screens.active.cursor.cursor_style = .underline;
                self.session.terminal.modes.set(.cursor_blinking, false);
            },
            .blinking_bar => {
                self.session.terminal.screens.active.cursor.cursor_style = .bar;
                self.session.terminal.modes.set(.cursor_blinking, true);
            },
            .steady_bar => {
                self.session.terminal.screens.active.cursor.cursor_style = .bar;
                self.session.terminal.modes.set(.cursor_blinking, false);
            },
        }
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
    session.* = undefined;
    session.alloc = native_allocator;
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
    session.scratch_kitty_payloads = .empty;
    session.sent_images = .empty;
    session.kitty_placements_valid = false;
    session.kitty_serialized_placements_generation = 0;
    session.kitty_pending_placements_generation = 0;
    session.kitty_section_pending = false;
    session.kitty_sent_screen_alt = false;
    session.kitty_sent_screen_initialized = false;
    session.kitty_inventory_generation = 0;
    session.kitty_inventory_storage_generation = 0;
    session.kitty_inventory_alt = false;
    session.kitty_inventory_valid = false;
    session.kitty_inventory_changed = false;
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
    session.serialized_metadata_valid = false;
    session.last_serialized_render_metadata = .{
        .cursor_col = 0,
        .cursor_row = 0,
        .cursor_style = 0,
        .cursor_visible = false,
        .reverse_video = false,
    };
    session.last_serialized_mode_bits = 0;
    session.last_serialized_palette = @splat(0);
    session.frame_perf = .{};
    session.mouse_pressed_buttons = 0;
    session.mouse_last_cell = .{ .x = 0, .y = 0 };
    session.mouse_last_cell_valid = false;
    session.kitty_keyboard_explicit = false;
    session.selection_gesture = .init;
    session.selection_revision = 0;
    session.last_serialized_selection_revision = 0;
    session.last_serialized_selection_state = 0;
    session.last_serialized_selection_top_row = 0;
    session.terminal.width_px = @as(u32, parsed_columns) * parsed_cell_width_pixels;
    session.terminal.height_px = @as(u32, parsed_rows) * parsed_cell_height_pixels;
    if (ghostty.sys.decode_png == null) {
        ghostty.sys.decode_png = &decodePngAlloc;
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
    ghostty_log.info("core destroy session=0x{x}", .{@intFromPtr(handle)});
    handle.deinit();
    native_allocator.destroy(handle);
}

pub export fn termux_ghostty_session_reset(session: ?*Session) void {
    const handle = session orelse return;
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
    handle.requestFullSnapshotRefresh();
}

pub export fn termux_ghostty_session_program_status_snapshot(session: ?*Session) ?[*:0]u8 {
    const handle = session orelse return null;
    const owned = handle.programStatusSnapshot() catch return null;
    return owned.ptr;
}

pub export fn termux_ghostty_session_program_status_process_ended(session: ?*Session) void {
    const handle = session orelse return;
    ghostty_log.debug("OSC7501 native processEnded session=0x{x}", .{@intFromPtr(handle)});
    handle.dropProgramRecords(true);
}

pub export fn termux_ghostty_session_set_color_scheme(
    session: ?*Session,
    colors: [*]const i32,
    length: usize,
) i32 {
    const handle = session orelse return -1;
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
    handle.requestFullSnapshotRefresh();
    ghostty_log.debug("core set_color_scheme session=0x{x}", .{@intFromPtr(handle)});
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
    return handle.terminal.compressionActivity();
}

pub export fn termux_ghostty_session_compress_scrollback(session: ?*Session) i32 {
    const handle = session orelse return compression_result_unsupported;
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
    const out = buffer orelse return 0;
    return handle.drainPendingOutput(out[0..capacity]);
}

pub export fn termux_ghostty_session_set_viewport_top_row(
    session: ?*Session,
    top_row: i32,
) i32 {
    const handle = session orelse return 0;
    return handle.setViewportTopRow(top_row);
}

pub export fn termux_ghostty_session_get_viewport_top_row(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return handle.viewport_top_row;
}

pub export fn termux_ghostty_session_request_full_snapshot_refresh(session: ?*Session) void {
    const handle = session orelse return;
    handle.requestFullSnapshotRefresh();
}

pub export fn termux_ghostty_session_invalidate_image_payload(
    session: ?*Session,
    image_id: u32,
    image_generation: u64,
) void {
    const handle = session orelse return;
    if (handle.sent_images.get(image_id)) |sent_generation| {
        if (sent_generation == image_generation) {
            _ = handle.sent_images.remove(image_id);
            handle.kitty_section_pending = true;
            handle.markRenderStateDirty();
        }
    }
}

pub export fn termux_ghostty_session_reset_image_payloads(session: ?*Session) void {
    const handle = session orelse return;
    if (handle.sent_images.capacity() > 0) {
        handle.sent_images.clearRetainingCapacity();
    }
    handle.kitty_section_pending = true;
    handle.markRenderStateDirty();
}

/// Advances Kitty animations to `now_ms` (monotonic milliseconds). Returns the delay in
/// milliseconds until the next frame change, or -1 when no animation needs a future tick.
pub export fn termux_ghostty_session_animation_tick(session: ?*Session, now_ms: u64) i64 {
    const handle = session orelse return -1;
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
    return handle.promptStartExternalRow();
}

pub export fn termux_ghostty_session_fill_prompt_rows(
    session: ?*Session,
    out: ?[*]i32,
    capacity: usize,
) usize {
    const handle = session orelse return 0;
    const rows = out orelse return 0;
    return handle.fillPromptRows(rows[0..capacity]);
}

pub export fn termux_ghostty_session_prompt_rows_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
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
    return handle.tryPromptClick(column, external_row);
}

pub export fn termux_ghostty_session_scroll_to_prompt(session: ?*Session, delta: i32) i32 {
    const handle = session orelse return 0;
    return handle.scrollToPrompt(delta);
}

pub export fn termux_ghostty_session_last_command_exit_code(session: ?*const Session) i32 {
    const handle = session orelse return std.math.minInt(i32);
    return handle.last_command_exit_code;
}

pub export fn termux_ghostty_session_last_command_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    return handle.last_command_generation;
}

pub export fn termux_ghostty_session_is_command_running(session: ?*const Session) bool {
    const handle = session orelse return false;
    return handle.command_running;
}

pub export fn termux_ghostty_session_command_start_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    return handle.command_start_generation;
}

pub export fn termux_ghostty_session_command_start_time_millis(session: ?*const Session) i64 {
    const handle = session orelse return 0;
    return handle.command_start_time_millis;
}

pub export fn termux_ghostty_session_last_command_had_start(session: ?*const Session) bool {
    const handle = session orelse return false;
    return handle.last_command_had_start;
}

pub fn termux_ghostty_session_last_command_line(session: ?*const Session) ?[:0]u8 {
    const handle = session orelse return null;
    return handle.lastCommandLine();
}

pub fn termux_ghostty_session_last_command_error(session: ?*const Session) ?[:0]u8 {
    const handle = session orelse return null;
    return handle.lastCommandError();
}

pub export fn termux_ghostty_session_fill_snapshot_current_viewport(
    session: ?*Session,
    buffer: ?[*]u8,
    capacity: usize,
) i32 {
    const handle = session orelse return -1;
    const out = buffer orelse return -1;
    return fillSnapshotCurrentViewport(handle, out[0..capacity]);
}

pub export fn termux_ghostty_session_fill_viewport_links(
    session: ?*Session,
    buffer: ?[*]u8,
    capacity: usize,
) i32 {
    const handle = session orelse return -1;
    const out = buffer orelse return -1;
    return fillViewportLinksCurrentViewport(handle, out[0..capacity]);
}

pub export fn termux_ghostty_session_fill_snapshot(
    session: ?*Session,
    top_row: i32,
    buffer: ?[*]u8,
    capacity: usize,
) i32 {
    const handle = session orelse return -1;
    const out = buffer orelse return -1;
    _ = handle.setViewportTopRow(top_row);
    return fillSnapshotCurrentViewport(handle, out[0..capacity]);
}

fn fillSnapshotCurrentViewport(handle: *Session, out: []u8) i32 {
    const top_row = handle.viewport_top_row;

    if (log_fill_snapshot_summary) {
        ghostty_log.debug("core fillSnapshot start session=0x{x} topRow={} capacity={} terminalRows={} terminalCols={} activeRows={} transcriptRows={} alt={}", .{
            @intFromPtr(handle),
            top_row,
            out.len,
            handle.terminal.rows,
            handle.terminal.cols,
            handle.activeRows(),
            handle.activeTranscriptRows(),
            handle.alternateBufferActive(),
        });
    }

    const render_timing = handle.updateRenderStateIfNeeded() catch |err| {
        ghostty_log.err("core fillSnapshot render state failed session=0x{x} topRow={} err={any}", .{ @intFromPtr(handle), top_row, err });
        return -1;
    };
    const dirty_rows = handle.dirtyRowCount();
    const partial_dirty_rows = handle.partialDirtyRowCount();
    if (log_fill_snapshot_summary) {
        ghostty_log.debug("core fillSnapshot render state ready session=0x{x} renderRows={} renderCols={} dirty={any} dirtyRows={} scrollUs={} renderUpdateUs={}", .{
            @intFromPtr(handle),
            handle.render_state.rows,
            handle.render_state.cols,
            handle.render_state.dirty,
            dirty_rows,
            render_timing.scroll_sync_ns / 1_000,
            render_timing.render_state_update_ns / 1_000,
        });
    }

    const full_render_rebuild = handle.render_state.dirty == .full;
    const full_rebuild = !handle.serialized_metadata_valid;
    var snapshot_metadata = handle.buildSnapshotMetadata(full_render_rebuild);
    handle.prepareKittyImages(full_rebuild, full_render_rebuild) catch |err| {
        ghostty_log.err("core fillSnapshot kitty prepare failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -1;
    };
    if (handle.kittySectionIncluded()) {
        snapshot_metadata.flags |= snapshot_metadata_images;
    }
    const required_bytes = handle.snapshotRequiredBytes(&snapshot_metadata) catch |err| {
        ghostty_log.err("core fillSnapshot size failed session=0x{x} topRow={} err={any}", .{ @intFromPtr(handle), top_row, err });
        return -1;
    };
    const required_i32 = std.math.cast(i32, required_bytes) orelse return -1;
    if (log_fill_snapshot_summary) {
        ghostty_log.debug("core fillSnapshot required session=0x{x} required={} capacity={} metadataFlags=0x{x}", .{ @intFromPtr(handle), required_bytes, out.len, snapshot_metadata.flags });
    }
    if (out.len < required_bytes) {
        ghostty_log.warn("core fillSnapshot buffer too small session=0x{x} topRow={} required={} capacity={}", .{ @intFromPtr(handle), top_row, required_bytes, out.len });
        return required_i32;
    }

    const snapshot_flags: u32 = switch (handle.render_state.dirty) {
        .full => snapshot_flag_full_rebuild,
        else => 0,
    };
    const snapshot_serialize_start_ns = nanoTimestamp();
    var writer = BufferWriter.init(out);
    writer.writeU32(snapshot_magic) catch return -1;
    writer.writeI32(top_row) catch return -1;
    writer.writeU32(handle.render_state.rows) catch return -1;
    writer.writeU32(handle.render_state.cols) catch return -1;
    writer.writeU32(snapshot_flags) catch return -1;
    writer.writeU32(partial_dirty_rows) catch return -1;
    writer.writeU32(snapshot_metadata.flags) catch return -1;

    if ((snapshot_metadata.flags & snapshot_metadata_palette) != 0) {
        writeSnapshotPalette(&writer, snapshot_metadata.palette[0..]) catch return -1;
    }
    if ((snapshot_metadata.flags & snapshot_metadata_render) != 0) {
        writeSnapshotRenderMetadata(&writer, snapshot_metadata.render) catch return -1;
    }
    if ((snapshot_metadata.flags & snapshot_metadata_mode_bits) != 0) {
        writer.writeU32(snapshot_metadata.mode_bits) catch return -1;
    }

    const row_data = handle.render_state.row_data.slice();
    if (handle.render_state.dirty == .partial) {
        for (row_data.items(.dirty), 0..) |dirty, row_index| {
            if (!dirty) {
                continue;
            }

            writer.writeU32(std.math.cast(u32, row_index) orelse return -1) catch return -1;
        }
    }

    const row_rows = row_data.items(.raw);
    const row_pins = row_data.items(.pin);
    const row_cells = row_data.items(.cells);
    if (row_rows.len < handle.render_state.rows or row_pins.len < handle.render_state.rows or row_cells.len < handle.render_state.rows) {
        ghostty_log.err("core fillSnapshot row data mismatch session=0x{x} renderRows={} rawRows={} pinRows={} cellRows={}", .{
            @intFromPtr(handle),
            handle.render_state.rows,
            row_rows.len,
            row_pins.len,
            row_cells.len,
        });
        return -1;
    }
    for (0..handle.render_state.rows) |row_index| {
        if (!handle.shouldSerializeRow(row_index)) {
            continue;
        }

        while (writer.offset % 8 != 0) {
            writer.writeU8(0) catch return -1;
        }

        handle.writeSnapshotRow(&writer, row_index) catch return -1;
    }
    if ((snapshot_metadata.flags & snapshot_metadata_selection) != 0) {
        while (writer.offset % 8 != 0) {
            writer.writeU8(0) catch return -1;
        }
        handle.writeSnapshotSelection(&writer) catch return -1;
    }
    if ((snapshot_metadata.flags & snapshot_metadata_images) != 0) {
        while (writer.offset % 8 != 0) {
            writer.writeU8(0) catch return -1;
        }
        handle.writeKittyImages(&writer) catch return -1;
    }

    const snapshot_serialize_ns = elapsedNanos(snapshot_serialize_start_ns);
    handle.commitSerializedMetadata(&snapshot_metadata) catch |err| {
        ghostty_log.err("core fillSnapshot metadata commit failed session=0x{x} err={any}", .{ @intFromPtr(handle), err });
        return -1;
    };
    handle.logSnapshotPerfIfNeeded(top_row, required_bytes, dirty_rows, render_timing, snapshot_serialize_ns);
    handle.clearRenderStateDirty();
    return required_i32;
}

fn fillViewportLinksCurrentViewport(handle: *Session, out: []u8) i32 {
    const render_timing = handle.updateRenderStateIfNeeded() catch |err| {
        ghostty_log.err("core fillViewportLinks render state failed session=0x{x} topRow={} err={any}", .{
            @intFromPtr(handle),
            handle.viewport_top_row,
            err,
        });
        return -1;
    };
    _ = render_timing;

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
    }
    for (handle.scratch_viewport_link_strings.items) |entry| {
        writer.writeBytes(entry.uri) catch return -1;
    }

    return required_i32;
}

pub export fn termux_ghostty_session_get_columns(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return @intCast(handle.terminal.cols);
}

pub export fn termux_ghostty_session_get_rows(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return @intCast(handle.terminal.rows);
}

pub export fn termux_ghostty_session_get_active_rows(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return std.math.cast(i32, handle.activeRows()) orelse std.math.maxInt(i32);
}

pub export fn termux_ghostty_session_get_active_transcript_rows(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return std.math.cast(i32, handle.activeTranscriptRows()) orelse std.math.maxInt(i32);
}

pub export fn termux_ghostty_session_get_mode_bits(session: ?*const Session) u32 {
    const handle = session orelse return 0;
    return handle.modeBits();
}

/// Ends a synchronized output hold from the host. Ghostty has no clock, so the
/// caller owns the timeout that protects against a program that never sends
/// DECRST 2026. Clearing an inactive hold is a no-op.
pub export fn termux_ghostty_session_clear_synchronized_output(session: ?*Session) void {
    const handle = session orelse return;
    if (!handle.terminal.modes.get(.synchronized_output)) return;
    handle.terminal.modes.set(.synchronized_output, false);
    handle.markRenderStateDirty();
}

/// Returns true once for each DECSET 2026 request, including repeated `h`
/// while the hold is already active. Ghostty restarts its safety timer on
/// every request, so the host needs the repeats and not only the edge.
pub export fn termux_ghostty_session_take_synchronized_output_set(session: ?*Session) bool {
    const handle = session orelse return false;
    const pending = handle.synchronized_output_set_pending;
    handle.synchronized_output_set_pending = false;
    return pending;
}

pub export fn termux_ghostty_session_get_cursor_row(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return handle.cursorRow();
}

pub export fn termux_ghostty_session_get_cursor_col(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return handle.cursorCol();
}

pub export fn termux_ghostty_session_get_cursor_style(session: ?*const Session) i32 {
    const handle = session orelse return 0;
    return handle.cursorStyle();
}

pub export fn termux_ghostty_session_is_cursor_visible(session: ?*const Session) bool {
    const handle = session orelse return false;
    return handle.cursorVisible();
}

pub export fn termux_ghostty_session_is_reverse_video(session: ?*const Session) bool {
    const handle = session orelse return false;
    return handle.reverseVideo();
}

/// The explicit OSC 12 cursor colour override, or 0 when none is active. The theme/default
/// cursor and the configured cursor colour are resolved on the Java side so the renderer can
/// give the override precedence over the configured colour.
pub export fn termux_ghostty_session_get_cursor_override_color(session: ?*const Session) u32 {
    const handle = session orelse return 0;
    const override = handle.terminal.colors.cursor.override orelse return 0;
    return rgbToArgb(override);
}

pub export fn termux_ghostty_session_is_alternate_buffer_active(session: ?*const Session) bool {
    const handle = session orelse return false;
    return handle.alternateBufferActive();
}

pub export fn termux_ghostty_session_get_progress_state(session: ?*const Session) i32 {
    const handle = session orelse return @backingInt(ProgressState.none);
    return @backingInt(handle.progress_state);
}

pub export fn termux_ghostty_session_get_progress_value(session: ?*const Session) i32 {
    const handle = session orelse return -1;
    return handle.progress_value;
}

pub export fn termux_ghostty_session_get_progress_generation(session: ?*const Session) u64 {
    const handle = session orelse return 0;
    return handle.progress_generation;
}

pub export fn termux_ghostty_session_clear_progress(session: ?*Session) void {
    const handle = session orelse return;
    handle.clearProgress();
    handle.progress_changed = false;
}

pub export fn termux_ghostty_session_consume_notification_title(session: ?*Session) ?[*:0]u8 {
    const handle = session orelse return null;
    const title = handle.consumeNotificationTitle() orelse return null;
    ghostty_log.debug("core consumeNotificationTitle session=0x{x} bytes={}", .{ @intFromPtr(handle), title.len });
    return title.ptr;
}

pub export fn termux_ghostty_session_consume_notification_body(session: ?*Session) ?[*:0]u8 {
    const handle = session orelse return null;
    const body = handle.consumeNotificationBody() orelse return null;
    ghostty_log.debug("core consumeNotificationBody session=0x{x} bytes={}", .{ @intFromPtr(handle), body.len });
    return body.ptr;
}

pub fn termux_ghostty_session_consume_title(session: ?*Session) ?[:0]u8 {
    const handle = session orelse return null;
    const title = handle.consumeTitle();
    if (title) |owned| {
        ghostty_log.debug("core consumeTitle session=0x{x} bytes={}", .{ @intFromPtr(handle), owned.len });
    }
    return title;
}

pub fn termux_ghostty_session_consume_clipboard_text(session: ?*Session) ?[:0]u8 {
    const handle = session orelse return null;
    const text = handle.consumeClipboard();
    if (text) |owned| {
        ghostty_log.debug("core consumeClipboard session=0x{x} bytes={}", .{ @intFromPtr(handle), owned.len });
    }
    return text;
}

pub fn termux_ghostty_session_consume_pwd(session: ?*Session) ?[:0]u8 {
    const handle = session orelse return null;
    const url = handle.consumePwd();
    if (url) |owned| {
        ghostty_log.debug("core consumePwd session=0x{x} bytes={}", .{ @intFromPtr(handle), owned.len });
    }
    return url;
}

fn selectionBehaviorCode(behavior: ghostty.SelectionGesture.Behavior) i32 {
    return switch (behavior) {
        .cell => 0,
        .word => 1,
        .line => 2,
        .output => 3,
    };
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

pub export fn termux_ghostty_session_selection_state(session: ?*const Session) u32 {
    const handle = session orelse return 0;
    return handle.selectionGestureState();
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

pub export fn termux_ghostty_session_selection_deep_press(session: ?*Session) i32 {
    const handle = session orelse return -1;
    return handle.selectionDeepPress();
}

pub export fn termux_ghostty_session_selection_clear(session: ?*Session) void {
    const handle = session orelse return;
    handle.selectionClear();
}

pub export fn termux_ghostty_session_selection_reset_gesture(session: ?*Session) void {
    const handle = session orelse return;
    handle.selectionResetGesture();
}

pub export fn termux_ghostty_session_selection_select_word(
    session: ?*Session,
    column: i32,
    external_row: i32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionSelectWord(column, external_row);
}

pub export fn termux_ghostty_session_selection_select_line(
    session: ?*Session,
    column: i32,
    external_row: i32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionSelectLine(column, external_row);
}

pub export fn termux_ghostty_session_selection_select_all(session: ?*Session) i32 {
    const handle = session orelse return -1;
    return handle.selectionSelectAll();
}

pub export fn termux_ghostty_session_selection_select_output(
    session: ?*Session,
    column: i32,
    external_row: i32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionSelectOutput(column, external_row);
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

pub export fn termux_ghostty_session_selection_adjust(
    session: ?*Session,
    adjustment: i32,
) i32 {
    const handle = session orelse return -1;
    return handle.selectionAdjust(adjustment);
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
    return handle.selectedText(start_column, start_row, end_column, end_row, trim);
}

pub fn termux_ghostty_session_get_word_at_location(
    session: ?*Session,
    column: i32,
    row: i32,
) ?[:0]u8 {
    const handle = session orelse return null;
    return handle.wordAtLocation(column, row);
}

pub fn termux_ghostty_session_get_transcript_text(
    session: ?*Session,
    join_lines: bool,
    trim: bool,
) ?[:0]u8 {
    const handle = session orelse return null;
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

fn snapshotCellWidth(cell: ghostty.Cell) u8 {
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

fn fillSnapshotPalette(out: *[termux_palette_len]u32, session: *const Session) void {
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

fn writeSnapshotPalette(writer: *BufferWriter, palette: []const u32) !void {
    for (palette) |color| {
        try writer.writeU32(color);
    }
}

fn writeSnapshotRenderMetadata(writer: *BufferWriter, metadata: SerializedRenderMetadata) !void {
    try writer.writeI32(metadata.cursor_col);
    try writer.writeI32(metadata.cursor_row);
    try writer.writeI32(metadata.cursor_style);
    try writer.writeU32(@intFromBool(metadata.cursor_visible));
    try writer.writeU32(@intFromBool(metadata.reverse_video));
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

test "kitty image deduplicates payload on scroll and re-serializes on full refresh" {
    const session = termux_ghostty_session_create(10, 10, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const img_payload =
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" ++
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" ++
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" ++
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    _ = appendTestBytes(
        session,
        "line1\r\nline2\r\n\x1b_Ga=T,f=24,s=8,v=8,c=1,r=1;" ++ img_payload ++ "\x1b\\\r\nline4\r\nline5\r\nline6\r\nline7\r\nline8\r\nline9\r\nline10\r\nline11\r\n",
    );

    var snapshot_buf: [16384]u8 = undefined;

    // 1. Initial snapshot (full rebuild)
    const size1 = termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len);
    try testing.expect(size1 > 0);
    try testing.expectEqual(@as(usize, 1), session.scratch_kitty_placements.items.len);
    const initial_row = session.scratch_kitty_placements.items[0].y;
    try testing.expectEqual(@as(usize, 1), session.scratch_kitty_payloads.items.len);

    // 2. Scroll viewport up by 1 row (-1)
    const new_top = termux_ghostty_session_set_viewport_top_row(session, -1);
    try testing.expectEqual(@as(i32, -1), new_top);

    // Subsequent partial viewport scroll frame
    const size2 = termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len);
    try testing.expect(size2 > 0);
    try testing.expectEqual(@as(usize, 1), session.scratch_kitty_placements.items.len);
    // Viewport row updated (shifted by +1)
    try testing.expectEqual(initial_row + 1, session.scratch_kitty_placements.items[0].y);
    // Pixel bytes omitted (deduplicated)
    try testing.expectEqual(@as(usize, 0), session.scratch_kitty_payloads.items.len);
    try testing.expect(size2 < size1);

    // 3. Request full snapshot refresh
    termux_ghostty_session_request_full_snapshot_refresh(session);

    // Full snapshot re-serializes pixel data
    const size3 = termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len);
    try testing.expect(size3 > 0);
    try testing.expectEqual(@as(usize, 1), session.scratch_kitty_placements.items.len);
    try testing.expectEqual(@as(usize, 1), session.scratch_kitty_payloads.items.len);
}

fn repeatComptime(comptime s: []const u8, comptime n: usize) *const [s.len * n]u8 {
    comptime {
        var buf: [s.len * n]u8 = undefined;
        for (0..n) |i| @memcpy(buf[i * s.len ..][0..s.len], s);
        const final = buf;
        return &final;
    }
}

fn findKittyPlacement(session: *Session, image_id: u32) ?SnapshotImagePlacement {
    for (session.scratch_kitty_placements.items) |p| {
        if (p.image_id == image_id) return p;
    }
    return null;
}

fn findKittyPayload(session: *Session, image_id: u32) ?SnapshotImagePayload {
    for (session.scratch_kitty_payloads.items) |p| {
        if (p.image_id == image_id) return p;
    }
    return null;
}

test "kitty two images: both serialized, then both deduped on scroll, then new image resends" {
    const session = termux_ghostty_session_create(10, 10, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const payload_a = comptime repeatComptime("A", 256);
    const payload_b = comptime repeatComptime("/w8P", 64);
    const payload_c = comptime repeatComptime("Q1ND", 64);
    _ = appendTestBytes(
        session,
        "l1\r\nl2\r\n\x1b_Ga=T,i=11,f=24,s=8,v=8,c=1,r=1;" ++ payload_a ++ "\x1b\\\r\nl4\r\n" ++
            "\x1b_Ga=T,i=12,f=24,s=8,v=8,c=1,r=1;" ++ payload_b ++ "\x1b\\\r\nl6\r\nl7\r\nl8\r\nl9\r\nl10\r\nl11\r\n",
    );

    var snapshot_buf: [32768]u8 = undefined;

    // 1. Full snapshot: both images serialized with payload records.
    try testing.expect(termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len) > 0);
    try testing.expectEqual(@as(usize, 2), session.scratch_kitty_placements.items.len);
    try testing.expect(findKittyPayload(session, 11) != null);
    try testing.expect(findKittyPayload(session, 12) != null);

    // 2. Scroll by -1: both still present, both deduped.
    try testing.expectEqual(@as(i32, -1), termux_ghostty_session_set_viewport_top_row(session, -1));
    try testing.expect(termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len) > 0);
    try testing.expectEqual(@as(usize, 2), session.scratch_kitty_placements.items.len);
    try testing.expectEqual(@as(usize, 0), session.scratch_kitty_payloads.items.len);

    // 3. Transmit a third image while A and B are still visible: only C is resent.
    _ = appendTestBytes(
        session,
        "\x1b_Ga=T,i=13,f=24,s=8,v=8,c=1,r=1;" ++ payload_c ++ "\x1b\\\r\n",
    );
    _ = termux_ghostty_session_set_viewport_top_row(session, -1);
    try testing.expect(termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len) > 0);
    try testing.expectEqual(@as(usize, 3), session.scratch_kitty_placements.items.len);
    try testing.expectEqual(@as(usize, 1), session.scratch_kitty_payloads.items.len);
    try testing.expect(findKittyPayload(session, 13) != null);
}

test "kitty two images: image re-entering viewport after being scrolled out is resent" {
    const session = termux_ghostty_session_create(10, 10, 100, 10, 20) orelse return error.OutOfMemory;
    defer termux_ghostty_session_destroy(session);

    const payload_a = comptime repeatComptime("A", 256);
    const payload_b = comptime repeatComptime("/w8P", 64);
    _ = appendTestBytes(
        session,
        "l1\r\nl2\r\nl3\r\n\x1b_Ga=T,i=11,f=24,s=8,v=8,c=1,r=1;" ++ payload_a ++ "\x1b\\\r\nl5\r\n" ++
            "\x1b_Ga=T,i=12,f=24,s=8,v=8,c=1,r=1;" ++ payload_b ++ "\x1b\\\r\n",
    );
    var i: usize = 0;
    while (i < 30) : (i += 1) _ = appendTestBytes(session, "x\r\n");

    var snapshot_buf: [32768]u8 = undefined;
    try testing.expect(termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len) > 0);
    try testing.expectEqual(@as(usize, 0), session.scratch_kitty_placements.items.len);

    // Scroll up one row at a time until only B is visible, then until A re-enters.
    var k: i32 = 0;
    var saw_b_only = false;
    var a_entered = false;
    while (k > -60) {
        k -= 1;
        _ = termux_ghostty_session_set_viewport_top_row(session, k);
        try testing.expect(termux_ghostty_session_fill_snapshot_current_viewport(session, snapshot_buf[0..].ptr, snapshot_buf.len) > 0);
        const a = findKittyPlacement(session, 11);
        const b = findKittyPlacement(session, 12);
        if (a == null and b != null) saw_b_only = true;
        if (a != null) {
            try testing.expect(saw_b_only);
            try testing.expect(findKittyPayload(session, 11) != null);
            a_entered = true;
            break;
        }
    }
    try testing.expect(saw_b_only);
    try testing.expect(a_entered);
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
