#include "cgd1/cgd1_internal.h"

/* Local v1.16: Home Assistant (BTHome fields in bthome_beacon.c, ring command 0x49). */
uint16_t cgd1_ha_alarm_count;
static uint8_t ha_button;
static uint8_t ha_ringing; /* v1.21: the sound now playing was asked by command 0x49, it is not an alarm */
uint8_t cgd1_ha_alarms_on(void)
{
	return !cgd1_state.config.alarms_all_off;
}
uint8_t cgd1_ha_button_waiting(void)
{
	return ha_button;
}
/* One button event per broadcast, then back to "none". */
uint8_t cgd1_ha_take_button(void)
{
	uint8_t b = ha_button;
	ha_button = 0;
	return b;
}

void cgd1_on_audio_started(void)

{
	cgd1_ble_stop_advertising();
	return;
}

void cgd1_on_audio_finished(void)

{

	cgd1_ble_set_binding_mode('\0');
	return;
}

static uint8_t unanswered; /* v1.40: times this alarm rang to its end; a press starts again */

void cgd1_key_stop(void)

{
	char mode;
	uint8_t waiting;

	if (ha_ringing)
	{
		/* v1.21: stop only the asked ring. The alarm code below would also move or
		 * cancel a real alarm that is waiting in snooze. */
		ha_ringing = 0;
		cgd1_ha_ring_forget();
		cgd1x_log(3, 1, 0);
		cgd1_sound_stop();
		cgd1_state.alarm_active = 0;
		cgd1_lcd_stop_label('\0', '\x03');
		if (cgd1_alarm_count_event_type1())
			cgd1_ui_show_snooze_wait();
		else
			cgd1_ui_show_clock();
		return;
	}
	mode = cgd1_audio_is_playing();
	if (mode == '\x01')
	{
		if (cgd1_state.alarm_active)
			cgd1x_log(3, 1, 0);
		unanswered = 0;
		cgd1_sound_stop();
		mode = cgd1_ble_get_binding_mode();
	}
	else
	{
		mode = cgd1_ble_get_binding_mode();
	}
	if (mode == '\x01')
	{
		cgd1_lcd_cancel_alarm_blink();
		cgd1_ble_set_binding_mode('\0');
	}
	cgd1_lcd_stop_label('\0', '\x03');
	mode = cgd1_ui_get_screen();
	if (mode == '\x02')
	{
		cgd1_alarm_finish_events('\x01');
		cgd1_alarm_clear_ringing_events();
		cgd1_alarm_snooze(-1);
		if (cgd1_state.next_mode == '\0')
		{
			waiting = cgd1_alarm_count_event_type1();
			if (waiting == '\0')
			{
				cgd1_ui_show_clock();
			}
			else
			{
				cgd1_ui_show_snooze_wait();
			}
		}
		else
		{
			cgd1_ui_show_next_alarm();
		}
	}
	return;
}

void cgd1_on_short_press(void)

{
	char screen;
	uint8_t waiting;
	int changed;
	uint32_t expired;

	ha_button = 1; /* BTHome: press */
	screen = cgd1_ui_get_screen();
	if (screen == '\x03')
	{
		cgd1_alarm_snooze(-1);
		changed = cgd1_alarm_stop_non_snoozable();
		if (changed == 0)
		{

		}
		else
		{
			cgd1_hw_alarm_saved();
			cgd1_alarm_refresh_icon();
			expired = cgd1_alarm_expire_entries();
			cgd1_hw_flush();
		}
		if (cgd1_state.next_mode == '\0')
		{
			waiting = cgd1_alarm_count_event_type1();
			if (waiting == '\0')
			{
				cgd1_ui_show_clock();
			}
			else
			{
				cgd1_ui_show_snooze_wait();
			}
		}
		else
		{
			cgd1_ui_show_next_alarm();
		}
	}

	if (cgd1_state.alarm_active == '\0')
	{

	}
	else
	{
		cgd1_state.alarm_active = '\0';
	}
	return;
}

