#include "cgd1/cgd1_internal.h"

static uint32_t active_event_count(void);

uint32_t cgd1_alarm_remove_events(uint8_t slot)
{
	uint32_t changed = 0;

	for (unsigned int i = 0; i < 16; i++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[i];

		if (event->slot == slot)
		{
			event->enabled = 0;
			event->slot = 0;
			event->timestamp = 0;
			event->event_type = 0;
			changed = 1;
		}
	}
	return changed;
}
uint8_t cgd1_alarm_count_event_type1(void)
{
	uint8_t count = 0;

	for (unsigned int i = 0; i < 16; i++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[i];

		if (event->enabled == 1 && event->event_type == 1)
		{
			count++;
		}
	}
	return count;
}
uint8_t cgd1_alarm_count_event_type2(void)
{
	uint8_t count = 0;

	for (unsigned int i = 0; i < 16; i++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[i];

		if (event->enabled == 1 && event->event_type == 2)
		{
			count++;
		}
	}
	return count;
}
uint8_t cgd1_alarm_count_snoozable_ringing(void)
{
	uint8_t count = 0;

	for (unsigned int i = 0; i < 16; i++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[i];

		if (event->enabled != 1 || event->event_type != 0)
		{
			continue;
		}
		
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];

		if (slot->enabled == 1 && (slot->flags_raw & 1) != 0)
		{
			count++;
		}
	}
	return count;
}
uint32_t cgd1_alarm_clear_pending_events(void)
{
	uint32_t changed = 0;

	for (unsigned int i = 0; i < 16; i++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[i];

		if (event->enabled != 1 || (uint8_t)(event->event_type - 1) >= 2)
		{
			continue;
		}
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];

		if (slot->enabled != 1)
		{
			continue;
		}
		event->enabled = 0;
		if (slot->repeat_raw == 0)
		{
			slot->enabled = 0;
			changed = 1;
		}
	}
	return changed;
}

void cgd1_alarm_refresh_icon(void)
{
	bool has_alarm = !cgd1_state.config.alarms_all_off &&
		(cgd1_alarm_valid_slot_count(cgd1_state.alarms.slots, 1) || active_event_count());
	cgd1_lcd_set_bell(has_alarm);
}

uint32_t cgd1_alarm_expire_entries(void)
{
	uint32_t index;
	if (cgd1_board_uses_at8372() && cgd1_state.rtc_init_retries != 0)
	{
		return 0;
	}
	uint32_t now = cgd1_app_epoch();
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index];
		/* v1.21: one minute of grace, so an alarm whose minute has just begun is not
		 * switched off before it is checked. */
		if (slot->repeat_raw != 0 || slot->enabled != 1 || slot->timestamp + 60u + cgd1_dst_gap * 60u >= now)
		{
			continue;
		}
		bool matching_event_seen = false; /* v1.22: per alarm; one waiting alarm kept all the later ones on */
		if ((slot->flags_raw & 1) != 0)
		{
			if (active_event_count() != 0)
			{
				uint32_t event_index;
				for (event_index = 0; event_index < 16; event_index++)
				{
					volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[event_index];
					if (event->enabled == 1 && event->slot == index)
					{
						matching_event_seen = true;
					}
				}
			}
			if (matching_event_seen)
			{
				continue;
			}

		}
		slot->enabled = 0;

		cgd1_hw_alarm_saved();
		cgd1_alarm_refresh_icon();
		cgd1_hw_flush();
		return 1;
	}
	return 0;
}
uint32_t cgd1_alarm_disable_slot(int16_t slot)
{
	if (slot < 0)
	{

		return 0;
	}
	cgd1_state.alarms.slots[(uint8_t)slot].enabled = 0;
	cgd1_alarm_remove_events(slot);

	cgd1_hw_alarm_saved();
	return 1;
}

/* v1.22: ends every alarm that rings or waits in snooze; one-time alarms are switched off.
 * ringing_only leaves the waiting ones alone. */
uint32_t cgd1_alarm_end_active(char ringing_only)
{
	uint32_t index, ended = 0;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->enabled != 1 || (ringing_only && event->event_type == CGD1_ALARM_SNOOZED))
		{
			continue;
		}
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];
		event->enabled = 0;
		if (slot->repeat_raw == 0)
		{
			slot->enabled = 0;
		}
		ended++;
	}
	if (ended)
	{
		cgd1_hw_alarm_saved();
		cgd1_alarm_refresh_icon();
		cgd1_hw_flush();
	}
	return ended;
}

