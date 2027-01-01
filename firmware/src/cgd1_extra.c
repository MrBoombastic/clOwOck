/* CGD1 local additions:
 *  - hold 6..10 s then release: all alarms on/off
 *  - hold 10..20 s then release: Bluetooth on/off (radio silent, keeps sleeping)
 *  - 3 clicks + hold: set alarm 1 (5 minute steps)
 *  - 5 clicks + hold: set date and time
 *  - small persistent event log
 *  - drift calibration from phone time syncs (whole-second RTC steps)
 */
#include "cgd1/cgd1_internal.h"

#define MS(x) ((uint32_t)(x) * 16000u)

/* Persistent IDs: 0x63 config, 0x69..0x6d log chunks (free in the port). */
#define X_CFG_ID 0x63
#define X_LOG_ID 0x69
#define LOG_PER_CHUNK 6
#define LOG_CHUNKS 5
#define LOG_N (LOG_PER_CHUNK * LOG_CHUNKS)

struct __attribute__((packed)) x_cfg {
	uint8_t version, ble_off;
	int16_t drift;		/* 0.1 ppm, positive = RTC runs fast */
	uint32_t base;		/* epoch of drift measurement start, 0 = none */
	int32_t cum;		/* raw seconds the RTC gained since base */
	/* version 2 */
	uint8_t snooze_default;	/* 1 = new alarms with snooze, 2 = "Sn 05" on the screen;
				 * v1.40: the rest = how long an alarm rings, x 15 s, 0 = 10 min or the whole sound */
	uint8_t snooze_minutes;	/* 1..30, all alarms; v1.40: bits 5..7 = how many times it snoozes by itself, ^ 3 (0 = 3 times) */
};
#define X_CFG_V1_SIZE 12
struct __attribute__((packed)) x_log {
	uint32_t epoch;
	uint16_t seq;
	uint8_t type, a, b, battery;
};

static struct x_cfg cfg;
static uint8_t cfg_dirty;
static struct x_log log_buf[LOG_N];
static uint16_t log_seq;
static uint8_t log_head, log_dirty;

static uint8_t ble_blocked, ble_grace, ble_off_pending;
static uint32_t boot_tick, enforce_tick, measure_tick;

/* Screen overlay */
enum { OV_NONE, OV_AL_PREVIEW, OV_BT_PREVIEW, OV_AL_RESULT, OV_BT_RESULT, OV_SET, OV_ALARM_SAVED };
static uint8_t ov_type, ov_value;
static uint32_t ov_tick, ov_ms;

/* Setting mode */
static uint8_t set_mode, set_field, set_changed, set_pressed, set_phase, set_drawn;
static uint16_t set_val[5];
static uint32_t set_enter_tick, set_press_tick, set_step_tick, set_idle_tick, set_poll_tick;

/* Drift stepping */
static int32_t acc;	/* 1e-7 s */
static uint32_t acc_epoch;
static int8_t step_pending;
static uint8_t aligning, align_second;
static uint32_t align_tick;

/* Summer time (v1.33): the next changes, sent by the phone. The clock keeps local time, so "at"
 * is the clock's own time at which the change happens. A change is taken off the list, and the
 * list saved, before the time moves: the hour that comes twice in autumn moves it only once. */
#define X_DST_ID 0x5d /* v1.33-1.37 used 0x5f, the mark of flash_eep.c: every restart erased all settings */
#define DST_N 4
struct __attribute__((packed)) x_dst {
	uint32_t at;	/* 0 = none */
	int8_t quarters;	/* quarter hours, + forward */
};
static struct x_dst dst[DST_N];
static uint8_t dst_dirty;
static void dst_time_set(uint32_t now);

/* Hourly beep (v1.34): on, first hour, last hour, volume 1..5. */
#define X_CHIME_ID 0x5e
#define X_EXT_ID 0x5c
/* v1.43: 1 = a running timer in place of temperature and humidity; bits 1..2 = an alarm starts quietly: 0, 15, 30, 60 s;
 * v1.45: 8 = a quiet beep when a hold or a double click ended an alarm for good */
static uint8_t ext;
static uint8_t chime[4];
static uint32_t chime_hour;
uint8_t cgd1x_ended; /* v1.45: see cgd1x_chime_second */

/* ---------- log ---------- */
void cgd1x_log(uint8_t type, uint8_t a, uint8_t b)
{
	struct x_log *e = &log_buf[log_head];
	e->epoch = cgd1_app_epoch();
	e->seq = ++log_seq;
	e->type = type;
	e->a = a;
	e->b = b;
	e->battery = cgd1_app_battery_level();
	log_dirty |= 1u << (log_head / LOG_PER_CHUNK);
	log_head = (log_head + 1) % LOG_N;
}

