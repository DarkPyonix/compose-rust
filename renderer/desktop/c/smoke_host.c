/*
 * Stand-in for the Rust Host: links the renderer library and runs it, the way
 * `compose_rust::launch` does with LoopMode::Renderer.
 *
 * It also implements the `compose_rust_host_*` half of the boundary, because the renderer
 * resolves those symbols from the executable it is loaded into and calls `host_init` as soon
 * as the window composes. The batch it returns is hand-encoded with the same fixed-layout
 * records the Rust Host emits, so the smoke test exercises the real decode path.
 *
 * With DXC_RESIZE_MARKER set (and neither empty nor 0) it draws hand-check's marker scene
 * instead, record for record, and keeps the window open until it is closed. That is how the
 * Windows resize probe drags the GraalVM renderer: compose-rust links only the static
 * Kotlin/Native kit on Windows, so hand-check cannot link the GraalVM image, and this host can.
 */
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#define HOST_EXPORT __declspec(dllexport)
#else
#include <time.h>
#define HOST_EXPORT
#endif
#ifdef __APPLE__
#include <TargetConditionals.h>
#endif

int32_t compose_rust_renderer_run(void);
void compose_rust_renderer_request_frame(void);

/* One answer to a measure request, as the renderer writes it. */
typedef struct {
    float width, height, first_baseline, last_baseline, last_line_width;
    uint32_t line_count, flags, status;
} MeasureResult;

int32_t compose_rust_renderer_measure(
    const uint8_t *requests, uint32_t len, uint32_t count, MeasureResult *results
);

/* Only the desktop renderers draw without a window. This file is the iOS smoke host too. */
#if !(defined(__APPLE__) && TARGET_OS_IPHONE)
#define DRAWS_OFFSCREEN 1
int32_t compose_rust_renderer_draw_offscreen(
    const uint8_t *batch, uint32_t batch_len, int32_t width_px, int32_t height_px, float scale,
    int64_t at_ms, uint8_t *rgba, uint32_t rgba_len
);
#endif

typedef struct {
    const uint8_t *ptr;
    uint32_t len;
    int64_t result;
} MutationBatch;

enum { STATUS_OK = 0, STATUS_PROTOCOL_ERROR = -1 };

/* Mutation tags (schema.rs). */
enum {
    TAG_ENVELOPE = 0, TAG_CREATE = 1, TAG_SET_PROP = 2, TAG_SET_MODIFIER = 3, TAG_INSERT = 4,
    TAG_SET_WINDOW = 13
};
/* WidgetKind tags. */
enum {
    WIDGET_COLUMN = 1, WIDGET_ROW = 2, WIDGET_BOX = 3, WIDGET_TEXT = 4, WIDGET_TEXT_FIELD = 5,
    WIDGET_BUTTON = 6, WIDGET_NAVIGATION = 30, WIDGET_NAVIGATION_ITEM = 31
};
/* PropertyKind tags. */
enum {
    PROP_TEXT = 1, PROP_ON_CLICK = 5, PROP_TYPE_ROLE = 13, PROP_FONT_SIZE = 14,
    PROP_ARRANGEMENT = 22, PROP_SELECTED_INDEX = 42, PROP_ICON = 60, PROP_FONT = 100
};
/* PropertyValue tags. */
enum { VALUE_TEXT = 1, VALUE_INTEGER = 3, VALUE_FLOAT = 4, VALUE_BYTES = 5 };

#define CLICK_HANDLER 7
#define LABEL_NODE 2

/* Destinations. `IconRole` is sent one higher than its tag so that zero means "not sent". */
#define NAVIGATION_NODE 10
#define HOME_NODE 11
#define SETTINGS_NODE 12
#define HOME_HANDLER 8
#define SETTINGS_HANDLER 9
#define ICON_SETTINGS 7
#define ICON_HOME 9
#define HOME_LABEL "Home"
#define SETTINGS_LABEL "Settings"

/* The default runs write into 1024 bytes, which their recorded byte counts come from. The
   marker scene is about 32 KB and has a buffer of its own, so a run that does not ask for it
   never touches that one. */
static uint8_t small_batch[1024];
static uint8_t marker_batch[65536];
static uint8_t *batch_bytes = small_batch;
static uint32_t batch_capacity = sizeof small_batch;
static uint32_t batch_length;
static uint32_t records_length;
static uint32_t record_count;

static void put_u16(uint32_t offset, uint16_t value) {
    memcpy(batch_bytes + offset, &value, sizeof value);
}

static void put_u32(uint32_t offset, uint32_t value) {
    memcpy(batch_bytes + offset, &value, sizeof value);
}

static void put_u64(uint32_t offset, uint64_t value) {
    memcpy(batch_bytes + offset, &value, sizeof value);
}