uint32_t cgd1_alarm_finish_events(char preserve_snoozable)
{
	uint32_t result = cgd1_alarm_stop_events(preserve_snoozable);
	if (active_event_count() == 0 && cgd1_state.next_mode == 0)
	{
		cgd1_ui_show_clock();
	}
	if (result != 0)
	{
		if (result == 1)
		{
			cgd1_hw_alarm_saved();
		}
		cgd1_alarm_refresh_icon();
		cgd1_alarm_expire_entries();
	}
	return 1;
}

void cgd1_alarm_switch_all_off(char persist)
{
	memset((void *)cgd1_state.alarms.events, 0, sizeof(cgd1_state.alarms.events));
	if (cgd1_ui_get_screen() != 6)
	{
		cgd1_lcd_set_bell(0);
	}
	if (cgd1_state.next_mode == 0)
	{
		cgd1_ui_show_clock();
	}
	else
	{
		cgd1_ui_show_next_alarm();
	}
	cgd1_state.config.alarms_all_off = 1;
	if (persist != 0)
	{
		cgd1_hw_master_saved(!cgd1_state.config.alarms_all_off);
	}
	cgd1_hw_flush();

}
void cgd1_alarm_switch_all_on(char persist)
{
	memset((void *)cgd1_state.alarms.events, 0, sizeof(cgd1_state.alarms.events));
	if (cgd1_state.next_mode == 0)
	{
		cgd1_ui_show_clock();
	}
	else
	{
		cgd1_ui_show_next_alarm();
	}
	cgd1_state.config.alarms_all_off = 0;
	if (persist != 0)
	{
		cgd1_hw_master_saved(!cgd1_state.config.alarms_all_off);
	}
	if (cgd1_alarm_expire_entries() == 0)
	{
		cgd1_hw_flush();
	}
	if (cgd1_alarm_valid_slot_count((struct cgd1_alarm_slot *)cgd1_state.alarms.slots, 1) == 0)
	{
		cgd1_lcd_set_bell(0);

	}
	else
	{

		cgd1_lcd_set_bell(1);
	}
}


static uint8_t skips(volatile struct cgd1_alarm_slot *slot, uint32_t at);
/* v1.42: written new. The minute after now in which something rings next: every alarm that is on (weekly
 * ones look 7 days ahead, a one-time one has its date) and every waiting snooze. The old one went day by
 * day with a list for each and skipped an alarm at 00:00. */
bool cgd1_alarm_get_next(uint8_t *output, uint32_t epoch, uint32_t day_offset)
{
	uint32_t best = UINT32_MAX, index;
	struct cgd1_calendar c;
	(void)day_offset;
	for (index = 0; index < 32; index++)
	{
		uint32_t at;
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index & 15];
		if (index >= 16)
		{
			volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index & 15];
			if (event->enabled != 1 || cgd1_state.alarms.slots[event->slot].enabled != 1)
			{
				continue;
			}
			at = event->timestamp;
		}
		else
		{
			if (slot->enabled != 1 || slot->hour >= 24 || slot->minute >= 60)
			{
				continue;
			}
			at = slot->timestamp;
			if (slot->repeat_raw != 0 || at == 0)
			{
				uint32_t day = epoch / 86400u, last = day + 14; /* one may be skipped */
				do
				{
					at = day * 86400u + slot->hour * 3600u + slot->minute * 60u;
					if (at > epoch && !skips(slot, at) && (slot->repeat_raw == 0 || ((slot->repeat_raw >> ((day + 3) % 7)) & 1)))
					{
						break; /* 1 Jan 1970 was a Thursday, bit 0 is Monday */
					}
					at = 0;
				} while (day++ != last);
			}
		}
		if (at / 60 > epoch / 60 && at < best)
		{
			best = at;
		}
	}
	cgd1_epoch_to_calendar(best == UINT32_MAX ? epoch : best, &c);
	cgd1_calendar_to_rtc(&c, (struct cgd1_rtc_time *)output);
	((struct cgd1_rtc_time *)output)->second = 0;
	return best != UINT32_MAX;
}