static void cfg_save(void)
{
	cfg_dirty = 1;
}

static void flush(void)
{
	if (!cgd1b_flash_ok())
		return;
	if (cfg_dirty) {
		cfg_dirty = 0;
		cgd1b_store(X_CFG_ID, &cfg, sizeof(cfg));
		cgd1b_store(X_EXT_ID, &ext, 1);
		return;
	}
	if (dst_dirty) {
		dst_dirty = 0;
		cgd1b_store(X_DST_ID, dst, sizeof(dst));
		return;
	}
	for (unsigned c = 0; c < LOG_CHUNKS; c++) {
		if (log_dirty & (1u << c)) {
			log_dirty &= ~(1u << c);
			cgd1b_store(X_LOG_ID + c, &log_buf[c * LOG_PER_CHUNK],
				LOG_PER_CHUNK * sizeof(struct x_log));
			return;
		}
	}
}

unsigned cgd1x_log_read(unsigned index, uint8_t *out)
{
	/* index 0 = oldest */
	if (index >= LOG_N)
		return 0;
	memcpy(out, &log_buf[(log_head + index) % LOG_N], sizeof(struct x_log));
	return sizeof(struct x_log);
}

unsigned cgd1x_status(uint8_t *out)
{
	out[0] = 55; /* format: 14 = version 1.5 (no sensor reading while a sound plays) */
	out[1] = cfg.ble_off;
	out[2] = ble_blocked;
	out[3] = cfg.drift;
	out[4] = cfg.drift >> 8;
	memcpy(out + 5, &cfg.base, 4);
	memcpy(out + 9, &cfg.cum, 2);
	return 11;
}

/* ---------- init ---------- */
void cgd1x_init(void)
{
	{
		int size = cgd1b_load(X_CFG_ID, &cfg, sizeof(cfg));
		if (size == X_CFG_V1_SIZE && cfg.version == 1) {
			/* upgrade: keep Bluetooth and drift, add snooze defaults */
			cfg.version = 2;
			cfg.snooze_default = 1;
			cfg.snooze_minutes = 10;
			cfg_save();
		} else if (size != sizeof(cfg) || cfg.version != 2) {
			memset(&cfg, 0, sizeof(cfg));
			cfg.version = 2;
			cfg.snooze_default = 1;
			cfg.snooze_minutes = 10;
		}
		if (cfg.ble_off > 1 || cfg.drift > 2000 || cfg.drift < -2000)
			cfg.ble_off = 0, cfg.drift = 0;
		if ((uint8_t)((cfg.snooze_minutes & 31) - 1) > 29)
			cfg.snooze_minutes = 10;
	}
	if (cgd1b_load(X_EXT_ID, &ext, 1) != 1 || ext > 15)
		ext = 0;
	if (cgd1b_load(X_CHIME_ID, chime, sizeof(chime)) != sizeof(chime))
		memset(chime, 0, sizeof(chime));
	if (cgd1b_load(X_DST_ID, dst, sizeof(dst)) != sizeof(dst))
		memset(dst, 0, sizeof(dst));
	memset(log_buf, 0, sizeof(log_buf));
	for (unsigned c = 0; c < LOG_CHUNKS; c++) {
		if (cgd1b_load(X_LOG_ID + c, &log_buf[c * LOG_PER_CHUNK],
			LOG_PER_CHUNK * sizeof(struct x_log)) != LOG_PER_CHUNK * sizeof(struct x_log))
			memset(&log_buf[c * LOG_PER_CHUNK], 0, LOG_PER_CHUNK * sizeof(struct x_log));
	}
	log_seq = 0;
	log_head = 0;
	for (unsigned i = 0; i < LOG_N; i++) {
		if (log_buf[i].seq && log_buf[i].seq >= log_seq) {
			log_seq = log_buf[i].seq;
			log_head = (i + 1) % LOG_N;
		}
	}
	boot_tick = cgd1_hw_tick();
	/* Bluetooth always starts on; a saved "off" applies after 5 minutes. */
	ble_blocked = 0;
	ble_grace = cfg.ble_off;
	extern uint8_t eep_start_state;
	cgd1x_log(1, cfg.ble_off, eep_start_state); /* b: v1.23, see flash_eep.c */
}

