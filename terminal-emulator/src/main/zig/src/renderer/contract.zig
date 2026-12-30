//! Stable Termux-owned contract for the optional native Ghostty renderer.
//!
//! This file must not import Ghostty renderer internals. The future backend in
//! the fork (`termux/`) implements the calls described here; the main project
//! only reads availability/geometry/cursor data and never depends on upstream
//! `renderer.State`, `Options`, or `font` types.

/// Version of the adapter contract. Bump when field meaning or vtable layout
/// changes; the fork and main project are updated together.
pub const abi_version: u32 = 1;

pub const Availability = struct {
    /// True only when a production native backend is actually linked and ready.
    available: bool,
    /// Kept for diagnostic compatibility; the scene backend is always linked.
    requested: bool,
    /// Short diagnostic reason; safe to log, never used as a UI switch.
    reason: []const u8,
};

pub const Geometry = struct {
    generation: u64,
    columns: u32,
    rows: u32,
    text_size_px: u32,
    density: f32,
    natural_cell_width_px: f32,
    natural_row_height_px: u32,
    ascent_px: i32,
    line_spacing_and_ascent_px: i32,
    view_width_px: u32,
    view_height_px: u32,
    visual_cell_width_px: f32,
    visual_row_height_px: f32,
    grid_origin_x_px: f32,
    grid_origin_y_px: f32,
    scale_x: f32,
    scale_y: f32,
    baseline_offset_px: f32,
    stretched: bool,
};

pub const Cursor = struct {
    visible: bool,
    column: u32,
    row: u32,
    style: u32,
    blink_visible: bool,
};

/// One font face published by Java. `path` is owned by the producer and is
/// copied by the bridge before being used or stored.
pub const FontDesc = struct {
    path: []const u8,
    face_index: u32,
    style: FontStyle,
    fallback: bool,
    order: u32,
    weight: u16,
    italic: bool,
    source: FontSource,
};

pub const FontStyle = enum(u8) {
    regular = 0,
    bold = 1,
    italic = 2,
    bold_italic = 3,
};

pub const FontSource = enum(u8) {
    user = 0,
    system = 1,
};

/// View-level renderer configuration. Logical colours belong to the published
/// frame, not here.
pub const RendererConfig = struct {
    config_generation: u64,
    background_alpha: u8,
};

/// Minimal lifecycle/update surface for a backend implementation. Frame
/// publication itself uses the typed `PublishedFrame`/`FramePort` contract in
/// the fork, not this vtable.
pub const VTable = struct {
    create: *const fn (context: ?*anyopaque, geometry: *const Geometry) ?*anyopaque,
    set_geometry: *const fn (handle: ?*anyopaque, geometry: *const Geometry) void,
    request_frame: *const fn (handle: ?*anyopaque) void,
    destroy: *const fn (handle: ?*anyopaque) void,
};

/// The native Ghostty -> CanvasScene -> Android Canvas layer is the only
/// renderer. Canvas remains the final output; integration must preserve the
/// responsiveness contract (§3.9 of the plan).
pub fn availability() Availability {
    return .{
        .available = true,
        .requested = true,
        .reason = "canvas scene layer linked",
    };
}