/* Stops the run when a batch would not fit its buffer, rather than writing past it. */
static void need(uint32_t end) {
    if (end > batch_capacity) {
        fprintf(stderr, "smoke host: a batch of %u bytes does not fit its %u byte buffer\n", end,
                batch_capacity);
        exit(1);
    }
}

static void begin_batch(void) {
    memset(batch_bytes, 0, batch_capacity);
    records_length = 12;
    record_count = 0;
}

static uint32_t begin_record(uint16_t tag, uint16_t length) {
    need(records_length + length);
    uint32_t offset = records_length;
    put_u16(offset, tag);
    put_u16(offset + 2, length);
    records_length += length;
    record_count += 1;
    return offset;
}

/* Strings live after the records in the same buffer, addressed by (offset, length) pairs.
   Keeping them in the batch is what lets the renderer read them in place. */
static void put_string(uint32_t reference_offset, const char *text) {
    uint32_t length = (uint32_t)strlen(text);
    need(batch_length + length);
    memcpy(batch_bytes + batch_length, text, length);
    put_u32(reference_offset, batch_length);
    put_u32(reference_offset + 4, length);
    batch_length += length;
}

static void create(uint32_t node_id, uint16_t widget) {
    uint32_t offset = begin_record(TAG_CREATE, 12);
    put_u32(offset + 4, node_id);
    put_u16(offset + 8, widget);
}

static void set_text_prop(uint32_t node_id, const char *text) {
    uint32_t offset = begin_record(TAG_SET_PROP, 24);
    put_u32(offset + 4, node_id);
    put_u16(offset + 8, PROP_TEXT);
    put_u16(offset + 10, VALUE_TEXT);
    /* Deferred until the record area is closed; recorded here, filled in end_batch. */
    put_u32(offset + 12, 0);
    put_u32(offset + 16, (uint32_t)strlen(text));
}

static void set_handler(uint32_t node_id, uint16_t property, uint64_t handler_id) {
    uint32_t offset = begin_record(TAG_SET_PROP, 24);
    put_u32(offset + 4, node_id);
    put_u16(offset + 8, property);
    put_u16(offset + 10, VALUE_INTEGER);
    put_u64(offset + 12, handler_id);
}

static void insert(uint32_t parent_id, uint32_t node_id, uint32_t index) {
    uint32_t offset = begin_record(TAG_INSERT, 16);
    put_u32(offset + 4, parent_id);
    put_u32(offset + 8, node_id);
    put_u32(offset + 12, index);
}

static void end_batch(void) {
    put_u16(0, TAG_ENVELOPE);
    put_u16(2, 12);
    put_u32(4, records_length);
    put_u32(8, record_count);
}

/*
 * Rebuilds the whole batch so that the text records point at string bytes placed after the
 * record area. Records are laid out first, then the strings are appended in order.
 */
#define IME_FIELD_TEXT "type Korean here"

/*
 * COMPOSE_RUST_SMOKE_NAVIGATION=1 wraps the screen in a navigation with two destinations.
 *
 * Off by default for the same reason the text field is: the byte counts recorded for the
 * default batch have to stay what they were. It is on for the run that photographs the
 * chrome, because a navigation is the only declaration that reaches the system's tab bar,
 * and the default tree has none.
 */
static int want_navigation(void) {
    const char *flag = getenv("COMPOSE_RUST_SMOKE_NAVIGATION");
    return flag != NULL && flag[0] == '1' && flag[1] == '\0';
}

/*
 * COMPOSE_RUST_SMOKE_ANIMATE=1 changes the label on every frame and asks for the next one from
 * inside each, an animation that never ends, for the check that counts the renderer's Host
 * frames against its display clock. Off by default, so the default run stays still.
 */
static int want_animation(void) {
    const char *flag = getenv("COMPOSE_RUST_SMOKE_ANIMATE");
    return flag != NULL && flag[0] == '1' && flag[1] == '\0';
}

/* COMPOSE_RUST_SMOKE_IME=1 adds the text field on any platform. */
static int want_text_field(void) {
#ifdef __linux__
    return 1;
#else
    const char *flag = getenv("COMPOSE_RUST_SMOKE_IME");
    return flag != NULL && flag[0] == '1' && flag[1] == '\0';
#endif
}