void cgd1x_rtc_lost(void)
{
	cfg.base = 0;
	cfg.cum = 0;
	cfg_save();
}

/* ---------- Bluetooth ---------- */
int cgd1x_ble_blocked(void)
{
	return ble_blocked;
}

static void ble_set(uint8_t on, uint8_t reason)
{
	ble_grace = 0;
	cfg.ble_off = !on;
	cfg_save();
	if (on) {
		ble_blocked = 0;
		cgd1_state.advertising = 1; /* the icon follows this flag */
		cgd1b_ble_on();
	} else {
		ble_blocked = 1;
		cgd1_state.binding_mode = 0;
		cgd1_state.advertising = 0;
		cgd1_lcd_cancel_alarm_blink();
		cgd1b_ble_off();
	}
	cgd1x_log(5, on, reason);
	cgd1b_redraw();
}

uint32_t cgd1x_snooze_seconds(void)
{
	return (cfg.snooze_minutes & 31) * 60u;
}

/* v1.40: how many times an alarm nobody stops snoozes by itself, 0 = it ends. */
uint8_t cgd1x_snooze_times(void)
{
	return cfg.snooze_minutes >> 5 ^ 3;
}

uint8_t cgd1x_snooze_default(void)
{
	return cfg.snooze_default & 1;
}

/* v1.40: how long an alarm nobody stops rings, 0 = not chosen. */
uint32_t cgd1x_ring_seconds(void)
{
	return (cfg.snooze_default >> 2) * 15u;
}

/* v1.43: seconds until an alarm rings at its full volume, 0 = at once */
uint32_t cgd1x_gentle_seconds(void)
{
	uint32_t k = ext >> 1 & 3;
	return k ? 15u << (k - 1) : 0;
}

/* App command 0x43: [] reads, [flags, minutes 1..30, ring length 0..63 x 15 s, times 0..7 it
 * snoozes by itself (v1.40; an older app leaves both out and they stay), see ext (v1.43, may be left out)] writes. Flags: 1 = new alarms with snooze, 2 = "Sn 05" on the screen (v1.36). */
unsigned cgd1x_snooze_command(const uint8_t *p, unsigned n, uint8_t *out)
{
	if (n == 2 || n == 4 || n == 5) {
		uint8_t ring = cfg.snooze_default >> 2, times = cfg.snooze_minutes >> 5 ^ 3;
		if (n >= 4) {
			ring = p[2];
			times = p[3];
		}
		if (p[0] > 3 || p[1] < 1 || p[1] > 30 || ring > 63 || times > 7 || (n == 5 && p[4] > 15))
			return 0;
		if (n == 5)
			ext = p[4];
		cfg.snooze_default = p[0] | ring << 2;
		cfg.snooze_minutes = p[1] | (times ^ 3) << 5;
		cfg_save();
		cgd1x_log(11, cfg.snooze_default, cfg.snooze_minutes);
	} else if (n) {
		return 0;
	}
	out[0] = cfg.snooze_default & 3;
	out[1] = cfg.snooze_minutes & 31;
	out[2] = cfg.snooze_default >> 2;
	out[3] = cgd1x_snooze_times();
	out[4] = ext;
	return 5;
}

/* App command: Bluetooth off as soon as the phone disconnects (1), or keep it on (0). */
unsigned cgd1x_ble_request(uint8_t off)
{
	if (off) {
		cfg.ble_off = 1;
		ble_grace = 0;
		ble_off_pending = 1;
	} else {
		ble_off_pending = 0;
		if (ble_blocked || ble_grace || cfg.ble_off)
			ble_set(1, 3);
	}
	cfg_save();
	return cfg.ble_off;
}

/* ---------- screen ---------- */
#define G_A 0x77
#define G_L 0x38
#define G_b 0x7c
#define G_t 0x78
#define G_o 0x3f /* full-height O, as asked: easier to read than a small o */
#define G_n 0x54
#define G_h 0x74
#define G_N 0x37 /* tall n, reads as a capital N */
#define G_F 0x71
#define G_DASH 0x40
#define G_S 0x6d

static void glyph(unsigned position, uint8_t mask)
{
	unsigned driver = cgd1_state.lcd_driver != 0;
	for (unsigned s = 0; s < 7; s++) {
		uint8_t bit = cgd1_digit_bits[driver][position][s];
		cgd1_lcd_set_cell(3 - (bit & 3), (bit >> 3) * 2 + ((bit & 7) < 4), (mask >> s) & 1);
	}
}