void cgd1_key_cancel(char wake_light)
{
	if (wake_light)
	{
		cgd1_led_turn_on(0, cgd1_led_get_brightness());
	}
	cgd1_ui_show_clock();
	bool pending = cgd1_state.alarm_active || cgd1_alarm_count_event_type2() ||
		cgd1_alarm_count_event_type1();
	if (pending) {
		cgd1x_ended = wake_light;
		if (wake_light)
			cgd1x_log(22, 1, 0); /* v1.46: two clicks */
		uint32_t changed = cgd1_alarm_disable_active_slots(0);
		if (!cgd1_state.alarm_active)
			cgd1_ui_show_clock();
		if (changed) {
			cgd1_hw_alarm_saved();
			cgd1_alarm_refresh_icon();
			cgd1_alarm_expire_entries();
			cgd1_hw_flush();
		}
	}
	cgd1_state.alarm_active = 0;
}

void cgd1_on_hold_2_seconds(void)

{
	ha_button = 4; /* BTHome: long press */
	char binding;
	uint8_t waiting;

	if (cgd1_state.alarm_active == '\0')
	{
		binding = cgd1_ble_get_binding_mode();
	}
	else
	{
		waiting = cgd1_alarm_count_event_type2();
		if ((waiting == '\0') && (waiting = cgd1_alarm_count_event_type1(), waiting == '\0'))
		{
			cgd1_alarm_finish_events('\x01');
		}
		else
		{
			cgd1_alarm_finish_events('\x01');
			cgd1_alarm_clear_pending_events();
			cgd1_ui_show_clock();
			cgd1_hw_alarm_saved();
			cgd1_alarm_refresh_icon();
			cgd1_alarm_expire_entries();
		}
		cgd1_state.alarm_active = '\0';
		binding = cgd1_ble_get_binding_mode();
	}
	if (binding == '\0')
	{
		if (controller_state == '\b')
		{
			cgd1_disconnect(0x13);
			cgd1_ble_enqueue_deferred_callback(cgd1_binding_begin_with_blink);
		}
		else
		{
			cgd1_binding_begin_with_blink();
		}
	}
	else
	{
		binding = cgd1_ble_get_binding_mode();
		if (binding != '\0')
		{

		}
	}
	return;
}

void cgd1_on_hold_6_seconds(void)

{
	uint8_t enabled;

	cgd1_alarm_expire_entries();
	enabled = cgd1_alarm_valid_slot_count(cgd1_state.alarms.slots, 1);
	if (enabled != 0)
	{
		if (cgd1_state.config.alarms_all_off == 0)
		{
			cgd1_alarm_switch_all_off('\x01');
		}
		else
		{
			cgd1_alarm_switch_all_on('\x01');
		}
	}
	return;
}

void cgd1_on_press_sequence_finished(void)

{
	char screen;

	screen = cgd1_ui_get_screen();
	if (screen == '\x06')
	{
		cgd1_binding_clear_and_reboot();
	}
	return;
}

void cgd1_on_factory_reset(void)

{
	if (cgd1_state.inhibited == '\0')
	{
		if (controller_state == '\b')
		{
			cgd1_disconnect(0x13);
		}
		cgd1_ble_stop_advertising();
		cgd1_ui_show_all_segments_locked();
		cgd1_user_data_reset();
	}
	return;
}

uint8_t cgd1_timer_rings; /* v1.43: what rings now is a timer, v1.44: or an alarm without soft start (16): at full volume from the start */
void cgd1_on_alarm_triggered(uint32_t slot, char resumed)

{
	uint32_t index;

	index = slot & 0xff;
	cgd1_timer_rings = cgd1_state.alarms.slots[index].flags_raw & 18;
	cgd1_ha_alarm_count++;
	if (ha_ringing)
	{
		/* v1.21: a real alarm takes over; it must not end with the short asked ring. */
		ha_ringing = 0;
		cgd1_ha_ring_forget();
		if (cgd1_state.alarm_active)
		{
			cgd1_sound_stop();
			cgd1_state.alarm_active = 0;
		}
	}
	cgd1x_setting_cancel();
	cgd1x_log(2, index, resumed);
	if (resumed != 2)
		unanswered = 0;

	if (cgd1_state.alarms.slots[index].enabled == '\x01')
	{
		if ((resumed == '\0') && ((cgd1_state.alarms.slots[index].flags_raw & 1) == 0))
		{
			cgd1_ui_show_non_snoozable_alarm();
		}
		else
		{
			cgd1_ui_show_snoozable_alarm();
		}
	}
	if (controller_state == '\b')
	{
		cgd1_disconnect(0x13);
		cgd1_ble_enqueue_deferred_callback(cgd1_alarm_start_sound_and_light);
	}
	else
	{
		cgd1_alarm_start_sound_and_light();
	}
	return;
}

