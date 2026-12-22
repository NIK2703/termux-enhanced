#ifndef TERMUX_GHOSTTY_H
#define TERMUX_GHOSTTY_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define TERMUX_GHOSTTY_APPEND_RESULT_SCREEN_CHANGED (1u << 0)
#define TERMUX_GHOSTTY_APPEND_RESULT_CURSOR_CHANGED (1u << 1)
#define TERMUX_GHOSTTY_APPEND_RESULT_TITLE_CHANGED (1u << 2)
#define TERMUX_GHOSTTY_APPEND_RESULT_BELL (1u << 3)
#define TERMUX_GHOSTTY_APPEND_RESULT_CLIPBOARD_COPY (1u << 4)
#define TERMUX_GHOSTTY_APPEND_RESULT_COLORS_CHANGED (1u << 5)
#define TERMUX_GHOSTTY_APPEND_RESULT_REPLY_BYTES_AVAILABLE (1u << 6)
#define TERMUX_GHOSTTY_APPEND_RESULT_DESKTOP_NOTIFICATION (1u << 7)
#define TERMUX_GHOSTTY_APPEND_RESULT_PROGRESS (1u << 8)
#define TERMUX_GHOSTTY_APPEND_RESULT_PROGRAM_STATUS (1u << 9)
#define TERMUX_GHOSTTY_APPEND_RESULT_PWD_CHANGED (1u << 10)
#define TERMUX_GHOSTTY_APPEND_RESULT_COMMAND_END (1u << 11)
#define TERMUX_GHOSTTY_APPEND_RESULT_PROMPT_ROWS_CHANGED (1u << 12)
#define TERMUX_GHOSTTY_APPEND_RESULT_COMMAND_START (1u << 13)

#define TERMUX_GHOSTTY_MODE_CURSOR_KEYS_APPLICATION (1u << 0)
#define TERMUX_GHOSTTY_MODE_KEYPAD_APPLICATION (1u << 1)
#define TERMUX_GHOSTTY_MODE_MOUSE_TRACKING (1u << 2)
#define TERMUX_GHOSTTY_MODE_BRACKETED_PASTE (1u << 3)
#define TERMUX_GHOSTTY_MODE_MOUSE_PROTOCOL_SGR (1u << 4)
#define TERMUX_GHOSTTY_MODE_ALTERNATE_BUFFER (1u << 5)
#define TERMUX_GHOSTTY_MODE_SYNCHRONIZED_OUTPUT (1u << 6)
#define TERMUX_GHOSTTY_MODE_CURSOR_AT_PROMPT (1u << 7)
#define TERMUX_GHOSTTY_MODE_PROMPT_CLICK (1u << 8)

#define TERMUX_GHOSTTY_PROGRESS_STATE_NONE 0
#define TERMUX_GHOSTTY_PROGRESS_STATE_SET 1
#define TERMUX_GHOSTTY_PROGRESS_STATE_ERROR 2
#define TERMUX_GHOSTTY_PROGRESS_STATE_INDETERMINATE 3
#define TERMUX_GHOSTTY_PROGRESS_STATE_PAUSE 4

#define TERMUX_GHOSTTY_NO_PROMPT_START_ROW INT32_MIN
#define TERMUX_GHOSTTY_NO_COMMAND_EXIT_CODE INT32_MIN

#define TERMUX_GHOSTTY_COMPRESSION_RESULT_UNSUPPORTED 0
#define TERMUX_GHOSTTY_COMPRESSION_RESULT_PENDING 1
#define TERMUX_GHOSTTY_COMPRESSION_RESULT_COMPLETE 2

typedef struct termux_ghostty_session termux_ghostty_session;