static void build_tree(const char *label) {
    begin_batch();
    create(1, WIDGET_COLUMN);
    create(LABEL_NODE, WIDGET_TEXT);
    uint32_t label_prop = records_length;
    set_text_prop(LABEL_NODE, label);
    insert(1, LABEL_NODE, 0);
    create(3, WIDGET_BUTTON);
    uint32_t button_prop = records_length;
    set_text_prop(3, "click me");
    set_handler(3, PROP_ON_CLICK, CLICK_HANDLER);
    insert(1, 3, 1);
    /* An editable control, for the manual IME checklist (typing Korean and watching the
       composition). It is off by default so the byte counts recorded for this batch stay
       stable, and because CI has nobody to type. Linux turns it on unconditionally: a real desktop run there is the only
       way to exercise XIM through ibus or fcitx. */
    uint32_t field_prop = 0;
    if (want_text_field()) {
        create(4, WIDGET_TEXT_FIELD);
        field_prop = records_length;
        set_text_prop(4, IME_FIELD_TEXT);
        insert(1, 4, 2);
    }
    uint32_t home_prop = 0;
    uint32_t settings_prop = 0;
    if (want_navigation()) {
        create(NAVIGATION_NODE, WIDGET_NAVIGATION);
        set_handler(NAVIGATION_NODE, PROP_SELECTED_INDEX, 0);
        create(HOME_NODE, WIDGET_NAVIGATION_ITEM);
        home_prop = records_length;
        set_text_prop(HOME_NODE, HOME_LABEL);
        set_handler(HOME_NODE, PROP_ICON, ICON_HOME);
        set_handler(HOME_NODE, PROP_ON_CLICK, HOME_HANDLER);
        insert(NAVIGATION_NODE, HOME_NODE, 0);
        create(SETTINGS_NODE, WIDGET_NAVIGATION_ITEM);
        settings_prop = records_length;
        set_text_prop(SETTINGS_NODE, SETTINGS_LABEL);
        set_handler(SETTINGS_NODE, PROP_ICON, ICON_SETTINGS);
        set_handler(SETTINGS_NODE, PROP_ON_CLICK, SETTINGS_HANDLER);
        insert(NAVIGATION_NODE, SETTINGS_NODE, 1);
        /* The column built above becomes the screen the selection leads to. */
        insert(NAVIGATION_NODE, 1, 2);
    }
    end_batch();
    batch_length = records_length;
    put_string(label_prop + 12, label);
    put_string(button_prop + 12, "click me");
    if (field_prop != 0) {
        put_string(field_prop + 12, IME_FIELD_TEXT);
    }
    if (home_prop != 0) {
        put_string(home_prop + 12, HOME_LABEL);
        put_string(settings_prop + 12, SETTINGS_LABEL);
    }
}

/*
 * The marker scene, which the Windows resize probe reads from a screen capture: hand-check's
 * (compose-rust/tests/fixtures/hand-check/src/main.rs, rebuild_marker_scene), the same window
 * and the same records in the same order, so the probe judges this host's frames exactly as it
 * judges hand-check's. A light field with a 2 dp green column down its left and right edges and
 * a 2 dp green row along its bottom edge, and between the columns a ruler, a dark 2 dp line
 * every 24 dp from the left edge. scripts/tests/smoke-host-marker-scene.test.sh holds every
 * number here to hand-check's and every tag to the Rust Host's.
 *
 * The Rust Host also sends its theme and its default window before an application's records.
 * This host sends neither: the scene names its colours outright, so no theme reaches it, and
 * hand-check's own window record replaces the default one.
 */
#define MARKER_WINDOW_TITLE "compose-rust hand check"
#define MARKER_WINDOW_WIDTH 480
#define MARKER_WINDOW_HEIGHT 700
#define MARKER_WINDOW_MIN_WIDTH 320
#define MARKER_WINDOW_MIN_HEIGHT 320
#define WINDOW_RESIZABLE 1
#define CHROME_MODERN 1
#define TITLE_BAR_NORMAL 1

#define MARKER_ROOT 1000
#define MARKER_BODY 1001
#define MARKER_LEFT 1002
#define MARKER_RULER 1003
#define MARKER_RIGHT 1004
#define MARKER_BOTTOM 1005
#define MARKER_EDGES 1006
#define RULER_LEAD 1007
#define RULER_MARK0 2000

#define MARKER_GREEN 0x00ff00
#define FIELD_LIGHT 0xe0e0e0
#define RULER_DARK 0x404040
#define MARKER_DP 2.0f
#define RULER_PERIOD_DP 24.0f
#define RULER_PERIODS 160

/* Modifier tags, as compose-rust's encoder writes them; none of these has extra words. */
#define MODIFIER_FILL_MAX_WIDTH 2
#define MODIFIER_FILL_MAX_HEIGHT 3
#define MODIFIER_WIDTH 4
#define MODIFIER_HEIGHT 5
#define MODIFIER_BACKGROUND 7
#define MODIFIER_WEIGHT 11
#define ARRANGEMENT_SPACE_BETWEEN 4
/* A paint's kind sits in the high word: 2 is a literal colour, 0xAARRGGBB in the low word. */
#define PAINT_LITERAL ((uint64_t)2 << 32)
#define OPAQUE(rgb) (0xff000000u | ((rgb) & 0x00ffffffu))