static void ampm_off(void)
{
	cgd1_lcd_set_cell(0, 14, 0);
	cgd1_lcd_set_cell(3, 22, 0);
}

static void colon(char on)
{
	cgd1_lcd_set_cell(0, 0x12, on);
}

static void text4(uint8_t a, uint8_t b, uint8_t c, uint8_t d)
{
	ampm_off();
	glyph(5, a);
	glyph(6, b);
	glyph(7, c);
	glyph(8, d);
	colon(1);
}

static void overlay(uint8_t type, uint8_t value, uint32_t ms)
{
	ov_type = type;
	ov_value = value;
	ov_tick = cgd1_hw_tick();
	ov_ms = ms;
	if (type)
		cgd1_power_lock(6);
	cgd1b_redraw();
}

static uint8_t days_in_month(unsigned year, unsigned month)
{
	static const uint8_t d[12] = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
	if (month == 2 && (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)))
		return 29;
	return d[(month - 1) % 12];
}

static void render_setting(void)
{
	uint8_t h24 = cgd1_state.config.hour_system_24;
	uint8_t blank = !set_pressed && set_phase;
	if (set_mode == 1 && set_field == 1) {
		/* second step: snooze on/off, a click switches it */
		text4(G_S, G_N, G_o, set_val[1] ? G_N : G_F);
		cgd1_lcd_set_bell(1);
		cgd1_lcd_clear_date(0);
		cgd1_lcd_show_weekday(7, 2);
		glyph(0, G_A);
		glyph(1, G_L);
		return;
	}
	if (set_mode == 1) {
		cgd1_lcd_show_time(set_val[0] / 60, set_val[0] % 60, h24);
		if (blank)
			for (unsigned i = 5; i < 9; i++)
				cgd1_lcd_draw_digit(i, 11);
		colon(1);
		cgd1_lcd_set_bell(1);
		/* "AL" in the date row */
		cgd1_lcd_clear_date(0);
		cgd1_lcd_show_weekday(7, 2);
		glyph(0, G_A);
		glyph(1, G_L);
		return;
	}
	unsigned year = set_val[0], month = set_val[1], day = set_val[2];
	uint8_t hidden = cgd1_state.date_hidden;
	cgd1_state.date_hidden = 0;
	cgd1_lcd_show_date(year - 2000, month, day, 0);
	cgd1_state.date_hidden = hidden;
	cgd1_lcd_show_weekday(cgd1_calendar_weekday(year, month, day), cgd1_state.config.chinese_language);
	cgd1_lcd_show_time(set_val[3], set_val[4], h24);
	colon(1);
	if (blank) {
		switch (set_field) {
		case 0: cgd1_lcd_draw_digit(0, 11); cgd1_lcd_draw_digit(1, 11); break;
		case 1: cgd1_lcd_draw_digit(2, 11); break;
		case 2: cgd1_lcd_draw_digit(3, 11); cgd1_lcd_draw_digit(4, 11); break;
		case 3: cgd1_lcd_draw_digit(5, 11); cgd1_lcd_draw_digit(6, 11); break;
		default: cgd1_lcd_draw_digit(7, 11); cgd1_lcd_draw_digit(8, 11); break;
		}
	}
}

/* Local v1.17: after an alarm is set by the button, the date and weekday show the day it
 * will ring next (today, tomorrow, or the next day in its repeat days). */
static void show_alarm1_day(unsigned alarm_minutes)
{
	volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[0];
	struct cgd1_calendar c;
	uint32_t now = cgd1_app_epoch(), at;
	unsigned d;
	if (!now)
		return;
	for (d = 0; d < 8; d++) {
		cgd1_epoch_to_calendar(now + d * 86400u, &c);
		if (!d && c.hour * 60u + c.minute >= alarm_minutes)
			continue; /* already past today */
		if (slot->repeat_raw) {
			uint32_t wd = cgd1_weekday_monday_one(cgd1_calendar_weekday(c.year, c.month, c.day));
			if (!((slot->repeat_raw >> (wd - 1)) & 1u))
				continue;
		}
		at = now + d * 86400u;
		cgd1_epoch_to_calendar(at, &c);
		cgd1_lcd_show_date(c.year % 100, c.month, c.day, 0);
		cgd1_lcd_show_weekday(cgd1_calendar_weekday(c.year, c.month, c.day), cgd1_state.config.chinese_language);
		return;
	}
}