/* Local v1.16: ring like an alarm on request (Home Assistant). Stops with the button or after
 * [minutes]; the radio is quiet while it rings, so it can't be stopped over Bluetooth. */
int cgd1_ha_ring(void)
{
	if (cgd1_state.alarm_active || cgd1_audio_is_playing() == 1)
		return 0;
	ha_ringing = 1;
	cgd1_ha_alarm_count++;
	cgd1x_setting_cancel();
	cgd1x_log(20, 0, 0);
	cgd1_ui_show_non_snoozable_alarm();
	if (controller_state == '\b')
	{
		cgd1_disconnect(0x13);
		cgd1_ble_enqueue_deferred_callback(cgd1_alarm_start_sound_and_light);
	}
	else
	{
		cgd1_alarm_start_sound_and_light();
	}
	return 1;
}

void cgd1_on_alarm_finished(void)

{
	uint8_t waiting;

	ha_ringing = 0;
	if (cgd1_state.alarm_active != '\0')
	{
		cgd1x_log(3, 2, unanswered);
		/* v1.40: nobody pressed. An alarm with snooze waits and rings again, counted from now, 3 times
		 * (as JBL and Mudita clocks do) or as many as chosen; one without snooze ends. */
		uint8_t again = unanswered < cgd1x_snooze_times();
		if (again)
		{
			unanswered++;
			cgd1_alarm_snooze(-1);
		}
		cgd1_alarm_finish_events(again);

		cgd1_state.alarm_active = '\0';
	}
	waiting = cgd1_alarm_count_event_type1();
	if (waiting == '\0')
	{
		cgd1_ui_show_clock();
	}
	else
	{
		cgd1_ui_show_snooze_wait();
	}
	return;
}

void cgd1_on_ble_connected(void)

{

	cgd1_lcd_activity_blink_start();
	return;
}

void cgd1_binding_end(void)

{
	cgd1_ble_set_binding_mode('\0');
	cgd1_state.binding_complete = 0;
	return;
}

/* Local hold/click additions (see cgd1_extra.c):
 *   hold 2..6 s, release:  pairing (Bluetooth on) / stop a ringing alarm at 2 s
 *   hold 6..10 s, release: all alarms on/off   (preview shown at 6 s)
 *   hold 10..20 s, release: Bluetooth on/off   (preview shown at 10 s)
 *   hold 20 s:             factory reset, unchanged
 *   2 clicks:              nothing (v10: the ringtone sample moved to the app)
 *   3 clicks + hold 1 s:   set alarm 1;  5 clicks + hold 1 s: set date/time
 * Ticks are 30 ms: 33 = 1 s, 61 = 1.8 s, 200 = 6 s, 333 = 10 s, 666 = 20 s. */
static uint8_t hold_10_seconds_seen, hold_alarm_stopped;

static void button_reset_sequence(void)
{
	struct cgd1_button_state *button = &cgd1_state.button;
	button->scanning = 0;
	button->first_press_seen = 0;
	button->counted_presses = 0;
	button->press_count = 0;
	button->short_press_seen = 0;
	button->hold_20_seconds_seen = 0;
	button->hold_6_seconds_seen = 0;
	button->hold_2_seconds_seen = 0;
	button->multi_press_seen = 0;
	button->pressed_ticks = 0;
	button->released_ticks = 0;
	button->scan_pending = 0;
	button->wakeup_pending = 0;
	hold_10_seconds_seen = 0;
	hold_alarm_stopped = 0;
	cgd1_power_unlock(5);
}

void cgd1b_button_resume(void)
{
	button_reset_sequence();
	cgd1_state.button.previous_level = 1;
	cgd1_state.button.previous_sample = 1;
	cgd1_key_irq_rearm();
}