typedef struct {
    uint16_t tag;
    uint64_t word;
} MarkerModifier;

static uint64_t float_word(float value) {
    uint32_t bits;
    memcpy(&bits, &value, sizeof bits);
    return bits;
}

static MarkerModifier fill_max_width(void) { MarkerModifier m = {MODIFIER_FILL_MAX_WIDTH, 0}; return m; }
static MarkerModifier fill_max_height(void) { MarkerModifier m = {MODIFIER_FILL_MAX_HEIGHT, 0}; return m; }
static MarkerModifier width_dp(float dp) { MarkerModifier m = {MODIFIER_WIDTH, float_word(dp)}; return m; }
static MarkerModifier height_dp(float dp) { MarkerModifier m = {MODIFIER_HEIGHT, float_word(dp)}; return m; }
static MarkerModifier weight(float value) { MarkerModifier m = {MODIFIER_WEIGHT, float_word(value)}; return m; }
static MarkerModifier background(uint32_t rgb) {
    MarkerModifier m = {MODIFIER_BACKGROUND, PAINT_LITERAL | OPAQUE(rgb)};
    return m;
}

/* A SetModifier record: the node, the modifier's place in its chain, its tag and two words. */
static void set_modifier(uint32_t node_id, uint16_t index, MarkerModifier modifier) {
    uint32_t offset = begin_record(TAG_SET_MODIFIER, 28);
    put_u32(offset + 4, node_id);
    put_u16(offset + 8, index);
    put_u16(offset + 10, modifier.tag);
    put_u64(offset + 12, modifier.word);
}

static void marker_node(uint32_t node_id, uint16_t widget, const MarkerModifier *modifiers, uint16_t count) {
    create(node_id, widget);
    for (uint16_t index = 0; index < count; index++) {
        set_modifier(node_id, index, modifiers[index]);
    }
}

/* A SetWindow record. The title is a string reference, filled in once the records are closed;
   answers where that reference is. */
static uint32_t set_window(void) {
    uint32_t offset = begin_record(TAG_SET_WINDOW, 32);
    put_u16(offset + 4, CHROME_MODERN);
    put_u16(offset + 6, TITLE_BAR_NORMAL);
    put_u16(offset + 8, MARKER_WINDOW_WIDTH);
    put_u16(offset + 10, MARKER_WINDOW_HEIGHT);
    put_u16(offset + 12, MARKER_WINDOW_MIN_WIDTH);
    put_u16(offset + 14, MARKER_WINDOW_MIN_HEIGHT);
    /* Bit 0 is resizable; no size reports, one window, exit when it closes. */
    put_u16(offset + 16, WINDOW_RESIZABLE);
    /* No zoom level. */
    put_u16(offset + 18, 0);
    /* No icon. */
    put_u32(offset + 28, 0);
    return offset + 20;
}

/* Whether DXC_RESIZE_MARKER asks for the marker scene: set, and neither empty nor 0. */
static int want_marker_scene(void) {
    const char *flag = getenv("DXC_RESIZE_MARKER");
    return flag != NULL && flag[0] != '\0' && strcmp(flag, "0") != 0;
}