/* Called at the end of every LCD composition. */
void cgd1x_render(void)
{
	if (set_mode) {
		render_setting();
		return;
	}
	switch (ov_type) {
	case OV_AL_PREVIEW:
	case OV_AL_RESULT:
		/* value: 1 = alarms on, 0 = off, 2 = no alarms stored */
		text4(G_A, G_L, ov_value == 2 ? G_DASH : G_o, ov_value == 2 ? G_DASH : ov_value ? G_N : G_F);
		break;
	case OV_BT_PREVIEW:
	case OV_BT_RESULT:
		text4(G_b, G_t, G_o, ov_value ? G_N : G_F);
		break;
	case OV_ALARM_SAVED:
		cgd1_lcd_show_time(set_val[0] / 60, set_val[0] % 60, cgd1_state.config.hour_system_24);
		colon(1);
		cgd1_lcd_set_bell(1);
		show_alarm1_day(set_val[0]);
		break;
	}
	/* v1.37: while an alarm rings (not while snooze waits: there the glass only keeps "Stop", and
	 * temperature and humidity are back). The fixed "+10 min" symbol is hidden with another snooze
	 * length; if chosen in the app, "SN 05" stands in place of temperature and humidity.
	 * "+10 min" is the cell of cgd1_lcd_stop_label: the two names are the wrong way round (owner's
	 * photo 30.12 14:12: hiding the "snooze" cell hid "Stop"). */
	if (cgd1_state.screen == 3) {
		unsigned m = cfg.snooze_minutes & 31;
		if (m != 10)
			cgd1_lcd_stop_label(0, 3);
		if (cfg.snooze_default & 2) {
			cgd1_lcd_clear_sensor_values();
			glyph(9, G_S);
			glyph(10, G_N);
			cgd1_lcd_draw_digit(12, m / 10);
			cgd1_lcd_draw_digit(13, m % 10);
		}
	} else if (ext & 1) {
		/* v1.43: "13 31" = minutes and seconds, from an hour up "2h 05" = hours and minutes */
		uint32_t left = cgd1_alarm_timer_left(), big = left / 60;
		if (left) {
			cgd1_lcd_clear_sensor_values();
			if (big >= 60) {
				left = big;
				big /= 60;
				glyph(11, G_h);
			}
			if (big >= 10)
				cgd1_lcd_draw_digit(9, big / 10);
			cgd1_lcd_draw_digit(10, big % 10);
			left %= 60;
			cgd1_lcd_draw_digit(12, left / 10);
			cgd1_lcd_draw_digit(13, left % 10);
		}
	}
}

/* ---------- hold actions (called by the key state machine) ---------- */
static uint8_t alarms_available(void)
{
	cgd1_alarm_expire_entries();
	return cgd1_alarm_valid_slot_count((struct cgd1_alarm_slot *)cgd1_state.alarms.slots, 1) != 0;
}

void cgd1x_hold_6_reached(void)
{
	if (cgd1_state.next_mode)
		cgd1_alarm_show_next(0);
	/* Preview what a release now will do. */
	overlay(OV_AL_PREVIEW, alarms_available() ? cgd1_state.config.alarms_all_off : 2, 30000);
}

void cgd1x_hold_10_reached(void)
{
	overlay(OV_BT_PREVIEW, ble_blocked, 30000);
}

void cgd1x_release_6(void)
{
	if (!alarms_available()) {
		overlay(OV_AL_RESULT, 2, 2000);
		return;
	}
	cgd1_on_hold_6_seconds();
	cgd1x_log(4, !cgd1_state.config.alarms_all_off, 0);
	overlay(OV_AL_RESULT, !cgd1_state.config.alarms_all_off, 2000);
}

void cgd1x_release_10(void)
{
	ble_set(ble_blocked, 1);
	overlay(OV_BT_RESULT, !ble_blocked, 2000);
}

void cgd1x_bluetooth_is_off_hint(void)
{
	overlay(OV_BT_RESULT, 0, 2000);
}

void cgd1x_clear_overlay(void)
{
	if (ov_type) {
		ov_type = 0;
		cgd1_power_unlock(6);
		cgd1b_redraw();
	}
}

/* ---------- setting mode ---------- */
int cgd1x_setting_active(void)
{
	return set_mode;
}