static void hold_2_seconds_alarm_stop(void)
{
	ha_button = 4; /* BTHome: long press (v1.21: was set in a function nothing calls) */
	/* Still sounding = the button was already down when the alarm began (a new press silences
	 * it at once): that hold was not meant for this alarm, so it goes on ringing. */
	if (cgd1_audio_is_playing())
		return;
	/* v1.22: also while an alarm waits in snooze (owner report): a hold ends it for good. Not when
	 * this same press only silenced another sound (asked ring, ringtone sample). */
	if (cgd1_state.alarm_active == '\0'
		&& (!cgd1_alarm_count_event_type1() || cgd1_app_press_stopped_audio()))
		return;
	/* v1.22: the first ring of an alarm with snooze was left out here. It stayed on, with its
	 * icon, never rang again and blocked later alarms without snooze (owner log 27.12 20:40). */
	cgd1_alarm_end_active(0);
	cgd1x_log(22, 0, 0);
	cgd1_state.next_mode = 0; /* looked up again right after this, without the alarm just ended */
	cgd1_ui_show_clock();
	cgd1_state.alarm_active = '\0';
	hold_alarm_stopped = 1;
	cgd1x_ended = 1;
}

static __attribute__((unused)) void release_2_seconds_pairing(void)
{
	if (cgd1x_ble_blocked()) {
		cgd1x_bluetooth_is_off_hint();
		return;
	}
	if (cgd1_ble_get_binding_mode() == '\0')
	{
		if (controller_state == '\b')
		{
			cgd1_disconnect(0x13);
			cgd1_ble_enqueue_deferred_callback(cgd1_binding_begin_with_blink);
		}
		else
		{
			cgd1_binding_begin_with_blink();
		}
	}
}

uint32_t cgd1_button_update_state(uint8_t level)
{
	struct cgd1_button_state *button = &cgd1_state.button;
	button->level = level;
	if (!level) {
		if (button->previous_level == 1) {
			cgd1_led_turn_on(0, cgd1_led_get_brightness());
			if (!button->first_press_seen) {
				button->first_press_seen = 1;
				button->press_count = 1;
				cgd1_key_first_press();
			} else if (button->released_ticks < 50) {
				button->press_count++;
			}
			button->pressed_ticks = 0;
		}
	} else if (!button->previous_level && level == 1) {
		button->released_ticks = 0;
	}
	if (button->counted_presses + 1 < button->press_count) {
		button->counted_presses = button->press_count;
		if (button->counted_presses > 1)
			button->multi_press_seen = 1;
	}
	/* 3 clicks + hold / 5 clicks + hold: enter a setting mode. */
	if (!button->level && button->pressed_ticks == 33
		&& (button->press_count == 4 || button->press_count == 6)) {
		uint8_t mode = button->press_count == 4 ? 1 : 2;
		button_reset_sequence();
		cgd1x_setting_enter(mode);
		if (cgd1x_setting_active())
			return 255;
		cgd1b_button_resume();
		return 255;
	}
	if (button->level == 1 && button->released_ticks > 50 && button->press_count == 1) {
		button->short_press_seen = 1;
		cgd1_on_short_press();
	}
	bool released_hold = false;
	/* v1.44: also a hold right after the click that silenced the alarm (as the original firmware) */
	if (button->press_count <= 2 && (uint32_t)(button->pressed_ticks - 61) < 205) {
		if (!button->hold_2_seconds_seen) {
			hold_2_seconds_alarm_stop();
			button->hold_2_seconds_seen = 1;
		}
		if (button->level == 1) {
			button->short_press_seen = 1;
			released_hold = true;
		}
	}
	if (released_hold || button->level == 1) {
		if (cgd1_state.next_mode)
			cgd1_alarm_show_next(0);
	} else if (!button->level && button->press_count == 1
		&& button->pressed_ticks >= 34 && button->pressed_ticks <= 65) {
		/* Waiting in snooze: keep that screen until the hold ends it, not the snooze time. */
		if (!cgd1_state.config.alarms_all_off && cgd1_rtc_initialization_ready()
			&& (cgd1_state.next_mode || !cgd1_alarm_count_event_type1() || cgd1_app_press_stopped_audio()))
			cgd1_alarm_show_next(1);
	}
	if (!button->level && button->press_count == 1 && button->pressed_ticks > 199) {
		if (!button->hold_6_seconds_seen) {
			button->hold_6_seconds_seen = 1;
			/* v1.22: a hold that stopped an alarm never switches all alarms off (owner log 20:37). */
			if (!hold_alarm_stopped)
				cgd1x_hold_6_reached();
		}
		if (button->pressed_ticks >= 333 && !hold_10_seconds_seen) {
			hold_10_seconds_seen = 1;
			cgd1x_hold_10_reached();
		}
		if (button->pressed_ticks >= 666 && !button->hold_20_seconds_seen) {
			button->hold_20_seconds_seen = 1;
			if (!button->short_press_seen) {
				button->short_press_seen = 1;
				cgd1x_clear_overlay();
				cgd1x_log(10, 0, 0);
				cgd1_on_factory_reset();
			}
		}
	}
	if (button->level == 1 && (button->short_press_seen || button->hold_6_seconds_seen ||
		button->hold_20_seconds_seen || button->released_ticks >= 57)) {
		/* Actions decided on release. */
		if (button->press_count == 1) {
			if (button->hold_20_seconds_seen) {
				/* factory reset already started */
			} else if (hold_10_seconds_seen) {
				cgd1x_release_10();
			} else if (button->hold_6_seconds_seen && !hold_alarm_stopped) {
				cgd1x_release_6();
			}
			/* v1.20: letting go at 2-6 s does nothing (it started Qingping's pairing mode, and with
			 * Bluetooth off showed "bt OF" right after the next-alarm view, owner report). */
		} else if (button->press_count == 2 && button->pressed_ticks < 33) {
			cgd1_key_double_press();
		}
		cgd1_on_press_sequence_finished();
		button_reset_sequence();
		cgd1_key_irq_rearm();
		return 255;
	}
	if (!button->level)
		button->pressed_ticks++;
	else
		button->released_ticks++;
	button->previous_level = button->level;
	return 0;
}