static void build_marker_scene(void) {
    batch_bytes = marker_batch;
    batch_capacity = sizeof marker_batch;
    begin_batch();
    uint32_t title = set_window();
    {
        MarkerModifier m[] = {fill_max_width(), fill_max_height(), background(FIELD_LIGHT)};
        marker_node(MARKER_ROOT, WIDGET_COLUMN, m, 3);
    }
    {
        MarkerModifier m[] = {weight(1.0f), fill_max_width()};
        marker_node(MARKER_BODY, WIDGET_BOX, m, 2);
    }
    {
        MarkerModifier m[] = {fill_max_width(), fill_max_height()};
        marker_node(MARKER_RULER, WIDGET_ROW, m, 2);
        marker_node(MARKER_EDGES, WIDGET_ROW, m, 2);
    }
    set_handler(MARKER_EDGES, PROP_ARRANGEMENT, ARRANGEMENT_SPACE_BETWEEN);
    {
        MarkerModifier m[] = {width_dp(MARKER_DP), fill_max_height(), background(MARKER_GREEN)};
        marker_node(MARKER_LEFT, WIDGET_BOX, m, 3);
        marker_node(MARKER_RIGHT, WIDGET_BOX, m, 3);
    }
    {
        MarkerModifier m[] = {fill_max_width(), height_dp(MARKER_DP), background(MARKER_GREEN)};
        marker_node(MARKER_BOTTOM, WIDGET_BOX, m, 3);
    }
    /* The ruler starts under the left marker with a light 2 dp lead, then each period is a
       light 22 dp gap and a dark 2 dp line, so the first line starts 24 dp from the window's
       left edge and the lines repeat every 24 dp. */
    {
        MarkerModifier m[] = {width_dp(MARKER_DP), fill_max_height()};
        marker_node(RULER_LEAD, WIDGET_BOX, m, 2);
    }
    for (uint32_t period = 0; period < RULER_PERIODS; period++) {
        uint32_t gap = RULER_MARK0 + period * 2;
        MarkerModifier gap_modifiers[] = {width_dp(RULER_PERIOD_DP - MARKER_DP), fill_max_height()};
        MarkerModifier line_modifiers[] = {width_dp(MARKER_DP), fill_max_height(), background(RULER_DARK)};
        marker_node(gap, WIDGET_BOX, gap_modifiers, 2);
        marker_node(gap + 1, WIDGET_BOX, line_modifiers, 3);
    }
    insert(MARKER_RULER, RULER_LEAD, 0);
    for (uint32_t period = 0; period < RULER_PERIODS; period++) {
        insert(MARKER_RULER, RULER_MARK0 + period * 2, 1 + period * 2);
        insert(MARKER_RULER, RULER_MARK0 + period * 2 + 1, 2 + period * 2);
    }
    insert(MARKER_EDGES, MARKER_LEFT, 0);
    insert(MARKER_EDGES, MARKER_RIGHT, 1);
    /* Later children of a box are drawn over earlier ones: the markers over the ruler. */
    insert(MARKER_BODY, MARKER_RULER, 0);
    insert(MARKER_BODY, MARKER_EDGES, 1);
    insert(MARKER_ROOT, MARKER_BODY, 0);
    insert(MARKER_ROOT, MARKER_BOTTOM, 1);
    end_batch();
    batch_length = records_length;
    put_string(title, MARKER_WINDOW_TITLE);
}

static int marker_scene;

static void build_label_update(const char *label) {
    begin_batch();
    uint32_t label_prop = records_length;
    set_text_prop(LABEL_NODE, label);
    end_batch();
    batch_length = records_length;
    put_string(label_prop + 12, label);
}

/*
 * The measure round trip, from inside frames after the tree is applied.
 *
 * The first frame adds a Text with no role, set in a generic sans serif at 16, the way a
 * page laid out by CSS writes one. The next measures four things in one call: the label's
 * string as text and the label node itself, then the new text the same two ways. Each
 * pair has to be the same numbers, bit for bit: text is measured with the font, the
 * density and the type scale it is drawn with, and the node is measured by the
 * renderer's own layout.
 */
/* The length of one measure request record, MEASURE_RECORD_LEN in compose-rust/src/measure.rs.
 * The records here are zeroed first, so a field added at the end (the font features at 72, the
 * runs' font feature table at 80, the runs' sizes and letter spacing at 88, the line height
 * multiple at 96) reads as absent: its length, count or multiple is zero.
 * scripts/tests/smoke-host-measure-record.test.sh holds the two lengths equal. */
#define MEASURE_RECORD 100
#define MEASURE_WIDTH 1000.0f
#define HTML_NODE 6
#define HTML_TEXT "Measured as CSS text"
/* The label as it stands now: every event the host hears changes it, and the renderer
   reports a few of its own at start, so it is not the string the tree began with. */
static char measured_label[64] = "smoke host: 0 clicks";
static int frames_served;

/* A font list blob: one candidate, the generic sans serif. */
static const uint8_t html_font[16] = {1, 0, 0, 0, 3, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0};

static void put_u32_at(uint8_t *bytes, uint32_t offset, uint32_t value) {
    memcpy(bytes + offset, &value, sizeof value);
}

static void put_f32_at(uint8_t *bytes, uint32_t offset, float value) {
    memcpy(bytes + offset, &value, sizeof value);
}

static void set_float(uint32_t node_id, uint16_t property, float value) {
    uint32_t bits;
    memcpy(&bits, &value, sizeof bits);
    set_handler(node_id, property, bits);
    /* set_handler wrote an integer; the same record with the float tag. */
    put_u16(records_length - 24 + 10, VALUE_FLOAT);
}

/* The batch that adds the text with no role. */
static void build_html_text(void) {
    begin_batch();
    create(HTML_NODE, WIDGET_TEXT);
    uint32_t text_prop = records_length;
    set_text_prop(HTML_NODE, HTML_TEXT);
    set_handler(HTML_NODE, PROP_TYPE_ROLE, 0);
    set_float(HTML_NODE, PROP_FONT_SIZE, 16.0f);
    uint32_t font_prop = begin_record(TAG_SET_PROP, 24);
    put_u32(font_prop + 4, HTML_NODE);
    put_u16(font_prop + 8, PROP_FONT);
    put_u16(font_prop + 10, VALUE_BYTES);
    insert(1, HTML_NODE, want_text_field() ? 3 : 2);
    end_batch();
    batch_length = records_length;
    put_string(text_prop + 12, HTML_TEXT);
    memcpy(batch_bytes + batch_length, html_font, sizeof html_font);
    put_u32(font_prop + 12, batch_length);
    put_u32(font_prop + 16, sizeof html_font);
    batch_length += sizeof html_font;
}