void cgd1x_setting_enter(uint8_t mode)
{
	uint32_t now = cgd1_hw_tick();
	if (mode == 1) {
		struct cgd1_app_alarm a;
		if (!cgd1_rtc_initialization_ready())
			return;
		cgd1_app_alarm_get(0, &a);
		if (a.enabled || a.hour || a.minute || a.days) {
			set_val[0] = (a.hour * 60 + a.minute) / 5 * 5;
			set_val[1] = a.snooze & 1;
		} else {
			set_val[0] = ((cgd1_state.time.hour * 60 + cgd1_state.time.minute) / 5 * 5 + 5) % 1440;
			set_val[1] = cfg.snooze_default & 1;
		}
	} else {
		if (cgd1_rtc_initialization_ready()) {
			set_val[0] = 2000 + cgd1_state.time.year_since_2000;
			set_val[1] = cgd1_state.time.month;
			set_val[2] = cgd1_state.time.day;
			set_val[3] = cgd1_state.time.hour;
			set_val[4] = cgd1_state.time.minute;
		} else {
			set_val[0] = 2027;
			set_val[1] = 1;
			set_val[2] = 1;
			set_val[3] = 0;
			set_val[4] = 0;
		}
		if (set_val[0] < 2024 || set_val[0] > 2099)
			set_val[0] = 2027;
		if (set_val[1] < 1 || set_val[1] > 12)
			set_val[1] = 1;
		if (set_val[2] < 1 || set_val[2] > days_in_month(set_val[0], set_val[1]))
			set_val[2] = 1;
	}
	ov_type = 0;
	cgd1_power_unlock(6);
	if (cgd1_state.next_mode)
		cgd1_alarm_show_next(0);
	set_mode = mode;
	set_field = 0;
	set_changed = 0;
	set_pressed = 1; /* entered while the button is still held */
	set_phase = 0;
	set_enter_tick = set_press_tick = set_step_tick = set_idle_tick = set_poll_tick = now;
	cgd1_power_lock(7);
	cgd1b_redraw();
}

static void setting_exit(void)
{
	set_mode = 0;
	cgd1_power_unlock(7);
	cgd1b_button_resume();
	cgd1_ui_show_clock();
	cgd1b_redraw();
}

void cgd1x_setting_cancel(void)
{
	if (set_mode)
		setting_exit();
}

static void step(void)
{
	set_changed = 1;
	if (set_mode == 1) {
		if (set_field == 1)
			set_val[1] = !set_val[1];
		else
			set_val[0] = (set_val[0] + 5) % 1440;
		return;
	}
	switch (set_field) {
	case 0: set_val[0] = set_val[0] >= 2099 ? 2024 : set_val[0] + 1; break;
	case 1: set_val[1] = set_val[1] >= 12 ? 1 : set_val[1] + 1; break;
	case 2: set_val[2] = set_val[2] >= days_in_month(set_val[0], set_val[1]) ? 1 : set_val[2] + 1; break;
	case 3: set_val[3] = (set_val[3] + 1) % 24; break;
	default: set_val[4] = (set_val[4] + 1) % 60; break;
	}
	if (set_val[2] > days_in_month(set_val[0], set_val[1]))
		set_val[2] = days_in_month(set_val[0], set_val[1]);
}

static void finish(void)
{
	uint8_t mode = set_mode;
	if (!set_changed) {
		setting_exit();
		return;
	}
	if (mode == 1) {
		uint8_t hour = set_val[0] / 60, minute = set_val[0] % 60, saved = 0;
		if (!cgd1b_set_alarm1(hour, minute, set_val[1])) {
			saved = 1;
			if (cgd1_state.config.alarms_all_off)
				cgd1_alarm_switch_all_on(1);
			cgd1x_log(6, hour, minute);
			cgd1x_log(12, set_val[1], 0);
		}
		setting_exit();
		if (saved) /* v1.21: was shown even when saving failed */
			overlay(OV_ALARM_SAVED, 0, 2000);
	} else {
		struct cgd1_calendar c;
		c.year = set_val[0];
		c.month = set_val[1];
		c.day = set_val[2];
		c.hour = set_val[3];
		c.minute = set_val[4];
		c.second = 0;
		{
			uint32_t t = cgd1_calendar_to_epoch(&c);
			dst_time_set(t);
			cgd1b_set_time(t);
		}
		/* A hand-set time is too coarse for drift measurement. */
		cfg.base = 0;
		cfg.cum = 0;
		cfg_save();
		acc = 0;
		acc_epoch = 0;
		cgd1x_log(7, c.hour, c.minute);
		setting_exit();
	}
}