void cgd1_button_debounce_poll(void)

{
	uint8_t pins;

	if (cgd1_state.button.scanning != '\0')
	{
		pins = (cgd1_hw_button() ? 2 : 0);
		cgd1_state.button.sampled_level = pins & 2;
		if ((pins & 2) == 0)
		{
			if (cgd1_state.button.previous_sample == 0)
			{
				cgd1_button_update_state('\0');
				cgd1_state.button.previous_sample = cgd1_state.button.sampled_level;
			}
			else
			{
				cgd1_state.button.previous_sample = 0;
			}
		}
		else
		{
			cgd1_state.button.sampled_level = 1;
			if (cgd1_state.button.previous_sample == 1)
			{
				cgd1_button_update_state('\x01');
				cgd1_state.button.previous_sample = cgd1_state.button.sampled_level;
			}
			else
			{
				cgd1_state.button.previous_sample = 1;
			}
		}
	}
	return;
}

void cgd1_button_wakeup_irq(char forced)

{
	uint8_t pins;
	int pending;

	pending = cgd1_hw_irq_source();
	if ((((pending << 0xd < 0) || (forced != '\0')) &&
		 (cgd1_key_irq_mask(), cgd1_state.inhibited == '\0')) &&
		(cgd1_state.shutdown == '\0'))
	{
		pins = 0;
		cgd1_key_irq_mask();
		if (forced != '\0')
		{
			cgd1_i2c_initialize();
		}
		cgd1_state.button.wakeup_pending = 1;
	}
	return;
}

void cgd1_button_begin_scan(void)

{
	cgd1_state.button.wakeup_pending = 0;
	cgd1_power_lock(5);
	cgd1_state.button.scanning = 1;
	cgd1_state.button.previous_level = 1;
	cgd1_state.button.counted_presses = 0;
	cgd1_button_update_state('\0');
	cgd1_state.button.scan_pending = 1;
	cgd1_state.button.short_press_seen = 0;
	cgd1_state.button.hold_2_seconds_seen = 0;
	cgd1_state.button.multi_press_seen = 0;
	cgd1_state.button.scan_timestamp = cgd1_hw_tick();
	return;
}

void cgd1_button_scan_task(void)

{
	int tick;

	tick = cgd1_hw_tick();
	if (480000 < (uint32_t)(tick - cgd1_state.button.scan_timestamp))
	{
		cgd1_state.button.scan_timestamp = cgd1_hw_tick();
		cgd1_button_debounce_poll();
	}
	return;
}