/* A MeasureText record for `text` at `text_at`, with the given role and size. */
static void text_request(
    uint8_t *record, uint32_t text_at, uint32_t text_length, uint8_t role, float size,
    uint32_t font_at, uint32_t font_count, uint32_t empty_at
) {
    record[0] = 1;
    record[2] = role;
    put_u32_at(record, 4, text_at);
    put_u32_at(record, 8, text_length);
    put_u32_at(record, 12, empty_at);
    put_u32_at(record, 20, empty_at);
    put_u32_at(record, 28, font_at);
    put_u32_at(record, 32, font_count);
    put_f32_at(record, 36, size);
    put_f32_at(record, 44, NAN);
    put_f32_at(record, 48, NAN);
    record[43] = 1;
    record[56] = 8;
    put_u32_at(record, 60, 3);
    put_f32_at(record, 64, MEASURE_WIDTH);
}

/* A MeasureNode record: any width up to MEASURE_WIDTH, any height. */
static void node_request(uint8_t *record, uint32_t node_id) {
    record[0] = 2;
    put_u32_at(record, 4, node_id);
    put_f32_at(record, 8, 0.0f);
    put_f32_at(record, 12, MEASURE_WIDTH);
    put_f32_at(record, 16, 0.0f);
    put_f32_at(record, 20, INFINITY);
}

static int same(const MeasureResult *text, const MeasureResult *node) {
    return text->status == 0 && node->status == 0 && text->width > 0 && text->height > 0 &&
           memcmp(&text->width, &node->width, sizeof(float)) == 0 &&
           memcmp(&text->height, &node->height, sizeof(float)) == 0;
}

static void measure_round_trip(void) {
    enum { COUNT = 4 };
    uint8_t requests[COUNT * MEASURE_RECORD + sizeof measured_label + sizeof HTML_TEXT + 12];
    memset(requests, 0, sizeof requests);
    uint32_t at = COUNT * MEASURE_RECORD;
    uint32_t label_at = at, label_length = (uint32_t)strlen(measured_label);
    memcpy(requests + label_at, measured_label, label_length);
    at += label_length;
    uint32_t html_at = at, html_length = (uint32_t)strlen(HTML_TEXT);
    memcpy(requests + html_at, HTML_TEXT, html_length);
    at += html_length;
    /* The font list as a measure request carries it: the records alone, no count. */
    uint32_t font_at = at;
    memcpy(requests + font_at, html_font + 4, 12);
    at += 12;
    /* Body is tag 5; a role of 0 is text with no role. */
    text_request(requests, label_at, label_length, 5, 0.0f, at, 0, at);
    node_request(requests + MEASURE_RECORD, LABEL_NODE);
    text_request(requests + 2 * MEASURE_RECORD, html_at, html_length, 0, 16.0f, font_at, 1, at);
    node_request(requests + 3 * MEASURE_RECORD, HTML_NODE);

    MeasureResult results[COUNT];
    memset(results, 0, sizeof results);
    int32_t status = compose_rust_renderer_measure(requests, at, COUNT, results);
    for (int index = 0; index < COUNT; index++) {
        printf("compose_rust_renderer_measure: status %d, record %d: %u %.3fx%.3f\n", status,
               index, results[index].status, results[index].width, results[index].height);
    }
    int agree = status == 0 && same(&results[0], &results[1]) && same(&results[2], &results[3]);
    printf("compose_rust_renderer_measure: %s\n", agree ? "agree" : "disagree");
    fflush(stdout);
}

/* A monotonic clock in nanoseconds, for timing the sidebar below. */
static uint64_t now_ns(void) {
#ifdef _WIN32
    LARGE_INTEGER counter, frequency;
    QueryPerformanceCounter(&counter);
    QueryPerformanceFrequency(&frequency);
    return (uint64_t)((double)counter.QuadPart * 1e9 / (double)frequency.QuadPart);
#else
    struct timespec time;
    clock_gettime(CLOCK_MONOTONIC, &time);
    return (uint64_t)time.tv_sec * 1000000000ull + (uint64_t)time.tv_nsec;
#endif
}