void cgd1x_setting_poll(void)
{
	uint32_t now = cgd1_hw_tick();
	uint8_t pressed, redraw = 0;
	if (!set_mode || now - set_poll_tick < MS(30))
		return;
	set_poll_tick = now;
	pressed = !cgd1_hw_button();
	if (pressed) {
		if (!set_pressed) {
			set_pressed = 1;
			set_press_tick = set_step_tick = now;
			cgd1_led_turn_on(0, cgd1_led_get_brightness());
			step();
			redraw = 1;
		} else {
			uint32_t held = now - set_press_tick;
			if (set_mode == 1 && set_field == 1) {
				/* on/off: no auto-repeat */
			} else if (held > MS(500)) {
				uint32_t interval = held > MS(2500) ? 0 : MS(150);
				if (now - set_step_tick >= interval) {
					set_step_tick = now;
					step();
					redraw = 1;
				}
			}
		}
		set_idle_tick = now;
	} else {
		if (set_pressed) {
			set_pressed = 0;
			redraw = 1;
		}
		if (now - set_idle_tick > MS(4000)) {
			set_idle_tick = now;
			if ((set_mode == 1 && set_field >= 1) || set_field >= 4) {
				finish();
				return;
			}
			set_field++;
			redraw = 1;
		}
	}
	if (now - set_enter_tick > MS(180000)) {
		setting_exit(); /* safety: never stay in setting mode */
		return;
	}
	{
		uint8_t phase = ((now - set_idle_tick) / MS(500)) & 1;
		if (phase != set_phase) {
			set_phase = phase;
			redraw = 1;
		}
	}
	if (redraw || !set_drawn) {
		set_drawn = 1;
		cgd1b_redraw();
	}
}

/* ---------- hourly beep ---------- */
/* [] read, [on, first hour, last hour, volume] write. */
unsigned cgd1x_chime_command(const uint8_t *p, unsigned n, uint8_t *out)
{
	if (n == 4 && p[0] <= 1 && p[1] < 24 && p[2] < 24 && p[3] >= 1 && p[3] <= 5) {
		memcpy(chime, p, 4);
		cgd1b_store_dark(X_CHIME_ID, chime, sizeof(chime));
	} else if (n)
		return 0;
	memcpy(out, chime, 4);
	return 4;
}

/* Called each second, after the alarms: the volume to beep with, 0 = no beep now. Only in the
 * hour's first seconds, so setting the time or a restart does not beep in the middle of an hour. */
uint8_t cgd1x_chime_second(uint32_t now)
{
	uint32_t hour = now / 3600;
	uint8_t h = hour % 24;
	if (cgd1x_ended) {
		cgd1x_ended = 0;
		if ((ext & 8) && cgd1b_can_store()) {
			cgd1x_log(22, 2, 0); /* v1.46: the beep */
			return 2;
		}
	}
	if (hour == chime_hour)
		return 0;
	chime_hour = hour;
	if (!chime[0] || now % 3600 > 2 || set_mode || !cgd1b_can_store()
		|| cgd1_state.alarm_active || cgd1_alarm_count_event_type1())
		return 0; /* an alarm rings or waits in snooze, or a transfer runs */
	/* 22 to 7 goes over midnight */
	if (chime[1] <= chime[2] ? (h < chime[1] || h > chime[2]) : (h < chime[1] && h > chime[2]))
		return 0;
	return chime[3];
}

/* ---------- summer time ---------- */
static void dst_drop_first(void)
{
	for (unsigned i = 0; i < DST_N - 1; i++)
		dst[i] = dst[i + 1];
	dst[DST_N - 1].at = 0;
	dst_dirty = 1;
}

/* The time was set by the phone or by hand: changes before it are already part of it. */
static void dst_time_set(uint32_t now)
{
	while (dst[0].at && dst[0].at <= now)
		dst_drop_first();
}

/* [] read the next change, [index, at LE32, quarter hours] write one of the four. */
unsigned cgd1x_dst_command(const uint8_t *p, unsigned n, uint8_t *out)
{
	if (n == 6 && p[0] < DST_N && (int8_t)p[5] >= -12 && (int8_t)p[5] <= 12) {
		memcpy(&dst[p[0]], p + 1, 5);
		if (p[0] == DST_N - 1)
			dst_dirty = 1;
	} else if (n)
		return 0;
	memcpy(out, dst, 5);
	return 5;
}

/* Called each second, before the alarms see the new second. */
void cgd1x_dst_second(uint32_t now)
{
	int32_t move;
	if (!dst[0].at || now < dst[0].at || set_mode || aligning || !cgd1b_can_store())
		return; /* a ringing alarm or a transfer is finished first */
	move = dst[0].quarters * 900;
	dst_drop_first();
	dst_dirty = 0;
	cgd1b_store_dark(X_DST_ID, dst, sizeof(dst));
	if (cfg.base) {
		cfg.base += move;
		cfg_save();
	}
	if (acc_epoch)
		acc_epoch += move;
	cgd1x_log(23, (uint8_t)(move / 900), 0);
	cgd1_app_time_moves(move);
	cgd1b_set_time(now + move);
}