termux_ghostty_session* termux_ghostty_session_create(int32_t columns, int32_t rows, int32_t transcript_rows, int32_t cell_width_pixels, int32_t cell_height_pixels);
void termux_ghostty_session_destroy(termux_ghostty_session* session);
void termux_ghostty_session_reset(termux_ghostty_session* session);
char* termux_ghostty_session_program_status_snapshot(termux_ghostty_session* session);
void termux_ghostty_session_program_status_process_ended(termux_ghostty_session* session);
int32_t termux_ghostty_session_set_color_scheme(termux_ghostty_session* session, const int32_t* colors, size_t length);
int32_t termux_ghostty_session_resize(termux_ghostty_session* session, int32_t columns, int32_t rows, int32_t cell_width_pixels, int32_t cell_height_pixels);
int32_t termux_ghostty_session_queue_mouse_event(termux_ghostty_session* session, int32_t action, int32_t button, int32_t modifiers, float surface_x, float surface_y, int32_t screen_width_px, int32_t screen_height_px, int32_t cell_width_px, int32_t cell_height_px, int32_t padding_top_px, int32_t padding_right_px, int32_t padding_bottom_px, int32_t padding_left_px);
int32_t termux_ghostty_session_set_focus(termux_ghostty_session* session, bool focused);
uint32_t termux_ghostty_session_append(termux_ghostty_session* session, const uint8_t* data, size_t len);
uint64_t termux_ghostty_session_compression_activity(const termux_ghostty_session* session);
int32_t termux_ghostty_session_compress_scrollback(termux_ghostty_session* session);
uint8_t* termux_ghostty_session_capture_state_snapshot(termux_ghostty_session* session, size_t* out_len);
void termux_ghostty_session_free_state_snapshot(uint8_t* data, size_t len);
int32_t termux_ghostty_session_restore_state_snapshot(termux_ghostty_session* session, const uint8_t* data, size_t len);
size_t termux_ghostty_session_drain_pending_output(termux_ghostty_session* session, uint8_t* buffer, size_t capacity);
int32_t termux_ghostty_session_set_viewport_top_row(termux_ghostty_session* session, int32_t top_row);
int32_t termux_ghostty_session_get_viewport_top_row(const termux_ghostty_session* session);
void termux_ghostty_session_request_full_snapshot_refresh(termux_ghostty_session* session);
int32_t termux_ghostty_session_get_prompt_start_row(const termux_ghostty_session* session);
size_t termux_ghostty_session_fill_prompt_rows(termux_ghostty_session* session, int32_t* out, size_t capacity);
uint64_t termux_ghostty_session_prompt_rows_generation(const termux_ghostty_session* session);
int32_t termux_ghostty_session_try_prompt_click(termux_ghostty_session* session, int32_t column, int32_t external_row);
int32_t termux_ghostty_session_scroll_to_prompt(termux_ghostty_session* session, int32_t delta);
int32_t termux_ghostty_session_last_command_exit_code(const termux_ghostty_session* session);
uint64_t termux_ghostty_session_last_command_generation(const termux_ghostty_session* session);
bool termux_ghostty_session_is_command_running(const termux_ghostty_session* session);
uint64_t termux_ghostty_session_command_start_generation(const termux_ghostty_session* session);
int64_t termux_ghostty_session_command_start_time_millis(const termux_ghostty_session* session);
bool termux_ghostty_session_last_command_had_start(const termux_ghostty_session* session);
int32_t termux_ghostty_session_fill_snapshot_current_viewport(termux_ghostty_session* session, uint8_t* buffer, size_t capacity);
int32_t termux_ghostty_session_fill_viewport_links(termux_ghostty_session* session, uint8_t* buffer, size_t capacity);
int32_t termux_ghostty_session_fill_snapshot(termux_ghostty_session* session, int32_t top_row, uint8_t* buffer, size_t capacity);
int32_t termux_ghostty_session_get_columns(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_rows(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_active_rows(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_active_transcript_rows(const termux_ghostty_session* session);
uint32_t termux_ghostty_session_get_mode_bits(const termux_ghostty_session* session);
void termux_ghostty_session_clear_synchronized_output(termux_ghostty_session* session);
bool termux_ghostty_session_take_synchronized_output_set(termux_ghostty_session* session);
int32_t termux_ghostty_session_get_cursor_row(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_cursor_col(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_cursor_style(const termux_ghostty_session* session);
bool termux_ghostty_session_is_cursor_visible(const termux_ghostty_session* session);
bool termux_ghostty_session_is_reverse_video(const termux_ghostty_session* session);
bool termux_ghostty_session_is_alternate_buffer_active(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_progress_state(const termux_ghostty_session* session);
int32_t termux_ghostty_session_get_progress_value(const termux_ghostty_session* session);
uint64_t termux_ghostty_session_get_progress_generation(const termux_ghostty_session* session);
void termux_ghostty_session_clear_progress(termux_ghostty_session* session);
char* termux_ghostty_session_consume_notification_title(termux_ghostty_session* session);
char* termux_ghostty_session_consume_notification_body(termux_ghostty_session* session);

uint64_t termux_ghostty_session_selection_revision(const termux_ghostty_session* session);
uint32_t termux_ghostty_session_selection_state(const termux_ghostty_session* session);
int32_t termux_ghostty_session_selection_press(termux_ghostty_session* session, int32_t column, int32_t external_row, double xpos, double ypos, bool has_time, uint64_t time_nanos, double max_distance, uint64_t repeat_interval, int32_t behavior0, int32_t behavior1, int32_t behavior2);
int32_t termux_ghostty_session_selection_drag(termux_ghostty_session* session, int32_t column, int32_t external_row, double xpos, double ypos, bool rectangle, uint32_t columns, uint32_t cell_width, uint32_t padding_left, uint32_t screen_height);
int32_t termux_ghostty_session_selection_autoscroll_tick(termux_ghostty_session* session, uint32_t viewport_x, uint32_t viewport_y, double xpos, double ypos, bool rectangle, uint32_t columns, uint32_t cell_width, uint32_t padding_left, uint32_t screen_height);
void termux_ghostty_session_selection_release(termux_ghostty_session* session, bool has_pin, int32_t column, int32_t external_row);
int32_t termux_ghostty_session_selection_deep_press(termux_ghostty_session* session);
void termux_ghostty_session_selection_clear(termux_ghostty_session* session);
void termux_ghostty_session_selection_reset_gesture(termux_ghostty_session* session);
int32_t termux_ghostty_session_selection_select_word(termux_ghostty_session* session, int32_t column, int32_t external_row);
int32_t termux_ghostty_session_selection_select_line(termux_ghostty_session* session, int32_t column, int32_t external_row);
int32_t termux_ghostty_session_selection_select_all(termux_ghostty_session* session);
int32_t termux_ghostty_session_selection_select_output(termux_ghostty_session* session, int32_t column, int32_t external_row);
int32_t termux_ghostty_session_selection_set_endpoint(termux_ghostty_session* session, int32_t which, int32_t column, int32_t external_row, int32_t edge);
int32_t termux_ghostty_session_selection_adjust(termux_ghostty_session* session, int32_t adjustment);

#ifdef __cplusplus
}
#endif

#endif