/*
 * One sidebar's worth of measuring through the real boundary, timed: two hundred labels,
 * each asked for its narrowest width, its widest and its height at 180, which is six
 * hundred measurements in one call. The first call is the cold one; the median of the
 * rest says what a layout that asks every frame pays.
 */
#define SIDEBAR_LABELS 200
#define SIDEBAR_COUNT (3 * SIDEBAR_LABELS)
#define SIDEBAR_ROUNDS 7
static uint8_t sidebar_requests[SIDEBAR_COUNT * MEASURE_RECORD + SIDEBAR_LABELS * 48 + 16];
static MeasureResult sidebar_results[SIDEBAR_COUNT];

static int compare_u64(const void *left, const void *right) {
    uint64_t a = *(const uint64_t *)left, b = *(const uint64_t *)right;
    return a < b ? -1 : a > b;
}

static void measure_sidebar(void) {
    memset(sidebar_requests, 0, sizeof sidebar_requests);
    uint32_t at = SIDEBAR_COUNT * MEASURE_RECORD;
    uint32_t font_at = at;
    memcpy(sidebar_requests + font_at, html_font + 4, 12);
    at += 12;
    for (int label = 0; label < SIDEBAR_LABELS; label++) {
        char text[48];
        int length = snprintf(text, sizeof text, "Sidebar entry %d: a label of a few words", label + 1);
        memcpy(sidebar_requests + at, text, (size_t)length);
        for (int ask = 0; ask < 3; ask++) {
            uint8_t *record = sidebar_requests + (uint32_t)(label * 3 + ask) * MEASURE_RECORD;
            text_request(record, at, (uint32_t)length, 0, 13.0f, font_at, 1, font_at);
            /* Min content, max content, then at most 180. */
            put_u32_at(record, 60, (uint32_t)(ask + 1));
            put_f32_at(record, 64, 180.0f);
        }
        at += (uint32_t)length;
    }
    uint64_t times[SIDEBAR_ROUNDS];
    int32_t status = 0;
    for (int round = 0; round < SIDEBAR_ROUNDS; round++) {
        uint64_t started = now_ns();
        status |= compose_rust_renderer_measure(sidebar_requests, at, SIDEBAR_COUNT, sidebar_results);
        times[round] = now_ns() - started;
    }
    uint64_t first = times[0];
    qsort(times + 1, SIDEBAR_ROUNDS - 1, sizeof times[0], compare_u64);
    printf("measure_sidebar: %d measurements through the boundary, status %d: %.3f ms cold, "
           "%.3f ms median of %d\n",
           SIDEBAR_COUNT, status, (double)first / 1e6, (double)times[SIDEBAR_ROUNDS / 2] / 1e6,
           SIDEBAR_ROUNDS - 1);
    fflush(stdout);
}

HOST_EXPORT int32_t compose_rust_host_init(
    const uint8_t *handshake, uint32_t len, MutationBatch *out
) {
    if (out == NULL || handshake == NULL || len < 12) {
        return STATUS_PROTOCOL_ERROR;
    }
    if (marker_scene) {
        build_marker_scene();
        out->ptr = batch_bytes;
        out->len = batch_length;
        out->result = 0;
        printf("compose_rust_host_init: marker scene, %u bytes, %u records\n", batch_length, record_count);
        return STATUS_OK;
    }
    /* A frame after the tree is applied, which is where the measure round trip is made. */
    compose_rust_renderer_request_frame();
    build_tree("smoke host: 0 clicks");
    out->ptr = batch_bytes;
    out->len = batch_length;
    out->result = 0;
    printf("compose_rust_host_init: %u bytes, %u records\n", batch_length, record_count);
    return STATUS_OK;
}

/* The two event kinds the host tells apart from a press. */
enum { EVENT_LIFECYCLE_START = 19, EVENT_LIFECYCLE_STOP = 20 };

HOST_EXPORT int32_t compose_rust_host_dispatch_event(
    const uint8_t *event, uint32_t len, MutationBatch *out
) {
    static int clicks;
    static char label[64];
    if (out == NULL || event == NULL || len < 4) {
        return STATUS_PROTOCOL_ERROR;
    }
    /* The marker scene has nothing to change: whatever the renderer reports, it stays as it
       is, as hand-check's does. */
    if (marker_scene) {
        out->ptr = NULL;
        out->len = 0;
        out->result = 0;
        return STATUS_OK;
    }
    /* The application going to the background and coming back. An event's kind is its first
       two bytes, little endian. Nothing on the screen changes for either. */
    uint16_t kind = (uint16_t)(event[0] | (event[1] << 8));
    if (kind == EVENT_LIFECYCLE_STOP || kind == EVENT_LIFECYCLE_START) {
        printf("compose_rust_host_dispatch_event: lifecycle %s\n",
               kind == EVENT_LIFECYCLE_STOP ? "Background" : "Foreground");
        fflush(stdout);
        out->ptr = NULL;
        out->len = 0;
        out->result = 0;
        return STATUS_OK;
    }
    clicks += 1;
    snprintf(label, sizeof label, "smoke host: %d clicks", clicks);
    build_label_update(label);
    snprintf(measured_label, sizeof measured_label, "%s", label);
    printf("compose_rust_host_dispatch_event: click %d\n", clicks);
    out->ptr = batch_bytes;
    out->len = batch_length;
    out->result = 1;
    return STATUS_OK;
}