/* ---------- drift ---------- */
void cgd1x_on_phone_time(uint32_t now_true)
{
	uint32_t rtc_now;
	int32_t err;
	dst_time_set(now_true);
	if (!cgd1b_rtc_now(&rtc_now)) {
		cfg.base = now_true;
		cfg.cum = 0;
		cfg_save();
		return;
	}
	err = (int32_t)(rtc_now - now_true); /* positive: RTC was ahead */
	if (err > 300 || err < -300 || !cfg.base || now_true <= cfg.base) {
		/* First sync, a time-zone jump or a manual change: start over. */
		cfg.base = now_true;
		cfg.cum = 0;
	} else {
		uint32_t span = now_true - cfg.base;
		cfg.cum += err;
		if (span >= 7 * 86400u || (span >= 3 * 86400u && !cfg.drift)) {
			int32_t drift = cfg.cum * 100000 / (int32_t)(span / 100);
			if (drift > 2000) drift = 2000;
			if (drift < -2000) drift = -2000;
			cfg.drift = drift;
			cfg.base = now_true;
			cfg.cum = 0;
		}
	}
	cfg_save();
	acc = 0;
	acc_epoch = now_true;
	cgd1x_log(8, (uint8_t)(int8_t)(err > 127 ? 127 : err < -127 ? -127 : err), (uint8_t)(cfg.drift / 10));
}

static void drift_task(void)
{
	uint32_t e = cgd1_app_epoch();
	if (!e || set_mode || cgd1_state.alarm_active)
		return;
	if (!cfg.drift) {
		acc_epoch = e;
		acc = 0;
		return;
	}
	if (!acc_epoch || e < acc_epoch || e - acc_epoch > 2 * 86400u) {
		acc_epoch = e;
		return;
	}
	if (!step_pending && e - acc_epoch >= 3600) {
		acc += (int32_t)cfg.drift * (int32_t)(e - acc_epoch);
		acc_epoch = e;
		if (acc >= 10000000)
			step_pending = -1;
		else if (acc <= -10000000)
			step_pending = 1;
	}
	if (step_pending && !aligning) {
		/* Step only mid-minute so an alarm minute is never seen twice. */
		uint8_t s = cgd1_state.time.second;
		if (s >= 20 && s <= 35 && cgd1b_rtc_second(&align_second)) {
			aligning = 1;
			align_tick = cgd1_hw_tick();
			cgd1_power_lock(4);
		}
	}
	if (aligning) {
		uint8_t s;
		if (cgd1_hw_tick() - align_tick > MS(2500) || !cgd1b_rtc_second(&s)) {
			aligning = 0;
			cgd1_power_unlock(4);
			return;
		}
		if (s != align_second) {
			/* Right after the RTC's own second edge: no sub-second loss. */
			cgd1b_rtc_step(step_pending);
			acc += step_pending * 10000000;
			if (cfg.base) {
				cfg.cum -= step_pending;
				cfg_save();
			}
			cgd1x_log(9, (uint8_t)step_pending, 0);
			step_pending = 0;
			aligning = 0;
			acc_epoch = cgd1_app_epoch();
			cgd1_power_unlock(4);
		}
	}
}

/* ---------- main task ---------- */
void cgd1x_task(void)
{
	uint32_t now = cgd1_hw_tick();
	if (ble_grace && now - boot_tick > MS(300000) && !cgd1b_ble_connected()) {
		ble_grace = 0;
		ble_blocked = 1;
		cgd1_state.advertising = 0;
		cgd1b_ble_off();
		cgd1x_log(5, 0, 2);
		cgd1b_redraw();
	}
	if (ble_off_pending && !cgd1b_ble_connected()) {
		ble_off_pending = 0;
		ble_set(0, 3);
	}
	if (ble_blocked && now - enforce_tick > MS(200)) {
		enforce_tick = now;
		cgd1b_ble_enforce_off();
	}
	if (ble_blocked && now - measure_tick > MS(60000)) {
		/* Measurements normally follow advertising events. */
		measure_tick = now;
		cgd1b_start_measure();
	}
	if (ov_type && now - ov_tick > ov_ms * 16000u)
		cgd1x_clear_overlay();
	drift_task();
	flush();
}