void cgd1_alarm_show_next(char mode)
{
	uint8_t requested = (uint8_t)mode;
	uint8_t previous = cgd1_state.next_mode;
	uint32_t now;

	if (requested == previous)
	{
		if (cgd1_state.next_valid != 0)
		{
			cgd1_lcd_show_datetime(*(&cgd1_state.next_alarm), cgd1_state.config.chinese_language, cgd1_state.config.hour_system_24);
			cgd1_ui_show_next_alarm();
		}
		return;
	}
	if (requested == 1 && previous == 0)
	{
		cgd1_state.next_valid = previous;
		memset((&cgd1_state.next_alarm), 0, sizeof(*(&cgd1_state.next_alarm)));
	}
	else if (requested == 0 && previous == 1)
	{
		cgd1_lcd_colon_blink_enable();
	}
	cgd1_state.next_mode = requested;

	if (requested == 0)
	{
		if (cgd1_alarm_count_event_type1() == 0)
		{
			cgd1_ui_show_clock();
		}
		else
		{
			cgd1_ui_show_snooze_wait();
		}
		cgd1_display_flush();
		return;
	}
	now = cgd1_app_epoch();
	if (cgd1_alarm_get_next((uint8_t *)(&cgd1_state.next_alarm), now, 0))
	{
		cgd1_lcd_colon_blink_disable();

		cgd1_state.next_valid = 1;
	}
	else
	{

		cgd1_state.next_valid = 0;
	}
}

static uint32_t active_event_count(void)
{
	uint32_t index;
	uint32_t count = 0;
	for (index = 0; index < 16; index++)
	{
		count += cgd1_state.alarms.events[index].enabled == 1;
	}
	return count;
}

uint32_t cgd1_alarm_add_event(char slot, uint8_t event_type)
{
	uint32_t index;
	uint32_t free_index = 255;
	uint32_t selected = 255;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->enabled != 1)
		{
			free_index = index;
		}
		if (event->slot == (uint8_t)slot)
		{
			selected = index;
			break;
		}
	}
	if (selected == 255)
	{
		selected = free_index;
	}
	volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[selected];
	event->slot = slot;
	event->event_type = event_type;
	event->enabled = 1;
	event->timestamp = 0;
	return 0;
}

uint8_t cgd1_alarm_valid_slot_count(struct cgd1_alarm_slot *filter_slots, uint8_t enabled_only)
{
	uint32_t index;
	uint8_t count = 0;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index];
		if (slot->enabled != 255 && slot->hour < 24 && slot->minute < 60 &&
			(enabled_only == 0 || filter_slots[index].enabled == 1))
		{
			count++;
		}
	}
	return count;
}

static __attribute__((noinline)) bool snoozable_active(void)
{
	return cgd1_alarm_count_snoozable_ringing() != 0 || cgd1_alarm_count_event_type2() != 0;
}
static __attribute__((noinline)) void start_slot(uint32_t index)
{
	volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index];
	if ((slot->flags_raw & 1) == 0 && snoozable_active())
	{
		if (slot->repeat_raw == 0)
		{
			cgd1_alarm_disable_slot(index);
		}
		return;
	}
	cgd1_alarm_add_event(index, CGD1_ALARM_RINGING);
	cgd1_on_alarm_triggered(index, snoozable_active());
}
/* v1.42: timers ring to the second, also while all alarms are off. Called about once a second; what
 * was missed (another screen open, the change to summer time, a restart) rings at the next call. */
static uint32_t timers_seen;
void cgd1_alarm_timers(uint32_t now)
{
	uint32_t index, seen = timers_seen;
	timers_seen = now;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index];
		if (slot->enabled == 1 && (slot->flags_raw & 2) && seen < slot->timestamp
			&& now - slot->timestamp < 3700u)
		{
			start_slot(index);
		}
	}
}

/* v1.43: seconds until the timer rings, 0 = none is running */
uint32_t cgd1_alarm_timer_left(void)
{
	uint32_t index, now = cgd1_app_epoch(), best = 0;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index];
		uint32_t left = slot->timestamp - now;
		if (slot->enabled == 1 && (slot->flags_raw & 2) && left - 1 < 86400u && (!best || left < best))
		{
			best = left;
		}
	}
	return best;
}