HOST_EXPORT int32_t compose_rust_host_render_frame(
    uint64_t frame_time_nanos, MutationBatch *out
) {
    (void)frame_time_nanos;
    if (out == NULL) {
        return STATUS_PROTOCOL_ERROR;
    }
    if (marker_scene) {
        out->ptr = NULL;
        out->len = 0;
        out->result = 0;
        return STATUS_OK;
    }
    frames_served += 1;
    if (frames_served == 1) {
        build_html_text();
        out->ptr = batch_bytes;
        out->len = batch_length;
        out->result = 0;
        /* One more frame, with the new text applied, for the measure round trip. */
        compose_rust_renderer_request_frame();
        return STATUS_OK;
    }
    if (frames_served == 2) {
        measure_round_trip();
        measure_sidebar();
    }
    /* An animation that never ends: every frame changes the label and asks for the next. */
    if (frames_served > 2 && want_animation()) {
        static char frame_label[64];
        snprintf(frame_label, sizeof frame_label, "smoke host: frame %d", frames_served);
        build_label_update(frame_label);
        out->ptr = batch_bytes;
        out->len = batch_length;
        out->result = 0;
        compose_rust_renderer_request_frame();
        return STATUS_OK;
    }
    out->ptr = NULL;
    out->len = 0;
    out->result = 0;
    return STATUS_OK;
}

HOST_EXPORT void compose_rust_host_release_batch(MutationBatch *batch) {
    if (batch != NULL) {
        batch->ptr = NULL;
        batch->len = 0;
        batch->result = 0;
    }
}

HOST_EXPORT void compose_rust_host_shutdown(void) {
    printf("compose_rust_host_shutdown\n");
}

#ifdef DRAWS_OFFSCREEN
/*
 * COMPOSE_RUST_SMOKE_OFFSCREEN=1 draws the default tree without a window, twice, and ends. The
 * two pictures have to be the same bytes and hold more than a flat colour, and a call whose
 * buffer is not the size of its picture has to be refused.
 */
#define OFFSCREEN_WIDTH 390
#define OFFSCREEN_HEIGHT 300

static int draw_offscreen(void) {
    static uint8_t first[OFFSCREEN_WIDTH * OFFSCREEN_HEIGHT * 4], second[sizeof first];
    build_tree("smoke host: 0 clicks");
    int32_t at = compose_rust_renderer_draw_offscreen(
        batch_bytes, batch_length, OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT, 1.0f, -1, first, sizeof first);
    int32_t again = compose_rust_renderer_draw_offscreen(
        batch_bytes, batch_length, OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT, 1.0f, -1, second, sizeof second);
    int32_t refused = compose_rust_renderer_draw_offscreen(
        batch_bytes, batch_length, OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT, 1.0f, -1, second, sizeof second - 4);
    uint32_t drawn = 0;
    for (uint32_t i = 4; i < sizeof first; i += 4) drawn += memcmp(first, first + i, 4) != 0;
    int same = at >= 0 && again == at && memcmp(first, second, sizeof first) == 0;
    printf("compose_rust_renderer_draw_offscreen: status %d and %d, %u pixels off the corner's colour, "
           "a short buffer answers %d\n", at, again, drawn, refused);
    printf("compose_rust_renderer_draw_offscreen: %s\n",
           same && drawn > 200 && refused == -1 ? "agree" : "disagree");
    return same && drawn > 200 && refused == -1 ? 0 : 1;
}
#endif

int main(void) {
#ifdef DRAWS_OFFSCREEN
    const char *offscreen = getenv("COMPOSE_RUST_SMOKE_OFFSCREEN");
    if (offscreen != NULL && strcmp(offscreen, "1") == 0) return draw_offscreen();
#endif
    marker_scene = want_marker_scene();
    if (marker_scene) {
        /* Unbuffered: the resize probe's script stops this process when it is done with it,
           and a buffered line would be lost with it. */
        setvbuf(stdout, NULL, _IONBF, 0);
        printf("smoke host: marker scene (DXC_RESIZE_MARKER)\n");
    }
    int32_t status = compose_rust_renderer_run();
    printf("compose_rust_renderer_run returned %d\n", status);
    return status == 0 ? 0 : 1;
}