/* v1.43: "skip next" is kept in a repeating alarm's timestamp as the minute it must not ring in, plus 30
 * seconds; the last time it rang is kept there as a whole minute. */
static __attribute__((noinline)) uint8_t skips(volatile struct cgd1_alarm_slot *slot, uint32_t at)
{
	return slot->repeat_raw != 0 && slot->timestamp / 60u == at / 60u && slot->timestamp % 60u == 30;
}

void cgd1_alarm_evaluate_minute(struct cgd1_rtc_time *now)
{
	uint32_t index;
	uint32_t eligible = 0;
	if (cgd1_board_uses_at8372())
	{
		if (cgd1_state.rtc_init_retries == 1)
		{
			cgd1_alarm_expire_entries();
		}
		else if (cgd1_state.rtc_init_retries > 1)
		{
			return;
		}
	}
	if (cgd1_state.minute == now->minute)
	{
		if (cgd1_state.minute_repeated != 0)
		{
			return;
		}
	}
	else
	{
		cgd1_state.minute_repeated = 0;
		cgd1_state.minute = now->minute;
	}
	/* v1.22: nothing rings now, so an event still marked as ringing is a leftover. It blocked
	 * every later alarm without snooze (and switched one-time ones off unheard). */
	if (!cgd1_state.alarm_active && !cgd1_audio_is_playing())
	{
		cgd1_alarm_end_active(1);
		cgd1_alarm_expire_entries(); /* a one-time alarm whose time has passed shows as off */
	}
	if (cgd1_state.config.alarms_all_off)
	{
		cgd1_lcd_set_bell(0);
		return;
	}
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[index];
		if (slot->enabled != 1 || slot->hour >= 24 || slot->minute >= 60)
		{
			continue;
		}
		eligible++;
		if (slot->flags_raw & 2)
			continue; /* a timer: cgd1_alarm_timers */
		uint32_t weekday = cgd1_weekday_monday_one(now->weekday);
		if (slot->repeat_raw != 0 && ((slot->repeat_raw >> (weekday - 1)) & 1u) == 0)
		{
			continue;
		}
		/* v1.33: right after the change to summer time also the minutes that were skipped */
		uint32_t late = (uint32_t)(now->hour * 60 + now->minute) - (uint32_t)(slot->hour * 60 + slot->minute);
		if (late != 0 && late >= cgd1_dst_gap)
		{
			continue;
		}
		if (skips(slot, cgd1_app_epoch()))
		{
			cgd1x_log(2, index, 3);
			continue;
		}
		if (slot->repeat_raw != 0 && slot->timestamp / 60u == (uint32_t)cgd1_app_epoch() / 60u
			&& slot->timestamp / 60u <= cgd1_dst_again)
		{
			continue; /* rang the first time this hour came */
		}
		/* local: a one-time alarm rings only on the date it was set for (app may set a later date) */
		if (slot->repeat_raw == 0 && slot->timestamp != 0 && cgd1_app_epoch() + 59u < slot->timestamp)
		{
			continue;
		}
		if (slot->repeat_raw != 0 && slot->timestamp < cgd1_app_epoch()) /* v1.44: later = a skip still to come, kept */
		{
			slot->timestamp = cgd1_app_epoch() / 60u * 60u;
		}
		start_slot(index);
	}
	if (active_event_count() != 0)
	{
		for (index = 0; index < 16; index++)
		{
			volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
			if (event->enabled != 1 || event->event_type != CGD1_ALARM_SNOOZED)
			{
				continue;
			}
			eligible++;
			struct cgd1_calendar scheduled;
			cgd1_epoch_to_calendar(event->timestamp, &scheduled);
			if (now->hour == scheduled.hour && now->minute == scheduled.minute)
			{
				uint32_t candidate;
				for (candidate = 0; candidate < 16; candidate++)
				{
					if (cgd1_state.alarms.events[candidate].slot == event->slot)
					{
						cgd1_state.alarms.events[candidate].event_type = CGD1_ALARM_RINGING_AFTER_SNOOZE;
						break;
					}
				}
				cgd1_on_alarm_triggered(event->slot, 2); /* 2 = again after snooze, for the log */
			}
		}
	}
	cgd1_lcd_set_bell(eligible != 0);
}

void cgd1_alarm_clear_ringing_events(void)
{
	uint32_t index;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->event_type == CGD1_ALARM_RINGING ||
			event->event_type == CGD1_ALARM_RINGING_AFTER_SNOOZE)
		{
			event->enabled = 0;
		}
	}
}
static bool snooze_event(volatile struct cgd1_alarm_event *event)
{
	volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];
	uint32_t now = cgd1_app_epoch();
	if (event->event_type == CGD1_ALARM_SNOOZED)
		return false; /* v1.21: already waiting; another alarm's button press must not move it */
	if (now)
	{
		/* v1.21: count from the press, not from the alarm time. An alarm rings up to 10 min:
		 * pressed after 6 min with a 5 min snooze, the old time was already past and the
		 * alarm never came back. Whole minutes, at least 30 s away. */
		uint32_t at = (now + cgd1x_snooze_seconds()) / 60u * 60u;
		if (at < now + 30u)
			at += 60u;
		event->timestamp = at;
		event->event_type = CGD1_ALARM_SNOOZED;
		cgd1_ui_show_snooze_wait();
		return true;
	}
	if (event->timestamp == 0)
	{
		event->timestamp = slot->timestamp;
		if (event->timestamp == 0)
		{

			return false;
		}
	}

	event->timestamp += cgd1x_snooze_seconds(); /* app setting, default 10 min */
	event->event_type = CGD1_ALARM_SNOOZED;
	cgd1_ui_show_snooze_wait();
	return true;
}

void cgd1_alarm_snooze(int16_t selection)
{
	uint32_t index;
	if (cgd1_state.config.alarms_all_off != 0)
	{

		return;
	}
	if (selection < 0)
	{
		for (index = 0; index < 16; index++)
		{
			volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
			volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];
			if (event->enabled == 1 && (slot->flags_raw & 1) != 0 && slot->enabled == 1)
			{
				snooze_event(event);
			}
		}
		return;
	}
	if (cgd1_state.alarms.events[(uint32_t)selection].enabled != 1)
	{

		return;
	}
	uint8_t slot_index = (uint8_t)selection;
	if ((cgd1_state.alarms.slots[slot_index].flags_raw & 1) == 0)
	{

		return;
	}
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->slot == slot_index && event->enabled == 1)
		{
			snooze_event(event);
			return;
		}
	}

}

uint32_t cgd1_alarm_stop_non_snoozable(void)
{
	uint32_t index;
	uint32_t changed = 0;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->enabled != 1 || event->event_type != CGD1_ALARM_RINGING)
		{
			continue;
		}
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];
		if (slot->enabled == 1 && (slot->flags_raw & 1) == 0)
		{
			event->enabled = 0;
			if (slot->repeat_raw == 0)
			{
				slot->enabled = 0;
				changed = 1;
			}
		}
	}
	return changed;
}

uint32_t cgd1_alarm_stop_events(char preserve_snoozable)
{
	uint32_t index;
	uint32_t result = 0;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->enabled != 1 || (event->event_type != 0 && event->event_type != 2))
		{
			continue;
		}
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];
		if (slot->enabled != 1 || (preserve_snoozable != 0 && (slot->flags_raw & 1) != 0))
		{
			continue;
		}
		event->enabled = 0;
		if (slot->repeat_raw == 0)
		{
			slot->enabled = 0;
			result = 1;
		}
		else
		{
			result = 2;
		}
	}
	return result;
}

uint32_t cgd1_alarm_disable_active_slots(char non_snoozable_only)
{
	uint32_t index;
	uint32_t changed = 0;
	for (index = 0; index < 16; index++)
	{
		volatile struct cgd1_alarm_event *event = &cgd1_state.alarms.events[index];
		if (event->enabled != 1)
		{
			continue;
		}
		volatile struct cgd1_alarm_slot *slot = &cgd1_state.alarms.slots[event->slot];
		if (slot->enabled != 1)
		{
			continue;
		}
		if (non_snoozable_only != 0)
		{
			if ((slot->flags_raw & 1) != 0 || slot->repeat_raw != 0)
			{
				continue;
			}
		}
		else if (slot->repeat_raw != 0)
		{
			if ((slot->flags_raw & 1) != 0)
			{

				event->enabled = 0;
			}
			continue;
		}
		event->enabled = 0;
		slot->enabled = 0;
		changed = 1;
	}
	return changed;
}

