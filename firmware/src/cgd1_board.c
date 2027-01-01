/* CGD1 integration. Hardware evidence and protocol: docs/CGD1.md. */
#ifdef CGD1_HOST_TEST
#include "../tests/cgd1_mock.h"
#else
#include "tl_common.h"
#include "app_config.h"
#include "drivers.h"
#include "stack/ble/ble.h"
#include "app.h"
#include "ble.h"
#include "lcd.h"
#include "rtc.h"
#include "i2c.h"
#include "flash_eep.h"
#include "sensor.h"
#endif
#if DEVICE_TYPE == DEVICE_CGD1
#include "cgd1/cgd1.h"
#include "cgd1/cgd1_audio.h"
#include "cgd1/cgd1_beep.h"
#include "cgd1/cgd1_app.h"
void cgd1x_log(unsigned char type, unsigned char a, unsigned char b);
#include "cgd1_board.h"

#define CFG_ID 0x60
#define ALARM_ID 0x70
#define NAME_ID 0x64 /* ringtone names, 2 records */
#define PIN_ID 0x66 /* local v1.21: connection PIN */
#include "cgd1_pin.h"
static struct cgd1_pin pin;
static u32 pin_tick;
static struct cgd1_pin_link pin_link;
/* micro-ecc (P-256), part of the Bluetooth library */
extern void uECC_set_rng(int (*rng)(u8 *, unsigned));
extern u8 uECC_make_key(u8 *pub, u8 *priv);
extern u8 uECC_shared_secret(const u8 *pub, const u8 *priv, u8 *secret);
static int pin_rng(u8 *d, unsigned n)
{
	generateRandomNum(n, d);
	return 1;
}

#define RING_SIZE 4096
#define NOR_TIMEOUT_US 3000000
#define CGD1_AUDIO_PWM_PERIOD (CLOCK_SYS_CLOCK_HZ / 16000)

/* Factory records occupy SPI sectors 0..0x5fff. PVVX transport metadata
 * remains in emulated EEPROM; both audio slots follow the reserved sectors. */
struct settings {
	u8 version, brightness, volume, language;
	s16 time_reserved; /* Zero: time follows the native PVVX local-time convention. */
	u8 slot, reserved;
	u32 length, crc;
};
struct alarm {
	u8 enabled, hour, minute, days, snooze;
	u32 once_at; /* Persistent calendar occurrence; original record also stores this. */
};
#define COLD __attribute__((noinline, optimize("Os")))
/* v1.41: 2 = a timer: no snooze, and it rings although all alarms are off. Kept as 10 (snooze), 2 or 0.
 * v1.44: + 16 = without soft start. */
static u8 snooze_flag(u8 stored)
{
	return stored & 8 ? (stored & 16) + 1 : stored;
}
static u8 snooze_kept(u8 flag)
{
	return flag & 1 ? flag + 9 : flag;
}
static COLD void alarm_import(unsigned index, const struct alarm *stored)
{
	struct cgd1_app_alarm a;
	a.enabled = stored->enabled;
	a.hour = stored->hour;
	a.minute = stored->minute;
	a.days = stored->days;
	a.snooze = snooze_flag(stored->snooze);
	a.timestamp = stored->once_at;
	cgd1_app_alarm_set(index, &a);
}

static COLD void alarm_export(unsigned index, struct alarm *stored)
{
	struct cgd1_app_alarm a;
	cgd1_app_alarm_get(index, &a);
	memset(stored, 0, sizeof(*stored));
	stored->enabled = a.enabled;
	stored->hour = a.hour;
	stored->minute = a.minute;
	stored->days = a.days;
	stored->snooze = snooze_kept(a.snooze);
	stored->once_at = a.timestamp;
}

static void settings_store(void);
static void settings_load(void);
/* v1.39: pairing on the original firmware writes its login key to KEY_SECTOR (its code, 0xfb64):
 * inside a long sound in slot 0. A copy of those 4 KB is kept in front of the history. */
#define KEY_SECTOR 0x4b000ul
#define KEY_OFFSET (KEY_SECTOR - 0x6000ul)
#define SPARE (spi_capacity - HIST_BYTES - 4096)
static int copy_sector(u32 from, u32 to, unsigned bytes);
static void key_sector_repair(void);
static u8 ring_note; /* for the log, which is loaded last at start (v1.39: 18 never got into it) */
static int cgd1_storage_migrate(void);
static u8 settings_ready, settings_loaded, migration_pending;
/* v1.25: records not in the settings memory at start; taken from the factory records on the SPI
 * chip and written back at once. Before, they were only used, so after the next restart every
 * alarm that had not been edited since was gone (owner log 27.12 22:09: 4 alarms -> 2). */
static u16 alarms_missing;
static u8 night_missing, light_missing;
static struct settings settings;
struct ringtone_slot {
	u32 length, crc;
};
static struct ringtone_slot ringtone_slots[2];
/* Local v1.15: ringtone names, one per slot (EEPROM 0x64, 0x65; v1.15-1.20 used 0x69, 0x6a, which
 * belong to the event log: each erased the other), tied to the sound's CRC so a
 * new sound in the slot shows no stale name. UTF-8, zero padded. */
struct ringtone_name {
	u32 crc;
	u8 text[28];
};
static struct ringtone_name ringtone_names[2];
static u8 names_save_pending;
static int save_slots(void)
{
	return flash_write_cfg(ringtone_slots, 0x68, sizeof(ringtone_slots)) == sizeof(ringtone_slots) ? 0 : -1;
}

static struct cgd1 board;
static u8 initialized, revision, rtc_valid, nor_ok, rtc_fault, cg_sensor_valid;
static u8 light_level, lcd_error, last_i2c_address, last_i2c_error;
static u8 ringing, last_button;
static u32 snooze_at, last_second;
static u32 ring_tick, ring_seconds;
static u16 ha_ring_seconds; /* local v1.16: length of the next ring asked by command 0x49, 0 = normal */
int cgd1_ha_ring(void);
void cgd1_ha_ring_forget(void)
{
	ha_ring_seconds = 0;
}
static u32 last_alarm_minute = 0xffffffff;
static u32 alarm_run_due[16];
static u8 alarm_run_state[16], alarm_ui = 1, alarm_event;
static u16 ring[RING_SIZE];
/* What the sound interrupt uses, together: one address to load instead of one for each. */
static volatile struct __attribute__((aligned(4))) {
	u16 read, write, last, toggles;
	int lead, along;
	u32 late;
	u8 amp, on;
} snd;
#define ring_read snd.read
#define ring_write snd.write
#define audio_last snd.last /* last value sent: held on an underrun (no jump to mid = no bang) */
#define gate_toggles snd.toggles
#define gate_lead snd.lead
#define gate_long snd.along
#define underruns snd.late
#define gate_amp snd.amp
#define audio_running snd.on
static u8 settings_save_pending;
static u8 lcd_mode_dirty, darkness_save_pending; /* local v1.14: display darkness */
/* local (v1.7): speaker off in silence, decided by looking ahead in the sound.
 * Two sliding counts of loud samples: the next 8 ms (wake-up) and the next 68 ms.
 * On only when a real sound comes (>= 2 ms of it in the next 8 ms: single blips ignored);
 * off as soon as nothing comes in the next 68 ms (no hiss tail; gaps under 60 ms stay on). */
#define GATE_LEAD 128   /* 8 ms at 16 kHz */
#define GATE_LONG 1088  /* 68 ms */
#define GATE_MIN 32     /* 2 ms of sound */
static volatile u16 gate_thr;
static u8 pwm_repairs; /* v1.13: sound outputs switched on again while playing */
static void gate_init(void);
static u32 audio_shape_err; /* noise-shaping remainder (Q20) */
static volatile u32 tone_phase;
static volatile u8 pcm_mode, audio_eof;
static u8 fast_transfer;
static volatile u8 audio_volume, beep_mode, beep_done;
static const u8 vol_q16[6] = {0, 1, 2, 4, 8, 16};
static u8 alarm_blink, preview_audio;
static u8 audio_why; /* local: why the last start fell back to beeps (0 = sound played) */
static u8 light_seconds = 8, light_dirty, blink_on, light_pwm_fault;
static u8 settings_pending;
static u32 settings_save_tick;
static volatile u8 foot_pending;
static u8 foot_stop_armed, foot_touches;
static u32 foot_up_tick;
static u8 deferred_disconnect;
static u32 deferred_disconnect_tick;
static void dump_task(void);
static u32 blink_tick, audio_length, audio_cycle_base, audio_reference_cycle;
static u16 audio_neutral;
static u32 audio_gain;
static const u8 *audio_memory;
static u8 spi_jedec[3];
static u32 spi_capacity, slot_bytes, slot_room, audio_base; /* slot_bytes = distance between slots, slot_room = longest sound */
static struct cgd1_audio_decoder decoder;
static struct {
	u16 start, end;
	u8 enabled, brightness;
} night;
/* upload: 0 idle, 1 erase, 2 receiving, 3 verify, 4 done, 5 error */
static struct {
	u8 state, slot, pending, streaming, failure, legacy_staging, gaps;
	u16 page_used;
	u8 page[256];
	u32 length, expected_crc, received, erased, verify, crc, busy_tick, activity_tick;
} upload;
static struct {
	u8 active, failed;
	u16 used, pos;
	u32 offset, crc;
	u8 data[256];
} spi_dump;
int cgd1_transfer_busy(void)
{
	return spi_dump.active || upload.pending || (upload.state >= 1 && upload.state <= 3);
}
static u32 slot_base(u8 slot);
static int audio_read(void *context, uint32_t offset, uint8_t *data, unsigned count);

/* ---------------- local: temperature/humidity history on the SPI chip ----------------
 * Ring of 8-byte records (local epoch, temp 0.01 C, humidity 0.01 %) in the last 16 sectors.
 * One record every HIST_STEP seconds while enabled; an erased record reads all 0xff. */
#define HIST_SECTORS 16
#define HIST_BYTES (HIST_SECTORS * 4096ul)
#define HIST_PER_SECTOR 512
#define HIST_TOTAL (HIST_SECTORS * HIST_PER_SECTOR)
#define HIST_STEP 1800
static void hist_scan(void);
uint32_t cgd1_app_epoch(void);
static u32 upload_base(void)
{
	return upload.legacy_staging ? (upload.slot ? spi_capacity / 2 : 0) : slot_base(upload.slot);
}
RAM lcd_flg_t lcd_flg;
RAM u8 display_buff[LCD_BUF_SIZE], display_cmp_buff[LCD_BUF_SIZE];
RAM u8 lcd_i2c_addr;

static u32 le32(const u8 *p)
{
	return (u32)p[0] | (u32)p[1] << 8 | (u32)p[2] << 16 | (u32)p[3] << 24;
}
static void put32(u8 *p, u32 value)
{
	p[0] = value;
	p[1] = value >> 8;
	p[2] = value >> 16;
	p[3] = value >> 24;
}
static u32 slot_base(u8 slot)
{
	return 0x6000ul + (slot ? slot_bytes : 0);
}
/* v1.39: a sound in slot 0 may go on through slot 1, up to the history. */
static __attribute__((noinline)) int slot_long(u8 slot, u32 length)
{
	return length > slot_room + (slot ? 0 : slot_bytes);
}
static int settings_long(void)
{
	return slot_long(settings.slot, settings.length);
}
/* Where the ringtone in use is stored: our place, the first ports' halves, or the factory's. */
static __attribute__((noinline)) u32 sound_base(void)
{
	return (settings.reserved & 0x20) ? slot_base(settings.slot) :
		(settings.reserved & 0x40) ? (settings.slot ? spi_capacity / 2 : 0) :
		(settings.slot ? 0x33000ul : 0x1b000ul);
}
static int hal_i2c(void *ctx, uint8_t address, const uint8_t *tx,
	size_t ntx, uint8_t *rx, size_t nrx)
{
	u8 request[35];
	i2c_utr_t *tr = (i2c_utr_t *)request;
	(void)ctx;
	if (ntx > 32 || nrx > 32)
		return -1;
	/* mode marks where the SDK issues a repeated START to the read address.
	 * A write-only transaction must never request that extra address phase. */
	tr->mode = nrx ? ntx : 0;
	tr->rdlen = nrx;
	tr->wrdata[0] = (address << 1) | (!ntx && nrx ? 1 : 0);
	if (ntx)
		memcpy(tr->wrdata + 1, tx, ntx);
	last_i2c_address = address;
	last_i2c_error = I2CBusUtr(rx, tr, ntx);
	return last_i2c_error;
}
static int spi_wait_ready(void)
{
	u32 start = clock_time();
	while (reg_spi_ctrl & FLD_SPI_BUSY) {
		if (clock_time_exceed(start, 2000))
			return -1;
	}
	return 0;
}
static int hal_spi(void *ctx, const uint8_t *tx, size_t ntx,
	uint8_t *rx, size_t nrx)
{
	size_t i;
	volatile u8 discard;
	int result = -1;
	(void)ctx;
	spi_master_gpio_set(SPI_GPIO_GROUP_B6B7D2D7);
	spi_masterCSpin_select(GPIO_PD2);
	spi_master_init(CLOCK_SYS_CLOCK_HZ / 4000000 / 2 - 1, SPI_MODE0);
	gpio_write(GPIO_PD2, 0);
	reg_spi_ctrl &= ~(FLD_SPI_RD | FLD_SPI_DATA_OUT_DIS);
	for (i = 0; i < ntx; i++) {
		reg_spi_data = tx[i];
		if (spi_wait_ready())
			goto complete;
	}
	if (nrx) {
		reg_spi_ctrl |= FLD_SPI_DATA_OUT_DIS | FLD_SPI_RD;
		discard = reg_spi_data;
		(void)discard;
		if (spi_wait_ready())
			goto complete;
		for (i = 0; i < nrx; i++) {
			rx[i] = reg_spi_data;
			if (spi_wait_ready())
				goto complete;
		}
	}
	result = 0;
complete:
	gpio_write(GPIO_PD2, 1);
	/* SPI and I2C share the controller; restore it on success AND timeout. */
	reg_rst0 = FLD_RST0_I2C;
	reg_rst0 = 0;
	init_i2c();
	return result;
}
static void hal_delay(void *ctx, uint32_t us)
{
	(void)ctx;
	sleep_us(us);
}
static int light_pwm_ready(void)
{
	return !light_pwm_fault && (reg_clk_en0 & FLD_CLK0_PWM_EN) && !reg_pwm_clk
		&& !(reg_gpio_pd_gpio & BIT(3)) && !(reg_gpio_pd_oen & BIT(3))
		&& (reg_pwm_enable & BIT(1))
		&& !(reg_pwm_invert & BIT(1))
		&& !(reg_pwm_n_invert & BIT(1))
		&& !(reg_pwm_pol & BIT(1))
		&& !(read_reg8(0x5ae) & (BIT(6) | BIT(7)));
}
static int light_wait_frame(void)
{
	/* W1C: discard stale frame completion before observing a new period. */
	reg_pwm_irq_sta = FLD_IRQ_PWM1_FRAME;
	u32 started = clock_time();
	while (!(reg_pwm_irq_sta & FLD_IRQ_PWM1_FRAME))
	{
		if (clock_time_exceed(started, 1000))
		{
			return 0;
		}
	}
	reg_pwm_irq_sta = FLD_IRQ_PWM1_FRAME;
	return 1;
}
static void light(u8 value)
{
	u8 irq = irq_disable();
	if (value > 10)
	{
		value = 10;
	}
	if (value && light_pwm_ready() && reg_pwm_max(PWM1_ID) == 1000)
	{
		/* Update the running channel's compare only. Preserve its counter,
		 * clock, enable state and PD3 mux across a nonzero level change. */
		reg_pwm_cmp(PWM1_ID) = 1000 - value * 100;
		light_level = value;
		irq_restore(irq);
		return;
	}
	if (!value)
	{
		gpio_write(GPIO_PD3, 0);
		gpio_set_func(GPIO_PD3, AS_GPIO);
		gpio_set_output_en(GPIO_PD3, 1);
		pwm_stop(PWM1_ID);
	}

	else
	{
		/* Keep the transistor off while restoring the entire PWM1 path. */
		gpio_write(GPIO_PD3, 0);
		gpio_set_func(GPIO_PD3, AS_GPIO);
		gpio_set_output_en(GPIO_PD3, 1);
		pwm_stop(PWM1_ID);
		reg_clk_en0 |= FLD_CLK0_PWM_EN;
		pwm_set_clk(CLOCK_SYS_CLOCK_HZ, CLOCK_SYS_CLOCK_HZ);
		reg_pwm_invert &= ~BIT(1);
		reg_pwm_n_invert &= ~BIT(1);
		reg_pwm_pol &= ~BIT(1);
		reg_pwm_cycle(PWM1_ID) = (1000ul << 16) | (1000 - value * 100);
		pwm_start(PWM1_ID);
		/* Keep PD3 low until TWO fresh periods complete. Never expose a
		 * stopped/starting peripheral to the backlight transistor. */
		if (!light_wait_frame() || !light_wait_frame())
		{
			pwm_stop(PWM1_ID);
			light_pwm_fault = 1;
			light_level = 0;
			irq_restore(irq);
			return;
		}
		light_pwm_fault = 0;
		gpio_set_func2(GPIO_PD3, AS_PWM1_N);
	}
	light_level = value;
	irq_restore(irq);
}

static void light_task(void)
{
	/* BLE callbacks only request an update. Apply after blt_sdk_main_loop. */
	light_dirty = 1;
}
static void light_update(void)
{
	if (alarm_blink && ringing && !preview_audio) {
		if (clock_time_exceed(blink_tick, 1000000)) {
			blink_tick += CLOCK_16M_SYS_TIMER_CLK_1S;
			blink_on ^= 1;
		}
		u8 target = blink_on ? cgd1_app_brightness() : 0;
		if (target != light_level)
			light(target);
	}
	if (light_level && (light_dirty || !light_pwm_ready()
		|| reg_pwm_cycle(PWM1_ID) != ((1000ul << 16) | (1000 - light_level * 100))))
		light(light_level);
	if (!light_level)
	{
		/* Audio may touch shared PWM registers; off stays a GPIO low. */
		light(0);
	}
	light_dirty = 0;
}
static void settings_sync(void)
{
	struct cgd1_app_config c;
	c.volume = settings.volume;
	c.brightness = settings.brightness;
	c.night_brightness = night.brightness;
	c.light_seconds = light_seconds;
	c.language = settings.language;
	c.h12 = settings.reserved & 1;
	c.celsius = !cfg.flg.temp_F_or_C;
	c.master = !(settings.reserved & 2);
	c.night_enabled = night.enabled;
	c.night_start = night.start;
	c.night_end = night.end;
	cgd1_app_configure(&c);
}
static int save_settings(void)
{
	if (light_level)
	{
		settings_pending = 1;
		settings_save_tick = clock_time();
		settings_sync();
		return 0;
	}
	int result = flash_write_cfg(&settings, CFG_ID, sizeof(settings)) == sizeof(settings) ? 0 : -1;
	if (!result) {
		settings_sync();
		settings_store();
		settings_pending = 0;
	}
	return result;
}
static void wakeup_callback(int early)
{
	(void)early;
}
static COLD void ensure_board(void)
{
	struct cgd1_hal hal;
	unsigned i;
	if (initialized)
		return;
	initialized = 1;
	memset(&hal, 0, sizeof(hal));
	hal.i2c = hal_i2c;
	hal.spi = hal_spi;
	hal.delay_us = hal_delay;
	revision = (!!gpio_read(GPIO_PB4)) | ((!!gpio_read(GPIO_PB5)) << 1);
	cgd1_setup(&board, &hal, revision == 2 ? CGD1_HT9B92 : CGD1_BU9792,
		revision >= 2 ? CGD1_RTC_REV2 : CGD1_RTC_LEGACY);
	if (flash_read_cfg(&board.darkness, 0x6f, 1) != 1 || board.darkness > 2)
		board.darkness = 0;
	if (flash_read_cfg(&pin.code, PIN_ID, sizeof(pin.code)) != sizeof(pin.code) || !cgd1_pin_valid(pin.code))
		pin.code = 0;
	int settings_size = flash_read_cfg(&settings, CFG_ID, sizeof(settings));
	settings_loaded = settings_size == sizeof(settings);
	if (settings_size != sizeof(settings)
		|| (settings.version != 1 && settings.version != 2) || settings.brightness > 10 || settings.volume > 5
		|| settings.language > 3 || settings.slot > 1) {
		settings_loaded = 0;
		memset(&settings, 0, sizeof(settings));
		settings.version = 2;
		settings.brightness = 10;
		settings.volume = 5;
	}
	if (settings.version == 1) {
		/* r2 stored UTC plus a separate offset. Require a native PVVX time
		 * synchronization once, without discarding alarm or audio settings.
		 * Persist the marker so a reboot cannot accept the old UTC as local. */
		settings.version = 2;
		settings.reserved |= 0x80;
		settings.time_reserved = 0;
		save_settings();
	}
	settings.time_reserved = 0;
	for (i = 0; i < 2; i++)
		if (flash_read_cfg(&ringtone_names[i], NAME_ID + i, sizeof(ringtone_names[i])) != sizeof(ringtone_names[i])
			&& flash_read_cfg(&ringtone_names[i], 0x69 + i, sizeof(ringtone_names[i])) != sizeof(ringtone_names[i]))
			memset(&ringtone_names[i], 0, sizeof(ringtone_names[i]));
	if (flash_read_cfg(ringtone_slots, 0x68, sizeof(ringtone_slots)) != sizeof(ringtone_slots)) {
		memset(ringtone_slots, 0, sizeof(ringtone_slots));
		if ((settings.reserved & 0x20) && settings.length) {
			ringtone_slots[settings.slot].length = settings.length;
			ringtone_slots[settings.slot].crc = settings.crc;
			save_slots();
		}
	}
	cgd1_app_init(revision);
	for (i = 0; i < 16; i++)
	{
		struct alarm stored = {0};
		int length = flash_read_cfg(&stored, ALARM_ID + i, sizeof(stored));
		if (length == 5)
			stored.once_at = 0;
		if ((length != 5 && length != sizeof(stored))
			|| stored.enabled > 1 || stored.hour > 23 || stored.minute > 59
			|| stored.days > 127 || stored.snooze > 30) {
			memset(&stored, 0, sizeof(stored));
			alarms_missing |= 1u << i;
		}
		if (stored.snooze & 5)
			stored.snooze = 10; /* minutes, from the first versions; stays so until the alarm is changed */
		alarm_import(i, &stored);
	}
	pwm_set_clk(CLOCK_SYS_CLOCK_HZ, CLOCK_SYS_CLOCK_HZ);
	/* The factory button is a single active-low key on PA1. Configure it
	 * explicitly; relying on reset-state GPIO left presses floating. */
	gpio_set_func(GPIO_PA1, AS_GPIO);
	gpio_setup_up_down_resistor(GPIO_PA1, PM_PIN_PULLUP_1M);
	gpio_set_output_en(GPIO_PA1, 0);
	reg_irq_src = FLD_IRQ_GPIO_EN;
	gpio_set_interrupt(GPIO_PA1, pol_falling);
	/* Factory init 0x13360 configures PD4 as the audio amplifier enable,
	 * with a 100 kOhm pulldown so the amplifier remains muted at boot. */
	gpio_set_func(GPIO_PD4, AS_GPIO);
	gpio_setup_up_down_resistor(GPIO_PD4, PM_PIN_PULLDOWN_100K);
	gpio_set_output_en(GPIO_PD4, 1);
	gpio_write(GPIO_PD4, 0);
	light(0);
	bls_pm_registerAppWakeupLowPowerCb(wakeup_callback);
	spi_capacity = slot_bytes = slot_room = 0;
	if (!cgd1_flash_id(&board, spi_jedec) && spi_jedec[0] && spi_jedec[0] != 255
		&& spi_jedec[1] && spi_jedec[1] != 255 && spi_jedec[2] >= 16 && spi_jedec[2] <= 24) {
		spi_capacity = 1ul << spi_jedec[2];
		/* Slot places as in v5 (v6 moved slot 1, which turned a stored slot-1 sound into noise).
		 * The history uses the last HIST_BYTES, inside the unused end of slot 1, so every
		 * sound must stay shorter than slot_room. */
		slot_bytes = ((spi_capacity - 0x6000ul) / 2) & ~4095ul;
		slot_room = slot_bytes - (spi_capacity >= 0x100000 ? HIST_BYTES + 4096 : 0); /* 4096: SPARE */
		board.flash_capacity = spi_capacity;
		nor_ok = 1;
	} else {
		board.flash_capacity = 0;
		nor_ok = 0;
	}
	
	if (flash_read_cfg(&night, 0x61, sizeof(night)) != sizeof(night)
		|| night.enabled > 1 || night.brightness > 10 || night.start >= 1440 || night.end >= 1440) {
		night.start = 21 * 60;
		night.end = 6 * 60;
		night.enabled = 1;
		night.brightness = 5;
		night_missing = 1;
	}
	if (flash_read_cfg(&light_seconds, 0x62, 1) != 1 || light_seconds > 30) {
		light_seconds = 8;
		light_missing = 1;
	}
	if (nor_ok) {
		struct settings keep = settings;
		settings_load();
		/* local: the factory records read above can be older than the last upload (their
		 * rewrite is skipped while the light is on or a sound plays), which left "no ringtone
		 * stored" after a restart. The slot table written right after each checked upload is
		 * the truth: take the ringtone from it. */
		if ((keep.reserved & 0x20) || (settings.reserved & 0x20) || !settings.length) {
			u8 order[2] = { keep.slot & 1, (keep.slot & 1) ^ 1 };
			for (i = 0; i < 2; i++) {
				struct ringtone_slot *rs = &ringtone_slots[order[i]];
				struct cgd1_audio_decoder check;
				u32 base = slot_base(order[i]);
				if (rs->length && !slot_long(order[i], rs->length)
					&& !cgd1_audio_open(&check, audio_read, &base, rs->length)) {
					if (settings.length != rs->length || settings.slot != order[i])
						ring_note = 18;
					settings.slot = order[i];
					settings.length = rs->length;
					settings.crc = rs->crc;
					settings.reserved = (settings.reserved & ~12) | 0x60;
					break;
				}
			}
		}
		/* v1.24: slot table gone but the ringtone known from the factory records: list it again,
		 * else its name can't be saved (0x48 refused, owner log 27.12 21:46). */
		if ((settings.reserved & 0x20) && settings.length && !settings_long()
			&& !ringtone_slots[0].length && !ringtone_slots[1].length) {
			struct cgd1_audio_decoder check;
			u32 base = slot_base(settings.slot);
			if (!cgd1_audio_open(&check, audio_read, &base, settings.length)) {
				if (!settings.crc)
					settings.crc = settings.length; /* only ties the name to this sound */
				ringtone_slots[settings.slot].length = settings.length;
				ringtone_slots[settings.slot].crc = settings.crc;
				save_slots();
			}
		}
		if (!cgd1_storage_migrate())
			settings_ready = 1;
		else if (!settings_long())
			migration_pending = 1;
		/* v1.39: also when the ringtone was found again: the records of the original must match these. */
		if (!settings_loaded || ring_note)
			flash_write_cfg(&settings, CFG_ID, sizeof(settings));
		key_sector_repair();
	}
	last_button = !gpio_read(GPIO_PA1);
	settings_sync();
	settings_store();
	cgd1x_init();
	if (ring_note)
		cgd1x_log(ring_note, settings.slot, 0);
	hist_scan();
}

int rtc_read_all(void)
{
	struct cgd1_time t;
	if (cgd1_rtc_read(&board, &t)) {
		rtc_fault = 1;
		rtc_valid = 0;
		return -1;
	}
	rtc.year = t.year;
	rtc.month = t.month;
	rtc.days = t.day;
	rtc.weekday = t.weekday;
	rtc.hours = t.hour;
	rtc.minutes = t.minute;
	rtc.seconds = t.second;
	rtc_fault = 0;
	return 0;
}
u32 rtc_get_utime(void)
{
	if (!rtc_valid || rtc_read_all())
		return wrk.utc_time_sec;
	return rtc_to_utime(&rtc);
}
void rtc_set_utime(u32 ut)
{
	struct cgd1_time t;
	u8 clear[2], status;
	ensure_board();
	if (ut < 946684800u || ut > 4102444799u)
		return;
	/* A valid PVVX timestamp is sufficient to run schedules in RAM.
	 * A later I2C failure reports rtc_fault without vetoing this clock. */
	rtc_valid = 1;
	last_alarm_minute = 0xffffffff;
	utime_to_rtc(ut, &rtc);
	t.year = rtc.year;
	t.month = rtc.month;
	t.day = rtc.days;
	t.weekday = rtc.weekday;
	t.hour = rtc.hours;
	t.minute = rtc.minutes;
	t.second = rtc.seconds;
	if (cgd1_rtc_write(&board, &t)) {
		rtc_fault = 1;
		rtc_valid = 0;
		return;
	}
	clear[0] = board.rtc_model ? 0x1e : 0xf0;
	if (hal_i2c(0, 0x32, clear, 1, &status, 1)) {
		rtc_fault = 1;
		rtc_valid = 0;
		return;
	}
	clear[1] = status & ~(board.rtc_model ? 2 : 0x10);
	if (hal_i2c(0, 0x32, clear, 2, 0, 0)) {
		rtc_fault = 1;
		rtc_valid = 0;
		return;
	}
	if (settings.reserved & 0x80) {
		settings.reserved &= ~0x80;
		if (save_settings()) {
			settings.reserved |= 0x80;
			rtc_fault = 1;
		rtc_valid = 0;
			return;
		}
	}
	rtc_valid = 1;
	rtc_fault = 0;
	rtc_sync_utime = 0;
	last_alarm_minute = 0xffffffff;
}
void init_rtc(void)
{
	ensure_board();
	rtc_i2c_addr = 0x32 << 1;
	int status = cgd1_rtc_init(&board);
	rtc_valid = status == 0 && !(settings.reserved & 0x80);
	if (status == 1)
		cgd1x_rtc_lost();
	if (status == 1 && !(settings.reserved & 0x80)) {
		wrk.utc_time_sec = 0x5c29cc80ul + 80 * 360;
		rtc_set_utime(wrk.utc_time_sec);
	}
	if (rtc_valid && !rtc_read_all())
		wrk.utc_time_sec = rtc_to_utime(&rtc);
	else
		rtc_valid = 0;
	rtc_sync_utime = 0;
}

void init_lcd(void)
{
	ensure_board();
	lcd_error = cgd1_lcd_init(&board);
	lcd_i2c_addr = lcd_error ? 0 : 0x7c;
	memset(display_cmp_buff, 0xff, sizeof(display_cmp_buff));
	SET_LCD_UPDATE();
}
void cgd1_boot_display(void)
{
	/* Load the persisted level and RTC before the first light activation. */
	if (cfg.flg2.screen_off)
		return;
	settings_sync();
	cgd1_app_time(wrk.utc_time_sec, rtc_valid);
	lcd();
	update_lcd();
	cgd1_app_wake_light();
	light_update();
}
void reinit_lcd(void)
{
	init_lcd();
	if (cfg.flg2.screen_off) {
		memset(display_buff, 0, sizeof(display_buff));
		send_to_lcd();
	}
}
void send_to_lcd(void)
{
	if (!lcd_i2c_addr)
		init_lcd();
	if (!lcd_i2c_addr)
		return;
	if (lcd_mode_dirty) { /* local v1.14: darkness changed, resend drive/bias without clearing */
		lcd_mode_dirty = 0;
		if (cgd1_lcd_mode(&board)) {
			lcd_i2c_addr = 0;
			board.lcd_valid = false;
			return;
		}
	}
	lcd_error = cgd1_lcd_flush(&board, true);
	if (lcd_error) {
		/* Retry the controller setup after a failed transaction. */
		lcd_i2c_addr = 0;
		board.lcd_valid = false;
	}
}
void update_lcd(void)
{
	if (!lcd_i2c_addr || memcmp(display_buff, display_cmp_buff, 18)) {
		send_to_lcd();
		lcd_flg.b.send_notify = lcd_flg.b.notify_on;
	}
}
void lcd(void)
{
	cgd1_app_copy_lcd(board.lcd);
	if (cgd1_app_screen() != 6)
		cgd1_lcd_battery(&board, cfg.flg.show_batt_enabled || cgd1_app_battery_low());
}
void show_big_number_x10(s16 value)
{
	cgd1_lcd_measurement(&board, value, measured_data.humi_x01, !cfg.flg.temp_F_or_C);
}
void show_small_number(s16 value, bool percent)
{
	(void)percent;
	cgd1_lcd_measurement(&board, measured_data.temp_x01,
		value < 0 ? 0 : value > 99 ? 990 : value * 10, !cfg.flg.temp_F_or_C);
}
void show_ble_symbol(bool on)
{
	cgd1_lcd_bluetooth(&board, on);
}
void show_battery_symbol(bool on)
{
	cgd1_lcd_battery(&board, on);
}
/* The CGD1 has no smiley. Required by the generic PVVX diagnostics API. */
void show_smiley(u8 value) { (void)value; }
void show_temp_symbol(u8 value) { (void)value; }
void show_clock(void) { lcd(); }

static void cgd1_stop_audio(void)
{
	u8 irq = irq_disable();
	u8 was_running = audio_running;
	u8 was_playing = ringing;
	/* Mute before changing either audio pin. */
	gpio_write(GPIO_PD4, 0);
	audio_running = 0;
	timer_stop(TIMER1);
	reg_irq_mask &= ~FLD_IRQ_TMR1_EN;
	reg_tmr_sta = FLD_TMR_STA_TMR1;
	if (was_running) {
		/* Allow amplifier shutdown before forcing its input pins low.
		 * Keep BLE interrupts enabled during this one millisecond guard. */
		irq_restore(irq);
		sleep_us(1000);
		irq = irq_disable();
	}
	/* v1.34: an alarm whose sound could not be unpacked in time: hundredths of a second, format */
	if (was_running && !preview_audio && pcm_mode && underruns >= 160)
		cgd1x_log(24, underruns > 255 * 160 ? 255 : underruns / 160, decoder.codec);
	pwm_stop(PWM0_ID);
	pwm_stop(PWM4_ID);
	gpio_set_func(GPIO_PC1, AS_GPIO);
	gpio_set_func(GPIO_PC0, AS_GPIO);
	gpio_write(GPIO_PC1, 0);
	gpio_write(GPIO_PC0, 0);
	irq_restore(irq);
	if (was_playing)
		cgd1_app_audio_stopped();
	/* v1.36: how often the button was touched during the alarm (1 = the press that ended it) */
	if (was_playing && !preview_audio && foot_touches > 1)
		cgd1x_log(25, foot_touches, 0);
	foot_touches = 0;
	ringing = 0;
	u8 was_blinking = alarm_blink;
	alarm_blink = 0;
	if (was_blinking)
		light(light_level);
	preview_audio = 0;
	beep_done = 0;
	light_task();
	SET_LCD_UPDATE();
}
void cgd1_prepare_sleep(void)
{
	cgd1_stop_audio();
	snooze_at = 0;
	light(0);
}
static int audio_read(void *context, uint32_t offset, uint8_t *data, unsigned count)
{
	if (audio_memory) {
		if (offset > audio_length || count > audio_length - offset)
			return -1;
		memcpy(data, audio_memory + offset, count);
		return 0;
	}
	return cgd1_flash_read(&board, *(u32 *)context + offset, data, count);
}
/* Local v1.23: what the ringtone in use is: [0] kHz from its header (0 = unknown), [1] 1 = sent as
 * is, 2 = tuned for this speaker (0 = unknown). The app writes the latter as the last byte of the
 * name record; names from new apps end before it, so the byte before it is 0. */
static COLD void ringtone_info(u8 *out)
{
	u8 h[12];
	u32 base = sound_base();
	out[0] = out[1] = 0;
	if (!nor_ok || !settings.length || cgd1_transfer_busy())
		return;
	if (!cgd1_flash_read(&board, base, h, sizeof(h)) && h[0] == 'C' && h[1] == 'G' && h[2] == 'D' && h[3] == 'A')
		out[0] = (h[8] | (h[9] << 8)) / 1000;
	if (!settings.crc)
		return;
	for (unsigned k = 0; k < 2; k++) {
		struct ringtone_name *rn = &ringtone_names[k];
		if (ringtone_slots[k].length && ringtone_slots[k].crc == settings.crc) {
			if (rn->crc == settings.crc && !rn->text[26] && rn->text[27] <= 2)
				out[1] = rn->text[27];
			break;
		}
	}
}
static COLD int select_ringtone_slot(u8 index)
{
	struct ringtone_slot *slot = &ringtone_slots[index];
	struct cgd1_audio_decoder check;
	u32 base = slot_base(index);
	if (!slot->length || slot_long(index, slot->length)
		|| cgd1_audio_open(&check, audio_read, &base, slot->length))
		return 3;
	struct settings previous = settings;
	settings.slot = index;
	settings.length = slot->length;
	settings.crc = slot->crc;
	settings.reserved = (settings.reserved & ~12) | 0x60;
	if (save_settings()) {
		settings = previous;
		return 3;
	}
	return 0;
}

static u16 audio_pwm_sample(u16 sample)
{
	/* Q12 volume/carrier scaling: preserve the 8 kHz factory level.
	 * The product fits uint32_t even at sample=65535, volume=5. */
	return ((u32)sample * audio_gain) >> 20;
}
/* Decode, SPI reads and PCM-to-duty conversion run in the main loop.
 * The ISR consumes one prepared PWM duty value per source sample. */
static uint16_t source_samples[128];
static unsigned source_pos, source_count;
static uint32_t source_phase;
static int32_t source_a, source_b;
static int audio_source_more(void)
{
	if (decoder.frame == decoder.frames && cgd1_audio_rewind(&decoder))
		return -1;
	int count = cgd1_audio_decode16(&decoder, source_samples, 128);
	if (count <= 0)
		return -1;
	source_count = count;
	source_pos = 0;
	return 0;
}
static inline __attribute__((always_inline)) int audio_source_sample(void)
{
	if (source_pos == source_count && audio_source_more())
		return -1;
	return source_samples[source_pos++];
}
/* v1.43: an alarm starts at 1/16 of its volume and grows for the chosen time */
static u32 gentle_len, gentle_at; /* in fills of 8 ms */
static int audio_fill(void)
{
	u32 loud = 256;
	u16 free = (ring_read - ring_write - 1) & (RING_SIZE - 1);
	unsigned i, rate, phase, write = ring_write;
	u32 gain = audio_gain, err = audio_shape_err;
	int32_t a = source_a, b = source_b;
	if (free < 128)
		return 0;
	if (gentle_at < gentle_len) {
		loud = 64 + 192 * gentle_at++ / gentle_len;
		loud = loud * loud >> 8;
	}
	/* Fixed 16 kHz output avoids missing high-rate timer interrupts.
	 * Keep the source clock with a rational phase accumulator. */
	rate = decoder.rate;
	phase = source_phase;
	for (i = 0; i < 128; i++)
	{
		u32 value;
		while (phase >= 16000)
		{
			a = b;
			b = audio_source_sample();
			if (b < 0)
				return -1;
			phase -= 16000;
		}
		/* at 16 kHz the phase is always 0 here: no division for each sample */
		value = phase ? a + (b - a) * (int32_t)phase / 16000 : a;
		phase += rate;
		/* Noise shaping (first order): carry the part lost in the PWM step to
		 * the next sample. Few steps exist at low volume (about 80 at level 2),
		 * so plain cutting added hiss; this moves it up to where the speaker is weak. */
		{
			u32 acc = (loud == 256 ? value : 32768 + (((int32_t)(value - 32768) * (int32_t)loud) >> 8)) * gain + err;
			u16 duty = acc >> 20;
			err = acc & 0xfffff;
			/* bit 15 = "sound here" for the speaker gate, judged on the sound itself
			 * (before volume): at low volume every sample sat inside the duty threshold,
			 * so the gate kept the speaker off (no sound at volume 1-3, log 2026-12-24). */
			if (value - (32768 - 256) > 512) /* about -42 dB */
				duty |= 0x8000;
			ring[(write + i) & (RING_SIZE - 1)] = duty;
		}
	}
	source_a = a;
	source_b = b;
	source_phase = phase;
	audio_shape_err = err;
	__asm__ volatile ("" ::: "memory");
	ring_write = (write + 128) & (RING_SIZE - 1);
	return 1;
}
static COLD void audio_start(u8 preview)
{
	if (migration_pending)
		return;
	unsigned i;
	u32 rate = 8000;
	u32 duration = 600; /* Factory 0xF3EC: cfg[2..3] = 0x0258. */
	/* v1.21: taken here, used once. Left over (volume 0) it cut the next real alarm short. */
	u32 asked = preview ? 0 : ha_ring_seconds, own = asked;
	if (!preview) {
		ha_ring_seconds = 0;
		if (!asked)
			asked = cgd1x_ring_seconds(); /* v1.40: the length chosen in the app, 0 = as before */
	}
	gentle_at = 0;
	gentle_len = preview || own || cgd1_timer_rings ? 0 : cgd1x_gentle_seconds() * 125;
	cgd1_stop_audio();
	preview_audio = !!preview;
	if (preview_audio)
	{
		cgd1_app_preview_light(0);
		light(0);
	}
	ring_tick = clock_time();
	ring_seconds = 600;
	audio_eof = 0;
	beep_mode = preview == 2;
	if (upload.state == 1 || upload.state == 2 || upload.state == 3)
		return;
	if (!settings.volume) {
		if (preview_audio) { /* v1.21: nothing to play; "ringing" never ended and kept the clock awake */
			preview_audio = 0;
			return;
		}
		if (asked)
			ring_seconds = asked;
		ringing = 1;
		SET_LCD_UPDATE();
		return;
	}
	audio_memory = 0;
	audio_length = settings.length;
	audio_why = 0;
	pcm_mode = preview != 2 && nor_ok && settings.length && !upload.pending;
	if (preview != 2 && !pcm_mode) {
		/* local: no stored sound (or memory busy): beep instead of staying silent */
		audio_why = !nor_ok ? 1 : !settings.length ? 2 : 3;
		beep_mode = 1;
	}
	audio_base = sound_base();
	if (pcm_mode && cgd1_audio_open(&decoder, audio_read, &audio_base, audio_length)) {
		audio_why = 4; pcm_mode = 0; beep_mode = 1;
	}
	if (pcm_mode) {
		rate = decoder.rate;
		if (decoder.frames / rate + 1 > duration)
			duration = decoder.frames / rate + 1;
	}
	/* Decode at the source rate; render through a fixed 16 kHz timer. */
	/* local (v1.7): the beep uses the clean 32 kHz path too (it hissed on the factory path) */
	u32 period = CLOCK_SYS_CLOCK_HZ / 32000;
	audio_volume = settings.volume;
	/* local: levels double (1/16, 1/8, 1/4, 1/2, full) so each step is clearly louder; level 5 = as before */
	audio_gain = (u32)vol_q16[audio_volume > 5 ? 5 : audio_volume] * 5 * period * 256 / CGD1_AUDIO_PWM_PERIOD;
	audio_cycle_base = period << 16;
	audio_neutral = audio_pwm_sample(32768);
	audio_last = audio_neutral;
	audio_reference_cycle = audio_cycle_base | audio_neutral;
	ring_read = ring_write = 0;
	audio_shape_err = 0;
	tone_phase = 0;
	underruns = 0;
	if (pcm_mode) {
		source_pos = source_count = source_phase = 0;
		source_a = audio_source_sample();
		source_b = audio_source_sample();
		if (source_a < 0 || source_b < 0) {
			audio_why = 5; pcm_mode = 0; beep_mode = 1;
		}
		for (i = 0; pcm_mode && i < RING_SIZE / 128; i++) {
			int result = audio_fill();
			if (result <= 0) {
				if (result < 0) {
					audio_why = 6; pcm_mode = 0; beep_mode = 1;
				}
				break;
			}
		}
	}
	if (audio_why) {
		/* the period and gain were set for the sound; set them again for the beep */
		period = CLOCK_SYS_CLOCK_HZ / 32000;
		audio_gain = (u32)vol_q16[audio_volume > 5 ? 5 : audio_volume] * 5 * period * 256 / CGD1_AUDIO_PWM_PERIOD;
		audio_cycle_base = period << 16;
		audio_neutral = audio_pwm_sample(32768);
		audio_last = audio_neutral;
		audio_reference_cycle = audio_cycle_base | audio_neutral;
		tone_phase = 0;
		cgd1x_log(17, audio_why, preview);
	}
	gpio_set_func(GPIO_PC1, AS_PWM0);
	gpio_set_func(GPIO_PC0, AS_PWM4_N);
	/* Factory 0x13360: mode=3 at 0x800783, PWM4=0x05dc0280.
	 * Factory 0x1466..0x149e restarts both channels for EVERY sample.
	 * 0x0202 in its literal pool is GPIO_PC1, not a PWM compare value. */
	/* main.c gates PWM off at boot. Register setup alone cannot run it. */
	reg_clk_en0 |= FLD_CLK0_PWM_EN;
	pwm_set_clk(CLOCK_SYS_CLOCK_HZ, CLOCK_SYS_CLOCK_HZ);
	/* local (v1.4): sound files run PWM0 continuously (normal mode) and the
	 * interrupt only writes the next compare value. Restarting both channels
	 * every sample (factory method, kept for the beep) starts each sample with
	 * a cut pulse at a jittery moment: heard as a constant hiss. */
	pwm_set_mode(PWM0_ID, PWM_NORMAL_MODE);
	pwm_set_pulse_num(PWM0_ID, 0);
	/* Factory 0x133a4..0x133b2 sets bit 0 of 0x800784.
	 * PC1 must be inverted relative to the PC0 PWM4_N reference. */
	reg_pwm_invert = (reg_pwm_invert & ~BIT(4)) | BIT(0);
	reg_pwm_n_invert &= ~BIT(4);
	pwm_set_cycle_and_duty(PWM0_ID, period, audio_neutral);
	pwm_set_cycle_and_duty(PWM4_ID, period, audio_neutral);
	/* Start both neutral waveforms while the amplifier is muted. */
	pwm_start(PWM4_ID);
	pwm_start(PWM0_ID);
	/* local (v1.13): no chip sleep from here on. A start from the app arrives inside the
	 * BLE loop, which could put the chip to sleep before the main loop disallowed it;
	 * the sleep switched both sound outputs off (silent preview, log 2026-12-24 13:22). */
	bls_pm_setSuspendMask(SUSPEND_DISABLE);
	gate_init();
	if (settings.reserved & 0x10)
		gate_amp = 1;
	gate_toggles = 0;
	pwm_repairs = 0;
	gpio_write(GPIO_PD4, gate_amp);
	audio_running = 1;
	ringing = 1;
	ring_seconds = asked ? asked : duration;
	timer1_set_mode(TIMER_MODE_SYSCLK, 0, CLOCK_SYS_CLOCK_HZ / 16000);
	timer_start(TIMER1);
}
_attribute_ram_code_ static int gate_loud(u32 off)
{
	int a;
	if (beep_mode) {
		u32 k = (tone_phase + off) >> 1;
		a = k < sizeof(cgd1_factory_beep) - 1 ? cgd1_factory_beep[k] : 128;
		return a > 130 || a < 126;
	}
	if (((ring_write - ring_read) & (RING_SIZE - 1)) <= off)
		return 0; /* not filled yet (only at the very end): the ring is normally 250 ms ahead */
	a = ring[(ring_read + off) & (RING_SIZE - 1)];
	return (a & 0x8000) != 0;
}
static void gate_init(void)
{
	u32 i;
	gate_thr = audio_neutral / 64 + 1;
	gate_lead = gate_long = 0;
	for (i = 0; i < GATE_LONG; i++) {
		int l = gate_loud(i);
		gate_long += l;
		if (i < GATE_LEAD)
			gate_lead += l;
	}
	gate_amp = gate_lead >= GATE_MIN;
}
_attribute_ram_code_ void cgd1_audio_irq(void)
{
	u32 value;
	int now, lead, along;
	if (!(reg_tmr_sta & FLD_TMR_STA_TMR1))
		return;
	reg_tmr_sta = FLD_TMR_STA_TMR1;
	if (!audio_running)
		return;
	{
		/* local (v1.8): count moments the timer came late (something blocked it):
		 * the speaker holds one level then. Reported with the late samples. */
		static u32 last_tick;
		u32 now_tick = clock_time(), last = last_tick;
		last_tick = now_tick;
		if (last && now_tick - last > 3 * CLOCK_16M_SYS_TIMER_CLK_1MS / 16)
			underruns++;
	}
	/* slide the windows by one sample: the current one leaves, new ones enter */
	if (beep_mode) {
		now = gate_loud(0);
		lead = gate_loud(GATE_LEAD);
		along = gate_loud(GATE_LONG);
		/* 8 kHz table played at 16 kHz: every second value is the mid-point
		 * (smoother than repeating it). >>5 = the factory level at half the PWM period. */
		u32 k = tone_phase >> 1;
		value = audio_neutral;
		if (k + 1 < sizeof(cgd1_factory_beep) - 1) {
			u32 a = cgd1_factory_beep[k];
			if (tone_phase & 1)
				a = (a + cgd1_factory_beep[k + 1]) >> 1;
			tone_phase++;
			value = (a * vol_q16[audio_volume > 5 ? 5 : audio_volume] * 5) >> 5;
		} else
			beep_done = 1;
	} else {
		/* gate_loud() written out: this runs 16000 times a second, next to the unpacking */
		const u16 *r = ring;
		u32 at = ring_read, ready = (ring_write - at) & (RING_SIZE - 1);
		if (ready) {
			value = r[at];
			now = value >> 15;
			value &= 0x7fff;
			ring_read = (at + 1) & (RING_SIZE - 1);
			audio_last = value;
		} else {
			/* Ring empty (main loop late): repeat the last value. Jumping to the
			 * middle level here made an audible bang on the speaker. */
			now = 0;
			value = audio_last;
			underruns++;
		}
		/* Not unpacked yet (the clock is late with it): taken as the present, not as silence.
		 * As silence it switched the speaker off for good after a second (SBC, 2026-12-29). */
		lead = ready > GATE_LEAD ? r[(at + GATE_LEAD) & (RING_SIZE - 1)] >> 15 : now;
		along = ready > GATE_LONG ? r[(at + GATE_LONG) & (RING_SIZE - 1)] >> 15 : now;
	}
	/* Continuous PWM: only the next duty; PWM4 (reference) never changes. */
	reg_pwm_cmp(PWM0_ID) = value;
	lead += gate_lead - now;
	if (lead < 0) lead = 0;
	gate_lead = lead;
	along += gate_long - now;
	if (along < 0) along = 0;
	gate_long = along;
	if (!gate_amp) {
		if (settings.reserved & 0x10) { /* setting: speaker stays on (no switching in silence) */
			gate_amp = 1;
			gpio_write(GPIO_PD4, 1);
		} else if (lead >= GATE_MIN || (now && along >= GATE_MIN)) { /* safety if the short count fell short */
			gate_amp = 1;
			gate_toggles++;
			gpio_write(GPIO_PD4, 1);
		}
	} else if (!along && !now && !(settings.reserved & 0x10)) {
		gate_amp = 0;
		gate_toggles++;
		gpio_write(GPIO_PD4, 0);
	}
}

static __attribute__((noinline)) int audio_foot_stop(void)
{
	/* v1.36: a press counts only when the button is down for 30 ms. Before, the first edge stopped the
	 * alarm: a knock was enough (owner log 30.12 13:13). The button that was down when the sound
	 * began must be let go first. */
	if (!ringing) {
		foot_stop_armed = 0;
		return 0;
	}
	if (gpio_read(GPIO_PA1)) {
		foot_stop_armed = 1;
		foot_up_tick = clock_time();
		return 0;
	}
	if (!foot_stop_armed || !clock_time_exceed(foot_up_tick, 30000))
		return 0;
	foot_stop_armed = 0;
	/* Run the factory first-press action in main context, including snooze. The rest of the press
	 * (short, long) is followed by the button scan, also if it is let go right now. */
	cgd1_app_audio_press();
	foot_pending = 1;
	return 1;
}
void cgd1_audio_service(void)
{
	if (audio_foot_stop())
		return;
	if (audio_running && (!(reg_pwm0_enable & BIT(0)) || !(reg_pwm_enable & BIT(4)))) {
		/* Safety: a sound outputs got switched off while playing (sleep): switch them on again.
		 * (Firmware v1 restarted them every sample, so this never showed there.) */
		reg_clk_en0 |= FLD_CLK0_PWM_EN;
		pwm_start(PWM4_ID);
		pwm_start(PWM0_ID);
		pwm_repairs++;
	}
	if (!audio_running || !pcm_mode)
		return;
	/* Top up before and after the BLE main loop, and before other app
	 * work. The ring holds 128 ms even at the full 32 kHz output rate. */
	for (unsigned i = 0; i < RING_SIZE / 128; i++) {
		if (audio_foot_stop())
			break;
		int result = audio_fill();
		if (result < 0) {
			if (preview_audio) {
				cgd1_stop_audio();
				break;
			}
			/* v1.21: the sound can't be read while an alarm rings: beep instead of going silent */
			u8 irq = irq_disable();
			pcm_mode = 0;
			tone_phase = 0;
			beep_done = 0;
			beep_mode = 1;
			gate_init();
			gpio_write(GPIO_PD4, gate_amp);
			irq_restore(irq);
			audio_why = 6;
			cgd1x_log(17, audio_why, 0);
			break;
		}
		if (!result)
			break;
	}
}

static void audio_cue(void)
{
	if (settings.volume)
		audio_start(2);
}

void cgd1_ota_screen(void)
{
	/* v1.28: the 10 s watchdog starts with the very first step of an update (the main loop feeds it):
	 * a transfer sometimes died at its first block, before the main loop came round. */
	if (!(reg_tmr_ctrl & FLD_TMR_WD_EN)) {
		reg_tmr2_tick = 0;
		reg_tmr_ctrl = (reg_tmr_ctrl & ~FLD_TMR_WD_CAPT) | ((10000 * CLOCK_SYS_CLOCK_1MS >> 18) << 9)
			| FLD_TMR2_EN | FLD_TMR_WD_EN;
	}
	cgd1_stop_audio();
	snooze_at = 0;
	if (upload.state >= 1 && upload.state <= 3)
		upload.state = 5;
	/* v1.30: the screen keeps showing the clock, as on the original firmware (it was 888, then "UP").
	 * Nothing is sent to the display from here: this runs inside the radio's receive callback. */
}
static void nor_command(u8 op, u32 address, const u8 *data, unsigned n)
{
	u8 packet[260];
	u8 enable = 6;
	hal_spi(0, &enable, 1, 0, 0);
	packet[0] = op;
	packet[1] = address >> 16;
	packet[2] = address >> 8;
	packet[3] = address;
	if (n)
		memcpy(packet + 4, data, n);
	hal_spi(0, packet, 4 + n, 0, 0);
	upload.pending = 1;
	upload.busy_tick = clock_time();
}
static COLD void upload_task(void)
{
	u8 status, cmd = 5, data[128];
	u8 fast = spi_dump.active || (upload.state >= 1 && upload.state <= 3);
	unsigned n;
	if (fast != fast_transfer) {
		/* Do not skip connection events while transferring pages. */
		bls_pm_setManualLatency(fast ? 0 : cfg.connect_latency);
		fast_transfer = fast;
	}
	if (upload.pending) {
		hal_spi(0, &cmd, 1, &status, 1);
		if (status & 1) {
			if (clock_time_exceed(upload.busy_tick, NOR_TIMEOUT_US)) {
				upload.state = 5;
				upload.failure = 1;
				upload.pending = 0;
			}
			return;
		}
		upload.pending = 0;
	}
	if (upload.state == 2 && clock_time_exceed(upload.activity_tick, 30000000)) {
		upload.failure = 2;
		upload.state = 5;
	}
	if (upload.state == 1) {
		if (upload.erased < ((upload.length + 4095) & ~4095)) {
			nor_command(0x20, upload_base() + upload.erased, 0, 0);
			upload.erased += 4096;
		} else {
			upload.state = 2;
		}
	} else if (upload.state == 3) {
		n = upload.length - upload.verify;
		if (n > sizeof(data))
			n = sizeof(data);
		if (n) {
			if (cgd1_flash_read(&board, upload_base() + upload.verify, data, n)) {
				upload.state = 5;
				return;
			}
			upload.crc = cgd1_crc32_update(upload.crc, data, n);
			upload.verify += n;
		} else if ((upload.crc ^ 0xffffffff) == upload.expected_crc) {
			struct settings previous = settings;
			u8 previous_storage_ready = settings_ready;
			u32 base = upload_base();
			struct cgd1_audio_decoder check;
			audio_memory = 0;
			if (cgd1_audio_open(&check, audio_read, &base, upload.length)) {
				upload.failure = 4;
				upload.state = 5;
				return;
			}
			if (!upload.slot && upload.length > KEY_OFFSET && slot_room != slot_bytes)
				copy_sector(KEY_SECTOR, SPARE, 4096);
			ringtone_slots[upload.slot].length = upload.length;
			ringtone_slots[upload.slot].crc = upload.expected_crc;
			if (save_slots()) {
				upload.state = 5;
				return;
			}
			settings.slot = upload.slot;
			settings.reserved = upload.legacy_staging ? (settings.reserved & ~0x2c) | 0x40 : (settings.reserved & ~12) | 0x60;
			/* Do not write factory records over an unrelocated staging file.
			 * Its private EEPROM record is committed only after full CRC validation.
			 * Boot migration relocates this now-small-enough file with its journal. */
			if (upload.legacy_staging)
				settings_ready = 0;
			settings.length = upload.length;
			settings.crc = upload.expected_crc;
			if (save_settings()) {
				settings = previous;
				settings_ready = previous_storage_ready;
				upload.state = 5;
			} else {
				upload.state = 4;
				settings_ready = !upload.legacy_staging;
				settings_store();
			}
		} else {
			upload.failure = 3;
			upload.state = 5;
		}
	}
}

static void dump_task(void)
{
	u8 packet[20];
	if (!spi_dump.active)
		return;
	if (!wrk.ble_connected || !RxTxValueInCCC || wrk.ota_is_working) {
		spi_dump.active = 0;
		return;
	}
	for (unsigned burst = 0; burst < 4 && blc_ll_getTxFifoNumber() < 8; burst++) {
		packet[0] = 0x90;
		packet[1] = 0x1f;
		put32(packet + 3, spi_dump.offset);
		if (spi_dump.failed || spi_dump.offset == spi_capacity) {
			packet[2] = spi_dump.failed ? 2 : 1;
			put32(packet + 7, spi_dump.crc ^ 0xffffffff);
			if (!bls_att_pushNotifyData(RxTx_CMD_OUT_DP_H, packet, 11))
				spi_dump.active = 0;
			return;
		}
		if (spi_dump.pos == spi_dump.used) {
			unsigned count = spi_capacity - spi_dump.offset;
			if (count > sizeof(spi_dump.data))
				count = sizeof(spi_dump.data);
			if (cgd1_flash_read(&board, spi_dump.offset, spi_dump.data, count)) {
				spi_dump.failed = 1;
				continue;
			}
			spi_dump.used = count;
			spi_dump.pos = 0;
		}
		unsigned count = spi_dump.used - spi_dump.pos;
		if (count > 13)
			count = 13;
		packet[2] = 0;
		memcpy(packet + 7, spi_dump.data + spi_dump.pos, count);
		if (bls_att_pushNotifyData(RxTx_CMD_OUT_DP_H, packet, 7 + count))
			return;
		spi_dump.crc = cgd1_crc32_update(spi_dump.crc, spi_dump.data + spi_dump.pos, count);
		spi_dump.pos += count;
		spi_dump.offset += count;
	}
}

/* Factory runtime states at 0x8461E0: separate active, delayed and
 * retriggered occurrences from the persistent enabled alarm records. */
static unsigned alarm_runtime_count(u8 state)
{
	unsigned i, count = 0;
	for (i = 0; i < 16; i++)
		if (alarm_run_state[i] && (!state || alarm_run_state[i] == state))
			count++;
	return count;
}
static void alarm_pending_update(void)
{
	unsigned i;
	snooze_at = 0;
	for (i = 0; i < 16; i++) {
		if (alarm_run_state[i] == 2 && (!snooze_at || alarm_run_due[i] < snooze_at))
			snooze_at = alarm_run_due[i];
	}
}
/* Factory 0xE830/E8A0/E8D4/E91C/E95C/E990. Annunciators belong to
 * the UI state, not the audio engine; stopping audio does not clear snooze. */

/* 0x145BC. Port states 1/2/3 map to factory active states 0/1/2. */

/* 0x147B0. Closing occurrences is distinct from stopping the player. */

/* 0x14658: remove delayed/retriggered entries; disable only one-shots. */

/* 0x146A8: initial entries without snooze, not retriggered entries. */

/* 0x146FC(0): all one-shots, but only snooze-enabled repeating entries. */

/* 0x100B8, reached by 0x135A8 (natural end), never by 0x135E8 (STOP). */
static void alarm_finished(void)
{
	cgd1_app_audio_finished();
	audio_cue();
}

/* Factory 0x12D94: 30 ms binding advertisements, restored afterwards.
 * PVVX supplies advertising and GATT; the button/timer state stays local. */

/* Factory 0xE080, called immediately by 0xE158 / 0xE190, then every 500 ms. */

/* Factory 0x13AC4: one expired one-shot per invocation. A snooze-enabled
 * record survives only while its runtime occurrence is still active. */

/* Factory 0x13A04 / 0x13C08. Runtime reset must not erase the event latch. */

/* Factory 0xFD70. SDK binding cancellation is replaced by PVVX BLE. */

/* Factory 0xFDF0, not called until the UP classification interval expires. */

/* Factory 0xFE7C. Do not merge this with explicit/natural audio STOP. */
static void foot_cancel(void)
{
	cgd1_app_cancel();
}
/* Factory 0xFF2C. Pairing is adapted to the existing PVVX BLE stack. */

static COLD void foot_reset(void)
{
	cgd1_stop_audio();
	for (unsigned i = 0; i < 16; i++) {
		struct cgd1_app_alarm empty = {0};
		struct alarm stored = {0};
		flash_write_cfg(&stored, ALARM_ID + i, sizeof(stored));
		cgd1_app_alarm_set(i, &empty);
	}
	settings.brightness = 10;
	settings.volume = 5;
	settings.language = 0;
	settings.reserved &= 0x60;
	memcpy(&cfg, &def_cfg, sizeof(cfg));
	flash_write_cfg(&cfg, EEP_ID_CFG, sizeof(cfg));
	wrk.utc_time_sec = 0x5c29cc80ul + 80 * 360;
	wrk.utc_time_sec_tick = clock_time();
	for (unsigned i = 0; i < 4; i++) {
		rtc_set_utime(wrk.utc_time_sec);
		if (!rtc_fault)
			break;
		sleep_us(500000);
	}
	night.start = 21 * 60;
	night.end = 6 * 60;
	night.enabled = 1;
	night.brightness = 5;
	light_seconds = 8;
	flash_write_cfg(&night, 0x61, sizeof(night));
	flash_write_cfg(&light_seconds, 0x62, 1);
	board.darkness = 0;
	flash_write_cfg(&board.darkness, 0x6f, 1);
	lcd_mode_dirty = 1;
	{
		static const u8 no_beep[4] = { 0, 8, 22, 2 };
		u8 out[4];
		cgd1x_chime_command(no_beep, 4, out);
	}
	if (pin.code) { /* the way back in after a forgotten PIN */
		u32 none = 0;
		flash_write_cfg(&none, PIN_ID, sizeof(none));
	}
	memset(&pin, 0, sizeof(pin));
	save_settings();
	settings_sync();
}
/* Factory 0xFFC8, 0x13918 and 0x13A04/0x13C08. */

/* Factory 0x103F0: latch the first falling edge before the pin can be
 * released again. The main loop owns all I2C, flash and audio operations. */
_attribute_ram_code_ void cgd1_foot_irq(void)
{
	if (!(reg_irq_src & FLD_IRQ_GPIO_EN))
		return;
	reg_irq_src = FLD_IRQ_GPIO_EN;
	if (initialized) {
		reg_gpio_pa_irq_en &= (u8)~BIT(1);
		foot_pending = 1;
	}
}


static void audio_time_task(void)
{
	u32 seconds;
	if (preview_audio && audio_running && !beep_mode && !wrk.ble_connected) {
		/* v1.21: the phone that asked for the sample is gone: it repeated until the button */
		cgd1_stop_audio();
		return;
	}
	if (!ringing || (preview_audio && !beep_mode))
		return;
	/* Factory playback duration is independent of RTC synchronization. */
	seconds = (u32)(clock_time() - ring_tick) / CLOCK_16M_SYS_TIMER_CLK_1S;
	if (!seconds)
		return;
	ring_tick += seconds * CLOCK_16M_SYS_TIMER_CLK_1S;
	if (seconds < ring_seconds) {
		ring_seconds -= seconds;
		return;
	}
	ring_seconds = 0;
	{
		u8 preview = preview_audio;
		cgd1_stop_audio();
		if (!preview)
			alarm_finished();
	}
}
int cgd1_busy(void)
{
	return settings_pending || ringing || audio_running || cgd1_app_busy() || cgd1_transfer_busy();
}
struct __attribute__((packed)) hist_rec { u32 at; s16 t; u16 h; };
static u32 hist_head;          /* next index to write (0..HIST_TOTAL-1) */
static u32 hist_count;         /* records stored */
static u32 hist_last;          /* last stored epoch */
static u8 hist_on, hist_ready;
static u32 hist_base(void) { return spi_capacity - HIST_BYTES; }
static int hist_read(u32 index, struct hist_rec *r)
{
	return cgd1_flash_read(&board, hist_base() + index * 8, (u8 *)r, 8);
}
static void hist_scan(void)
{
	struct hist_rec r;
	u32 i, best = 0, best_at = 0, n = 0, bad = 0, edge = HIST_TOTAL;
	u8 used, first_used = 0, before = 0;
	hist_ready = 0;
	if (!nor_ok || spi_capacity < 0x100000)
		return;
	if (flash_read_cfg(&hist_on, 0x6e, 1) != 1 || hist_on > 1)
		hist_on = 1;
	for (i = 0; i < HIST_TOTAL; i++) {
		if (hist_read(i, &r))
			return;
		used = r.at != 0xffffffff;
		if (!i)
			first_used = used;
		else if (before && !used)
			edge = i; /* first free place after the records */
		before = used;
		if (!used)
			continue;
		if (r.at < 1700000000u || r.at > 2100000000u || r.at % HIST_STEP) {
			bad++;
			continue;
		}
		n++;
		if (r.at >= best_at) { best_at = r.at; best = i; }
	}
	if (before && !first_used)
		edge = 0;
	if (bad > n) {
		/* leftovers from the old ringtone area: clear the history area once.
		 * v1.21: one damaged record no longer erases the whole history. */
		for (i = 0; i < HIST_SECTORS; i++)
			cgd1_flash_erase(&board, hist_base() + i * 4096);
		hist_count = hist_last = hist_head = 0;
		hist_ready = 1;
		return;
	}
	hist_count = n + bad;
	hist_last = best_at;
	/* v1.21: write next at the free place, not after the latest time: after the clock was set
	 * back (summer time) that pointed into written records. */
	hist_head = !n ? 0 : edge < HIST_TOTAL ? edge : (best + 1) % HIST_TOTAL;
	hist_ready = 1;
}
static COLD void hist_task(void)
{
	struct hist_rec r;
	u32 now;
	if (!hist_ready || !hist_on || !cgd1_sensor_ready() || audio_running || cgd1_transfer_busy())
		return;
	now = cgd1_app_epoch();
	if (now < 1700000000u || now / HIST_STEP == hist_last / HIST_STEP)
		return;
	if (hist_head % HIST_PER_SECTOR == 0) {
		if (cgd1_flash_erase(&board, hist_base() + hist_head * 8))
			return;
		/* v1.21: subtract only what this sector really held. It took off 512 even when the
		 * sector was still empty: after 10.7 days the count fell to 0 and the app read nothing. */
		if (hist_count > HIST_TOTAL - HIST_PER_SECTOR)
			hist_count = HIST_TOTAL - HIST_PER_SECTOR;
	}
	r.at = now / HIST_STEP * HIST_STEP;
	r.t = measured_data.temp;
	r.h = (u16)measured_data.humi;
	if (cgd1_flash_write(&board, hist_base() + hist_head * 8, (const u8 *)&r, 8))
		return;
	hist_last = r.at;
	hist_head = (hist_head + 1) % HIST_TOTAL;
	if (hist_count < HIST_TOTAL)
		hist_count++;
}
/* [index LE16] -> up to 2 records, index 0 = newest. */
static unsigned hist_command_read(const u8 *p, unsigned n, u8 *out)
{
	u32 k, idx;
	unsigned size = 0;
	if (n != 2 || !hist_ready)
		return 0;
	idx = p[0] | (p[1] << 8);
	for (k = 0; k < 1 && idx + k < hist_count; k++) { /* one record: 5 + 8 bytes fits the 20-byte answer */
		struct hist_rec r;
		u32 at = (hist_head + HIST_TOTAL - 1 - idx - k) % HIST_TOTAL;
		if (hist_read(at, &r))
			break;
		memcpy(out + size, &r, 8);
		size += 8;
	}
	return size;
}

int cgd1_pin_blocks(void)
{
	ensure_board();
	return cgd1_pin_locked(&pin);
}
void cgd1_pin_connected(void)
{
	pin.unlocked = 0;
	pin_tick = clock_time();
	memset(&pin_link, 0, sizeof(pin_link));
}
/* The key exchange blocks the main loop for about a second per step (the link itself runs on
 * interrupts, as in the library's own pairing), so never while a sound plays. */
static void pin_link_task(void)
{
	if (pin_link.state != 2 && pin_link.state != 3)
		return;
	if (!wrk.ble_connected || ringing || audio_running) {
		if (!wrk.ble_connected)
			pin_link.state = 0;
		return;
	}
	if (pin_link.state == 2) {
		uECC_set_rng(pin_rng);
		pin_link.state = uECC_make_key(pin_link.pub, pin_link.priv) ? 3 : 0;
	} else {
		u8 shared[32];
		if (uECC_shared_secret(pin_link.peer, pin_link.priv, shared))
			cgd1_pin_derive(&pin_link, shared, aes_encrypt);
		else
			pin_link.state = 0;
	}
}

/* v1.26: the backup is read by the running firmware (read only). Before, the clock's firmware
 * was replaced by a helper for it and brought back afterwards. */
static u32 dump_addr, dump_left;
void cgd1_dump_start(u32 addr, u32 size)
{
	if (addr >= 0x80000 || size > 0x80000 - addr)
		return;
	dump_addr = addr;
	dump_left = size;
	bls_pm_setManualLatency(0);
}
static void backup_task(void)
{
	u8 packet[20];
	if (!wrk.ble_connected || cgd1_pin_locked(&pin))
		dump_left = 0;
	while (dump_left && blc_ll_getTxFifoNumber() < 9) {
		u32 n = dump_left < 16 ? dump_left : 16;
		packet[0] = 0xd4;
		packet[1] = dump_addr;
		packet[2] = dump_addr >> 8;
		packet[3] = dump_addr >> 16;
		flash_read_page(dump_addr, n, packet + 4);
		if (bls_att_pushNotifyData(RxTx_CMD_OUT_DP_H, packet, n + 4) != BLE_SUCCESS)
			break;
		dump_addr += n;
		dump_left -= n;
		if (!dump_left)
			bls_pm_setManualLatency(cfg.connect_latency);
	}
}

void cgd1_task(void)
{
	if (!initialized)
		return;
	/* A phone without the code must not keep the clock's only connection. */
	if (wrk.ble_connected && cgd1_pin_locked(&pin)
		&& clock_time_exceed(pin_tick, CGD1_PIN_WAIT * 1000000)) {
		pin_tick = clock_time();
		bls_ll_terminateConnection(0x13);
	}
	if (!wrk.ota_is_working)
		pin_link_task();
	if (wrk.ota_is_working) {
		dump_left = 0;
		if (ringing)
			cgd1_stop_audio();
		/* v1.31: the clock goes on during an update, as on the original firmware (minutes, colon).
		 * From the main loop only, never from the radio's receive callback. */
		if (last_second != wrk.utc_time_sec) {
			last_second = wrk.utc_time_sec;
			cgd1_app_show_time(last_second);
			cgd1_app_second();
			lcd();
			update_lcd();
		}
		return;
	}
	backup_task();
	settings_sync();
	light_update();
	cgd1_app_poll(!!wrk.ble_connected, ringing);
	u8 pressed = !gpio_read(GPIO_PA1);
	if (cgd1_transfer_busy()) {
		foot_pending = 0;
		if (!pressed)
			reg_gpio_pa_irq_en |= BIT(1);
	} else {
		if (foot_pending) {
			foot_pending = 0;
			if (ringing) { /* see audio_foot_stop */
				foot_touches++;
				reg_gpio_pa_irq_en |= BIT(1);
			} else
				cgd1_app_button_irq();
		}
		cgd1_app_button_poll();
	}
	last_button = pressed;
	upload_task();
	dump_task(); /* 1.26 lost this call */
	if (deferred_disconnect) {
		if (cgd1_transfer_busy()) {
			deferred_disconnect_tick = clock_time();
		} else if (clock_time_exceed(deferred_disconnect_tick, 2000000)
			&& !blc_ll_getTxFifoNumber()) {
			/* Let the final CRC/status notifications drain before the alarm disconnects. */
			deferred_disconnect = 0;
			bls_ll_terminateConnection(0x13);
		}
	}
	audio_time_task();
	if (beep_done) {
		u8 preview = preview_audio;
		if (!preview && ringing && ring_seconds > 1) {
			/* local: an alarm that fell back to beeps keeps beeping until its ring time ends */
			u8 irq = irq_disable();
			tone_phase = 0; beep_done = 0;
			irq_restore(irq);
		} else {
			cgd1_stop_audio();
			if (!preview)
				alarm_finished();
		}
	}
	cgd1_audio_service();
	if (names_save_pending && !audio_running && !cgd1_transfer_busy()) {
		u8 m = names_save_pending;
		names_save_pending = 0;
		for (unsigned k = 0; k < 2; k++)
			if (m & (1 << k))
				flash_write_cfg(&ringtone_names[k], NAME_ID + k, sizeof(ringtone_names[k]));
	}
	if (darkness_save_pending && !audio_running && !cgd1_transfer_busy()) {
		darkness_save_pending = 0;
		flash_write_cfg(&board.darkness, 0x6f, 1);
	}
	if (settings_save_pending && !audio_running && !cgd1_transfer_busy()) {
		settings_save_pending = 0;
		save_settings();
	}
	if (last_second != wrk.utc_time_sec) {
		last_second = wrk.utc_time_sec;
		if (migration_pending && !light_level && !cgd1_transfer_busy() && !cgd1_storage_migrate()) {
			migration_pending = 0;
			settings_ready = 1;
			settings_store();
		}
		if (!rtc_valid)
			init_rtc();
		if (rtc_valid)
			cgd1x_dst_second(wrk.utc_time_sec);
		cgd1_app_time(wrk.utc_time_sec, rtc_valid);
		if (rtc_valid) {
			u8 loud = cgd1x_chime_second(wrk.utc_time_sec);
			if (loud) {
				u8 volume = settings.volume;
				settings.volume = loud;
				audio_cue();
				settings.volume = volume;
			}
		}
		cgd1_app_second();
		cgd1_app_measurement(measured_data.temp, measured_data.humi, cg_sensor_valid);
		lcd_flg.b.ext_data_buf = 0;
		SET_LCD_UPDATE();
	}
	for (unsigned i = 0; i < 16; i++) {
		uint32_t deadline;
		alarm_run_state[i] = cgd1_app_runtime(i, &deadline);
		alarm_run_due[i] = deadline;
	}
	light_update();
	if (settings_pending && !light_level && !ringing && !audio_running
		&& !cgd1_transfer_busy() && clock_time_exceed(settings_save_tick, 1000000))
	{
		/* The GPIO is low for the entire internal/NOR persistence step.
		 * No flash programming occurs during the live slider preview. */
		light(0);
		if (!save_settings())
		{
			settings_pending = 0;
		}
		settings_save_tick = clock_time();
	}
	cgd1x_task();
	hist_task();
	alarm_ui = cgd1_app_screen();
	alarm_event = cgd1_app_event();
	snooze_at = cgd1_app_snooze();
	{
		/* v1.35: wake when the next second begins. It was one second after the last pass, and the radio's
		 * own wake-ups (every 2.5 s) came in between: the colon blinked after 0.5, 1 or 1.5 s. */
		u32 now = clock_time(), wake = wrk.utc_time_sec_tick + wrk.utc_time_tick_step + CLOCK_16M_SYS_TIMER_CLK_1MS;
		s32 left = wake - now;
		if (left < 4 * CLOCK_16M_SYS_TIMER_CLK_1MS)
			wake = now + 4 * CLOCK_16M_SYS_TIMER_CLK_1MS; /* too near to sleep until then */
		else if (left > 1100 * CLOCK_16M_SYS_TIMER_CLK_1MS)
			wake = now + 1000 * CLOCK_16M_SYS_TIMER_CLK_1MS;
		bls_pm_setAppWakeupLowPower(wake, 1);
	}
}

/* PVVX command 90: request [subcommand,payload], notification
 * [90,subcommand,status,payload]. Status: 0 OK, 1 format/range,
 * 2 busy, 3 unavailable/I/O. Max request fits the default ATT MTU. */
/* v1.45: for size (0.75 KB less). no-jump-tables is a must, see MakeCGD1. */
__attribute__((optimize("Os", "no-jump-tables")))
unsigned cgd1_command(const u8 *p, unsigned n, u8 *out, unsigned capacity)
{
	u8 sub, error = 1;
	unsigned size = 3;
	ensure_board();
	if (!n || capacity < 20)
		return 0;
	sub = *p++;
	if (sub == 0x11 || sub == 0x13)
		upload.activity_tick = clock_time();
	n--;
	out[0] = 0x90;
	out[1] = sub;
	if (cgd1_pin_locked(&pin) && sub != 0x4a && sub != 0x4b && sub != 0x4c) {
		out[2] = 5; /* PIN needed */
		return 3;
	}
	if (wrk.ota_is_working) {
		out[2] = 2;
		return 3;
	}
	if (cgd1_transfer_busy()) {
		u8 read_only = (!n && (sub == 0 || sub == 1 || sub == 7 || sub == 0x17
			|| sub == 0x18 || sub == 0x19 || sub == 0x1c || sub == 0x1d))
			|| (sub == 3 && n == 1);
		u8 transfer = spi_dump.active ? (sub == 0x1e && n == 1 && !p[0]) :
			(sub == 0x11 || sub == 0x12 || sub == 0x13 || sub == 0x14 || sub == 0x15 || sub == 0x16);
		if (!read_only && !transfer) {
			out[2] = 2;
			return 3;
		}
	}
	switch (sub) {
	case 0: /* status */
		if (n)
			break;
		out[3] = 1;
		out[4] = revision;
		out[5] = rtc_valid;
		out[6] = rtc_fault;
		out[7] = nor_ok;
		out[8] = ringing;
		out[9] = upload.state;
		put32(out + 10, underruns);
		{
			u32 length, crc = 0;
			flash_read_page(0x18, 4, (u8 *)&length);
			if (length >= 32 && length <= 0x20000)
				flash_read_page(length - 4, 4, (u8 *)&crc);
			put32(out + 14, crc);
		}
		size = 18;
		error = 0;
		break;
	case 1: /* get settings */
		if (n)
			break;
		memcpy(out + 3, &settings, sizeof(settings));
		out[10] &= 3; /* Expose h12 and alarm-master state, hide time-resync bit. */
		size += sizeof(settings);
		error = 0;
		break;
	case 2: /* brightness, volume, language, reserved LE16=0, optional h12 */
		if ((n == 5 || (n == 6 && p[5] <= 1)) && p[0] <= 10 && p[1] <= 5 && p[2] <= 3) {
			struct settings previous = settings;
			if (p[3] || p[4])
				break;
			if (upload.state >= 1 && upload.state <= 3) {
				error = 2;
				break;
			}
			if (audio_running) {
				/* local (v1.8): while a sound plays, keep the change now and save it when the
				 * sound stops (a flash write would cut the sound). Was "busy". */
				settings.brightness = p[0];
				settings.volume = p[1];
				settings.language = p[2];
				settings.time_reserved = 0;
				if (n == 6)
					settings.reserved = (settings.reserved & 0xfe) | p[5];
				settings_save_pending = 1;
				error = 0;
				break;
			}
			if (settings.brightness != p[0] && light_level)
			{
				light(p[0]);
			}
			settings.brightness = p[0];
			settings.volume = p[1];
			settings.language = p[2];
			settings.time_reserved = 0;
			if (n == 6)
				settings.reserved = (settings.reserved & 0xfe) | p[5];
			error = save_settings() ? 3 : 0;
			if (error)
				settings = previous;
			light_task();
			last_alarm_minute = 0xffffffff;
		}
		break;
	case 3: /* read alarm by index */
		if (n == 1 && p[0] < 16) {
			out[3] = p[0];
			struct alarm stored;
			alarm_export(p[0], &stored);
			memcpy(out + 4, &stored, 5);
			out[8] = snooze_flag(stored.snooze);
			/* local: the one-time alarm's date and time (local seconds), 0 for repeating */
			out[9] = stored.once_at; out[10] = stored.once_at >> 8;
			out[11] = stored.once_at >> 16; out[12] = stored.once_at >> 24;
			size = 13;
			error = 0;
		}
		break;
	case 4: /* index, enabled, hour, minute, weekday mask, 1 = snooze, 2 = a timer (v1.41), + 16 = no soft start (v1.44) */
		if ((n == 6 || n == 10) && p[0] < 16 && p[1] <= 1 && p[2] < 24 && p[3] < 60
			&& p[4] < 128 && (p[5] & 0xef) <= 2) {
			if (audio_running || (upload.state >= 1 && upload.state <= 3)) {
				error = 2;
				break;
			}
			if (p[1] && !rtc_valid) {
				error = 4;
				break;
			}
			struct alarm updated;
			memset(&updated, 0, sizeof(updated));
			memcpy(&updated, p + 1, 5);
			updated.snooze = snooze_kept(p[5]);
			if (updated.enabled && !updated.days) {
				updated.once_at = cgd1_app_alarm_stamp(updated.hour, updated.minute);
				/* local: optional date from the app (local seconds at that day's alarm time) */
				if (n == 10) {
					u32 at = p[6] | (p[7] << 8) | (p[8] << 16) | ((u32)p[9] << 24);
					if (at > updated.once_at || p[5] == 2) /* a timer: exactly then */
						updated.once_at = at;
				}
			} else if (n == 10) {
				/* v1.21: keep a switched-off alarm's date, so switching it on again keeps the day.
				 * v1.43: a repeating one: the time it skips, see skips() in cgd1_alarm.c */
				updated.once_at = p[6] | (p[7] << 8) | (p[8] << 16) | ((u32)p[9] << 24);
			}
			error = flash_write_cfg(&updated, ALARM_ID + p[0], sizeof(updated)) == sizeof(updated) ? 0 : 3;
			if (!error) {
				alarm_import(p[0], &updated);
				settings_store();
				alarm_run_state[p[0]] = 0;
				alarm_pending_update();
				if (!alarm_runtime_count(0) && !preview_audio) {
					cgd1_stop_audio();
					alarm_event = 0;
				}
				last_alarm_minute = 0xffffffff;
				SET_LCD_UPDATE();
				cgd1x_log(13, p[1] ? p[2] : 0xff, p[1] ? p[3] : p[0]);
			}
		}
		break;
	case 5: /* play / stop */
		if (n == 1 && p[0] <= 2) {
			if (upload.state >= 1 && upload.state <= 3) {
				error = 2;
				break;
			}
			if (p[0] == 2)
				audio_cue();
			else if (p[0])
				audio_start(1);
			else {
				u8 preview = preview_audio;
				cgd1_stop_audio();
				if (!preview)
					foot_cancel();
			}
			if (p[0] && ringing) {
				preview_audio = 1;
				alarm_blink = 0;
				SET_LCD_UPDATE();
			}
			error = !p[0] || ringing ? 0 : 3;
			out[3] = audio_why; /* local: 0 = the sound played, else why it beeped */
			size = 4;
		}
		break;
	case 6: /* Hardware diagnostics, also usable as raw Telink command 90 06. */
		if (n)
			break;
		out[3] = revision;
		out[4] = board.model;
		out[5] = board.rtc_model;
		out[6] = lcd_i2c_addr >> 1;
		out[7] = lcd_error;
		out[8] = light_level;
		out[9] = !gpio_read(GPIO_PA1);
		out[10] = last_i2c_address;
		out[11] = last_i2c_error;
		size = 12;
		error = 0;
		break;
	case 7: /* Master alarm enable: empty request reads, [1,enabled] writes. */
		if (n == 2 && p[0] == 1 && p[1] <= 1) {
			struct settings previous = settings;
			if (audio_running || (upload.state >= 1 && upload.state <= 3)) {
				error = 2;
				break;
			}
			if (p[1])
				settings.reserved &= (u8)~2;
			else {
				settings.reserved |= 2;
				snooze_at = 0;
				cgd1_stop_audio();
			}
			error = save_settings() ? 3 : 0;
			if (error)
				settings = previous;
			else {
				cgd1_app_master(p[1]);
				out[3] = !(settings.reserved & 2);
				last_alarm_minute = 0xffffffff;
				SET_LCD_UPDATE();
			}
			size = 4;
		} else if (!n) {
			out[3] = !(settings.reserved & 2);
			size = 4;
			error = 0;
		}
		break;
	case 0x10: /* begin upload, sizeLE32, CRC32LE */
		if ((n == 8 || (n == 9 && p[8] <= 2)) && le32(p) && !slot_long(n == 8 || p[8] != 1, le32(p))) {
			if (!nor_ok) {
				error = 3;
				break;
			}
			if (upload.state >= 1 && upload.state <= 3) {
				error = 2;
				break;
			}
			cgd1_stop_audio();
			cgd1_app_preview_light(0);
			memset(&upload, 0, sizeof(upload));
			upload.state = 1;
			bls_pm_setManualLatency(0);
			fast_transfer = 1;
			upload.activity_tick = clock_time();
			/* Old slots both lie below 0x80000: first write B preserves them. */
			upload.slot = n == 9 && p[8] ? p[8] - 1 :
				(settings.reserved & 0x40) ? settings.slot ^ 1 : 1;
			if (n == 9 && p[8] && settings.length) {
				u32 active = sound_base();
				u32 start = slot_base(upload.slot);
				u32 end = start + ((le32(p) + 4095) & ~4095);
				if (start < active + settings.length && end > active) {
					struct settings previous = settings;
					settings.length = 0;
					settings.crc = 0;
					if (save_settings()) {
						settings = previous;
						error = 3;
						upload.state = 5;
						break;
					}
				}
			}
			if (!(n == 9 && p[8]) && !(settings.reserved & 0x20) && settings.length) {
				u32 old = sound_base();
				u32 end = slot_base(upload.slot) + ((le32(p) + 4095) & ~4095);
				if (slot_base(upload.slot) < old + settings.length && end > old) {
					/* An oversized old half-bank cannot be relocated before upload.
					 * Stage in the inactive OLD half; keep the current ringtone until
					 * CRC and header verification have completed. */
					if ((settings.reserved & 0x40) && upload.slot != settings.slot) {
						upload.legacy_staging = 1;
					} else {
						upload.state = 5;
						upload.failure = 5;
						error = 5;
						break;
					}
				}
			}
				ringtone_slots[upload.slot].length = 0;
			/* v1.39: a long sound and one in slot 1 can't both stay. */
			if ((upload.slot ? ringtone_slots[0].length : le32(p)) > slot_bytes)
				ringtone_slots[!upload.slot].length = 0;
			if (save_slots()) {
				upload.state = 5;
				error = 3;
				break;
			}
			upload.length = le32(p);
			upload.expected_crc = le32(p + 4);
			upload.crc = 0xffffffff;
			error = 0;
		}
		break;
	case 0x11: /* offsetLE32 + 1..14 PCM bytes; poll pending before next write */
		if (n >= 5 && n <= 18) {
			u32 offset = le32(p);
			unsigned count = n - 4;
			if (upload.state != 2 || upload.pending || upload.streaming) {
				error = 2;
				break;
			}
			if (offset != upload.received || count > upload.length - offset
				|| (offset & 255) + count > 256)
				break;
			nor_command(2, upload_base() + offset, p + 4, count);
			upload.received += count;
			error = 0;
		}
		break;
	case 0x15: /* Stream offsetLE32 + 1..14 PCM bytes, one ACK per page via 13. */
		if (n >= 5 && n <= 18) {
			u32 offset = le32(p);
			unsigned count = n - 4;
			upload.activity_tick = clock_time();
			if (upload.state != 2 || upload.pending) {
				error = 2;
				break;
			}
			if (offset < upload.received && count <= upload.received - offset)
				return 0;
			if (offset > upload.received) {
				/* local (v2): a piece is missing (dropped while busy). Keep the transfer and
				 * ignore pieces until the app resends from upload.received (it reads it with 0x13). */
				upload.gaps++;
				error = 6;
				break;
			}
			if (offset != upload.received || offset > upload.length
				|| count > upload.length - offset || upload.page_used + count > 256) {
				upload.state = 5;
				upload.failure = 6;
				break;
			}
			upload.streaming = 1;
			memcpy(upload.page + upload.page_used, p + 4, count);
			upload.page_used += count;
			upload.received += count;
			if (upload.page_used == 256 || upload.received == upload.length) {
				nor_command(2, upload_base() + upload.received - upload.page_used,
					upload.page, upload.page_used);
				upload.page_used = 0;
			}
			/* No notification storm: ordered offsets + page status + final CRC. */
			return 0;
		}
		break;
	case 0x16: /* Upload capabilities; supported by firmware >= 6.7. */
		if (!n) {
			out[3] = 2;
			out[4] = 14;
			out[5] = 0;
			out[6] = 1; /* LE16: page size 256. */
			size = 7;
			error = 0;
		}
		break;
	case 0x18: /* SPI JEDEC, geometry, supported codec/rate bitmap. */
		if (!n) {
			memcpy(out + 3, spi_jedec, 3);
			put32(out + 6, spi_capacity);
			put32(out + 10, slot_room);
			out[14] = (u8)CGD1_CODEC_MASK;
			out[15] = (u8)(CGD1_CODEC_MASK >> 8);
			out[16] = 127; /* bits 0..6: 4 / 8 / 16 / 32 / 24 / 40 / 41 kHz. */
			out[17] = 1; /* CGDA container version. */
			size = 18;
			error = nor_ok ? 0 : 3;
		}
		break;
	case 0x1e: /* External SPI NOR dump: begin=1, cancel=0. */
		if (n == 1 && p[0] <= 1) {
			if (p[0]) {
				if (!nor_ok || ringing || cgd1_transfer_busy()) {
					error = 2;
					break;
				}
				cgd1_app_preview_light(0);
				memset(&spi_dump, 0, sizeof(spi_dump));
				spi_dump.crc = 0xffffffff;
				spi_dump.active = 1;
				bls_pm_setManualLatency(0);
				fast_transfer = 1;
			} else {
				spi_dump.active = 0;
			}
			put32(out + 3, spi_capacity);
			size = 7;
			error = 0;
		}
		break;
	case 0x1d: /* Active ringtone: 0 slot A, 1 slot B. */
		if (!n || (n == 1 && p[0] <= 1)) {
			if (n) {
				if (ringing || cgd1_transfer_busy()) {
					error = 2;
					break;
				}
				error = select_ringtone_slot(p[0]);
				if (error)
					break;
			}
			out[3] = settings.slot;
			out[4] = !!ringtone_slots[0].length;
			out[5] = !!ringtone_slots[1].length;
			ringtone_info(out + 6); /* v1.23: kHz, tuned */
			size = 8;
			error = 0;
		}
		break;
	case 0x1b: /* Preview a volume without persisting slider changes. */
		if (n == 1 && p[0] >= 1 && p[0] <= 5) {
			if (upload.state >= 1 && upload.state <= 3) {
				error = 2;
				break;
			}
			u8 volume = settings.volume;
			settings.volume = p[0];
			audio_cue();
			settings.volume = volume;
			error = 0;
		}
		break;
	case 0x1c: /* Backlight timeout, seconds 0..30, persistent. */
		if (n <= 1 && (!n || p[0] <= 30)) {
			if (n) {
				u8 previous = light_seconds;
				light_seconds = p[0];
				if (flash_write_cfg(&light_seconds, 0x62, 1) != 1) {
					light_seconds = previous;
					error = 3;
					break;
				}
			}
			settings_sync();
			if (!light_seconds) {
				cgd1_app_preview_light(0);
			}
			settings_store();
			out[3] = light_seconds;
			size = 4;
			error = 0;
		}
		break;
	case 0x1a: /* Live day brightness; persist only after preview is off. */
		if (!n || (n == 1 && p[0] <= 10))
		{
			if (cgd1_transfer_busy() || audio_running)
			{
				error = 2;
				break;
			}
			if (n && settings.brightness != p[0])
			{
				settings.brightness = p[0];
				settings_pending = 1;
				settings_save_tick = clock_time();
			}
			settings_sync();
			cgd1_app_preview_light(settings.brightness);
			error = 0;
		}
		break;
	case 0x19: /* Persistent night backlight schedule; local PVVX clock. */
		if (!n || (n == 6 && p[0] <= 1 && p[1] <= 10
			&& (p[2] | p[3] << 8) < 1440 && (p[4] | p[5] << 8) < 1440)) {
			error = 0;
			if (n) {
				if (audio_running || (upload.state >= 1 && upload.state <= 3)) {
					error = 2;
					break;
				}
				u16 start = p[2] | p[3] << 8;
				u16 end = p[4] | p[5] << 8;
				u8 old[sizeof(night)];
				memcpy(old, &night, sizeof(night));
				night.enabled = p[0];
				night.brightness = p[1];
				night.start = start;
				night.end = end;
				if (flash_write_cfg(&night, 0x61, sizeof(night)) != sizeof(night)) {
					memcpy(&night, old, sizeof(night));
					error = 3;
				}
				light_task();
				settings_store();
			}
			out[3] = settings.brightness;
			out[4] = night.enabled;
			out[5] = night.brightness;
			out[6] = night.start;
			out[7] = night.start >> 8;
			out[8] = night.end;
			out[9] = night.end >> 8;
			size = 10;
		}
		break;
	case 0x17: /* Runtime clock and nearest armed deadline, native PVVX time. */
		if (!n) {
			u32 next = cgd1_app_next();
			out[3] = rtc_valid;
			out[4] = rtc_fault;
			out[5] = !(settings.reserved & 2);
			out[6] = ringing;
			out[7] = !!snooze_at;
			put32(out + 8, wrk.utc_time_sec);
			put32(out + 12, next);
			size = 16;
			error = 0;
		}
		break;
	case 0x12: /* begin readback verification */
		if (n)
			break;
		if (upload.state != 2 || upload.pending || upload.received != upload.length || upload.page_used) {
			error = 2;
			break;
		}
		upload.state = 3;
		error = 0;
		break;
	case 0x13: /* progress */
		if (n)
			break;
		out[3] = upload.state;
		out[4] = upload.pending;
		put32(out + 5, upload.received);
		put32(out + 9, upload.erased);
		put32(out + 13, upload.verify);
		out[17] = upload.failure;
		out[18] = upload.gaps; /* local (v2): pieces that arrived out of order */
		size = 19;
		error = 0;
		break;
	case 0x44: /* Local: history [] read state, [0/1] turn off/on. Answer: on, ready, count LE32, step LE16. */
		if (n == 1 && p[0] <= 1) {
			hist_on = p[0];
			flash_write_cfg(&hist_on, 0x6e, 1);
			cgd1x_log(16, hist_on, 0);
		}
		if (n <= 1) {
			out[3] = hist_on; out[4] = hist_ready;
			out[5] = hist_count; out[6] = hist_count >> 8; out[7] = hist_count >> 16; out[8] = hist_count >> 24;
			out[9] = HIST_STEP & 0xff; out[10] = HIST_STEP >> 8;
			size = 11;
			error = 0;
		}
		break;
	case 0x45: /* Local: history records [index LE16], 0 = newest; answer index + up to 2 x 8 bytes. */
		if (n == 2) {
			out[3] = p[0]; out[4] = p[1];
			size = 5 + hist_command_read(p, n, out + 5);
			error = 0;
		}
		break;
	case 0x40: /* Local: event log entry by index (0 = oldest of 30). */
		if (n == 1 && p[0] < 30) {
			out[3] = p[0];
			size = 4 + cgd1x_log_read(p[0], out + 4);
			error = 0;
		}
		break;
	case 0x41: /* Local: Bluetooth preference, drift calibration state. */
		if (!n) {
			size = 3 + cgd1x_status(out + 3);
			error = 0;
		}
		break;
	case 0x43: /* Local: snooze [] read, [default 0/1, minutes 1..30] write. */
		{
			unsigned k = cgd1x_snooze_command(p, n, out + 3);
			if (k) {
				size = 3 + k;
				error = 0;
			}
		}
		break;
	case 0x46: /* Local (v1.11): speaker. [] read, [0/1] 1 = switch off in silence (default).
	           * Reply: gate on, sound playing, speaker on now, switches since start LE16, why it beeped. */
		if (n <= 1 && (!n || p[0] <= 1)) {
			if (n) {
				u8 want = p[0] ? (settings.reserved & ~0x10) : (settings.reserved | 0x10);
				if (want != settings.reserved) {
					settings.reserved = want;
					if (audio_running)
						settings_save_pending = 1;
					else
						save_settings();
				}
			}
			out[3] = !(settings.reserved & 0x10);
			out[4] = audio_running;
			out[5] = gate_amp;
			out[6] = gate_toggles;
			out[7] = gate_toggles >> 8;
			out[8] = audio_why;
			/* v1.12: hardware state, to see why a playing sound can be silent */
			out[9] = reg_gpio_pd_out;          /* bit 4 = speaker amplifier enable */
			out[10] = reg_gpio_pc_gpio;        /* bit 0 PC0, bit 1 PC1: 1 = plain GPIO (not PWM) */
			out[11] = reg_pwm_enable;          /* bit 4 = PWM4 (reference) */
			out[12] = reg_pwm0_enable;         /* bit 0 = PWM0 (sound) */
			out[13] = reg_pwm_cmp(PWM0_ID);
			out[14] = reg_pwm_cmp(PWM0_ID) >> 8;
			out[15] = reg_pwm_max(PWM0_ID);
			out[16] = reg_pwm_max(PWM0_ID) >> 8;
			out[17] = reg_pwm_cmp(PWM4_ID);   /* reference duty, low byte */
			out[18] = reg_pwm_invert;
			out[19] = pwm_repairs;             /* v1.13: outputs switched on again (was PWM0 mode) */
			size = 20;                         /* one 20-byte notification */
			error = 0;
		}
		break;
	case 0x47: /* Local (v1.14): display darkness. [] read, [0..2] set (0 normal, 1 darker, 2 darkest).
	           * Reply: level, display chip (0 ROHM BU9792, 1 Holtek HT9B92). */
		if (n <= 1 && (!n || p[0] <= 2)) {
			if (n && p[0] != board.darkness) {
				board.darkness = p[0];
				lcd_mode_dirty = 1;
				memset(display_cmp_buff, 0xff, sizeof(display_cmp_buff));
				SET_LCD_UPDATE();
				if (audio_running)
					darkness_save_pending = 1;
				else
					flash_write_cfg(&board.darkness, 0x6f, 1);
				cgd1x_log(19, board.darkness, board.model);
			}
			out[3] = board.darkness;
			out[4] = board.model;
			size = 5;
			error = 0;
		}
		break;
	case 0x48: /* Local (v1.15): name of the ringtone now in use.
	           * Read [] or [offset]: reply length (0 = no name), then up to 16 bytes from offset.
	           * Write [0x80 | offset, up to 16 bytes]: offset 0 starts a new name. */
		if (n <= 17) {
			struct ringtone_name *rn = 0;
			unsigned k, off = n ? (p[0] & 0x7f) : 0, len = 0;
			if (settings.crc && settings.length)
				for (k = 0; k < 2; k++)
					if (ringtone_slots[k].crc == settings.crc && ringtone_slots[k].length) {
						rn = &ringtone_names[k];
						break;
					}
			if (off >= sizeof(rn->text))
				break;
			if (n && (p[0] & 0x80)) {
				unsigned cnt = n - 1;
				if (!rn || off + cnt > sizeof(rn->text))
					break;
				if (!off || rn->crc != settings.crc) {
					memset(rn, 0, sizeof(*rn));
					rn->crc = settings.crc;
				}
				memcpy(rn->text + off, p + 1, cnt);
				names_save_pending |= 1 << (rn - ringtone_names);
			}
			if (rn && rn->crc == settings.crc)
				while (len < sizeof(rn->text) && rn->text[len])
					len++;
			out[3] = len;
			k = len > off ? len - off : 0;
			if (k > 16)
				k = 16;
			if (k)
				memcpy(out + 4, rn->text + off, k);
			size = 4 + k;
			error = 0;
		}
		break;
	case 0x49: /* Local (v1.16): ring now like an alarm (Home Assistant). [minutes 1..10], or
	           * (v1.17) [seconds LE16 1..600] for short reminders; the link closes and the ring
	           * starts, the button stops it. Reply: 1 = started, 0 = busy. */
		if ((n == 1 && p[0] >= 1 && p[0] <= 10) || (n == 2 && (p[0] | (p[1] << 8)) >= 1 && (p[0] | (p[1] << 8)) <= 600)) {
			out[3] = !(audio_running || upload.state == 1 || upload.state == 2 || upload.state == 3);
			if (out[3]) {
				ha_ring_seconds = n == 1 ? p[0] * 60 : (p[0] | (p[1] << 8));
				out[3] = cgd1_ha_ring();
				if (!out[3])
					ha_ring_seconds = 0;
			}
			size = 4;
			error = 0;
		}
		break;
	case 0x4a: /* Local (v1.21): connection PIN. [] read; an encrypted message (cgd1_pin.h):
	           * action 1 = unlock this connection, 2 = set a new one (0 = off). Answer: PIN on, unlocked.
	           * Status 5 = PIN needed, 6 = wrong, 7 = too many wrong codes, wait a minute. */
		if (!n) {
			error = 0;
		} else if (n == 14) {
			u32 v;
			if (cgd1_pin_open(&pin_link, p, &v, aes_encrypt)) {
				error = 1;
			} else if (p[0] == 1) {
				error = cgd1_pin_try(&pin, v, wrk.utc_time_sec);
				if (error == 6) /* not while waiting: endless tries must not wear the memory */
					cgd1x_log(21, error, 0);
			} else if (p[0] == 2 && cgd1_pin_locked(&pin)) {
				error = 5;
			} else if (p[0] == 2 && cgd1_pin_valid(v)) {
				if (flash_write_cfg(&v, PIN_ID, sizeof(v)) == sizeof(v)) {
					pin.code = v;
					pin.unlocked = 1; /* the phone that set it goes on */
					cgd1x_log(21, v ? 1 : 0, 0);
					error = 0;
				} else
					error = 3;
			}
		}
		out[3] = !!pin.code;
		out[4] = !cgd1_pin_locked(&pin);
		size = 5;
		break;
	case 0x4b: /* Local (v1.21): the phone's public key for the PIN, [piece 0..3, 16 bytes]. */
		if (n == 17 && !cgd1_pin_key_part(&pin_link, p[0], p + 1))
			error = 0;
		break;
	case 0x4c: /* Local (v1.21): [piece 0..3] of the clock's public key; busy while it is made. */
		if (n == 1 && p[0] <= 3) {
			if (pin_link.state == 4) {
				memcpy(out + 3, pin_link.pub + p[0] * 16, 16);
				size = 19;
				error = 0;
			} else if (pin_link.state == 2 || pin_link.state == 3)
				error = 2;
		}
		break;
	case 0x4d: /* Local (v1.33): summer time, see cgd1_extra.c. */
		{
			unsigned k = cgd1x_dst_command(p, n, out + 3);
			if (k) {
				size = 3 + k;
				error = 0;
			}
		}
		break;
	case 0x4e: /* Local (v1.34): hourly beep, see cgd1_extra.c. */
		{
			unsigned k = cgd1x_chime_command(p, n, out + 3);
			if (k) {
				size = 3 + k;
				error = 0;
			}
		}
		break;
	case 0x42: /* Local: [1] Bluetooth off after this disconnect, [0] keep it on. */
		if (n == 1 && p[0] <= 1) {
			out[3] = cgd1x_ble_request(p[0]);
			size = 4;
			error = 0;
		}
		break;
	case 0x14: /* abort; active slot remains intact */
		if (!n) {
			if (upload.pending) {
				error = 2;
				break;
			}
			upload.state = 0;
			error = 0;
		}
		break;
	}
	out[2] = error;
	/* local: every successful change from the app goes to the log (alarms have their own entry) */
	if (!error && n && (sub == 2 || sub == 7 || sub == 0x19 || sub == 0x1c))
		cgd1x_log(14, sub, p[0]);
	SET_LCD_UPDATE();
	return size;
}
void cgd1_hw_light(uint8_t level)
{
	if (level && (cgd1_transfer_busy() || preview_audio))
		return;
	if (level)
	{
		light_pwm_fault = 0;
	}
	if (!alarm_blink)
		light(level);
}
void cgd1_hw_audio(uint8_t start)
{
	if (start) {
		if (cgd1_transfer_busy()) {
			/* v1.21: an alarm wins over an unfinished ringtone transfer or backup. It was
			 * skipped, and stayed "active" so the next alarms were silent too. */
			spi_dump.active = 0;
			if (upload.state >= 1 && upload.state <= 3) {
				upload.state = 5;
				upload.failure = 2;
			}
		}
		audio_start(0);
		cgd1_app_preview_light(0);
		alarm_blink = ringing;
		blink_on = 1;
		blink_tick = clock_time();
		light_update();
	} else {
		cgd1_stop_audio();
	}
}
void cgd1_hw_binding(uint8_t enabled)
{
	if (cgd1x_ble_blocked()) {
		bls_ll_setAdvEnable(0);
		return;
	}
	if (enabled == 2) {
		bls_ll_setAdvEnable(0);
	} else {
		set_adv_con_time(!enabled);
		if (!wrk.ble_connected)
			bls_ll_setAdvEnable(1);
	}
}
void cgd1_hw_disconnect(void)
{
	if (cgd1_transfer_busy()) {
		deferred_disconnect = 1;
		deferred_disconnect_tick = clock_time();
	} else {
		bls_ll_terminateConnection(0x13);
	}
}
void cgd1_hw_reset(uint8_t reboot)
{
	if (reboot)
		start_reboot();
	else
		foot_reset();
}
void cgd1_hw_alarm_saved(void)
{
	for (unsigned i = 0; i < 16; i++)
	{
		struct alarm updated, stored;
		alarm_export(i, &updated);
		int length = flash_read_cfg(&stored, ALARM_ID + i, sizeof(stored));
		if (length != sizeof(stored) || memcmp(&updated, &stored, sizeof(stored)))
			flash_write_cfg(&updated, ALARM_ID + i, sizeof(updated));
	}
	settings_store();
	SET_LCD_UPDATE();
}
void cgd1_hw_master_saved(uint8_t enabled)
{
	if (enabled)
		settings.reserved &= (u8)~2;
	else
		settings.reserved |= 2;
	save_settings();
	SET_LCD_UPDATE();
}
void cgd1_hw_flush(void)
{
	SET_LCD_UPDATE();
}
uint32_t cgd1_hw_tick(void)
{
	return clock_time();
}
uint8_t cgd1_hw_button(void)
{
	return !!gpio_read(GPIO_PA1);
}
int cgd1_audio_critical(void)
{
	return 0; /* SDK RF/timer interrupts must always be acknowledged. */
}
int cgd1_sensor_ready(void)
{
	return cg_sensor_valid;
}
void cgd1_sensor_result(int valid)
{
	cg_sensor_valid = !!valid;
	cgd1_app_measurement(measured_data.temp, measured_data.humi, cg_sensor_valid);
}

/* Factory record sectors precede the two dynamically sized audio banks. */
static int settings_write(u32 address, const u8 *data, unsigned count)
{
	u8 old[147];
	if (!cgd1_flash_read(&board, address, old, count) && !memcmp(old, data, count))
		return 0;
	if (cgd1_flash_erase(&board, address))
		return -1;
	return cgd1_flash_write(&board, address, data, count);
}
static int settings_valid(u8 *data, unsigned size, unsigned offset)
{
	return data[0] == 0x55 && cgd1_settings_crc(data, size, offset)
		== (data[offset] | (u16)data[offset + 1] << 8);
}
static COLD void settings_load(void)
{
	u8 data[147], marker[3];
	if ((cgd1_flash_read(&board, 0, data, 49) || !settings_valid(data, 49, 47))
		&& (cgd1_flash_read(&board, 0x2000, data, 49) || !settings_valid(data, 49, 47)))
		goto alarms;
	if (data[1] <= 5 && (data[19] & 15) <= 10 && (data[19] >> 4) <= 10) {
		if (night_missing) {
			if (data[9] < 24 && data[10] < 60 && data[11] < 24 && data[12] < 60) {
				night.start = data[9] * 60 + data[10];
				night.end = data[11] * 60 + data[12];
			}
			night.brightness = data[19] & 15;
			flash_write_cfg(&night, 0x61, sizeof(night));
		}
		if (light_missing) {
			light_seconds = data[18] <= 30 ? data[18] : 8;
			flash_write_cfg(&light_seconds, 0x62, 1);
		}
		u32 length = le32(data + 23), crc = le32(data + 13);
		/* v1.39: a ringtone sent on the original firmware is taken over (its record has no 'P').
		 * It lies over part of ours, which was still used and turned into noise there. */
		if (settings_loaded && (data[21] == 'P' || !length || length > 0x18000
			|| (length == settings.length && crc == settings.crc)))
			goto alarms;
		if (!cgd1_flash_read(&board, 0x5000, marker, 3) && settings_valid(marker, 3, 1))
			settings.slot = 1;
		else if (!cgd1_flash_read(&board, 0x4000, marker, 3) && settings_valid(marker, 3, 1))
			settings.slot = 0;
		if (settings_loaded) {
			/* Saved before anything moves: a power cut then goes on with the move. */
			settings.length = length;
			settings.crc = crc;
			settings.reserved &= ~0x60;
			memset(ringtone_slots, 0, sizeof(ringtone_slots));
			save_slots();
			flash_write_cfg(ringtone_slots, 0x67, 1); /* the last move is not this one */
			flash_write_cfg(&settings, CFG_ID, sizeof(settings));
			ring_note = 26;
			goto alarms;
		}
		settings.volume = data[1];
		settings.language = data[4];
		settings.reserved = (settings.reserved & ~3) | !data[5] | (data[8] ? 2 : 0);
		cfg.flg.temp_F_or_C = !data[6];
		settings.brightness = data[19] >> 4;
		settings.length = length;
		settings.crc = crc;
		if (settings.length == UINT32_MAX)
			settings.length = 0;
		/* v1.29: 'P' = sound in our place (0x6000), else in the factory's (0x1b000). An app setting
		 * changed on the original firmware overwrites the 'P': with our settings gone too, 88 KB of
		 * old remains were moved over the good ringtone (28 Dec). So look for our header as well. */
		if ((data[21] == 'P' && data[22] >= 0x79) || (!cgd1_flash_read(&board, slot_base(settings.slot), data + 64, 20)
			&& le32(data + 64) == 0x41444743 /* "CGDA" */ && le32(data + 80) + 24 == settings.length))
			settings.reserved |= 0x60;
	}
alarms:
	if (!alarms_missing)
		return;
	if ((cgd1_flash_read(&board, 0x1000, data, 147) || !settings_valid(data, 147, 1))
		&& (cgd1_flash_read(&board, 0x3000, data, 147) || !settings_valid(data, 147, 1)))
		return;
	for (unsigned i = 0; i < 16; i++) {
		u8 *a = data + 3 + i * 9;
		struct alarm stored = {0};
		if (!(alarms_missing & (1u << i)))
			continue;
		stored.enabled = a[0] == 1;
		stored.hour = a[1] < 24 ? a[1] : 0;
		stored.minute = a[2] < 60 ? a[2] : 0;
		stored.days = a[3] < 128 ? a[3] : 0;
		stored.snooze = a[4] & 1 ? 10 : 0;
		stored.once_at = le32(a + 5);
		alarm_import(i, &stored);
		flash_write_cfg(&stored, ALARM_ID + i, sizeof(stored));
	}
}
static COLD void settings_store(void)
{
	u8 parameters[49], records[147], marker[3];
	if (!settings_ready || !nor_ok || light_level || audio_running || upload.pending || spi_dump.active)
		return;
	settings_sync();
	cgd1_app_records(parameters, records, settings.length, settings.crc);
	if (settings_write(0, parameters, 49) || settings_write(0x2000, parameters, 49)
		|| settings_write(0x1000, records, 147) || settings_write(0x3000, records, 147))
		return;
	for (unsigned bank = 0; bank < 2; bank++) {
		marker[0] = settings.length && settings.slot == bank ? 0x55 : 0;
		marker[1] = marker[2] = 0;
		u16 crc = cgd1_settings_crc(marker, 3, 1);
		marker[1] = crc;
		marker[2] = crc >> 8;
		if (settings_write(0x4000 + bank * 0x1000, marker, 3))
			return;
	}
}
static COLD int copy_sector(u32 from, u32 to, unsigned bytes)
{
	static u8 sector[4096];
	memset(sector, 255, sizeof(sector));
	return cgd1_flash_read(&board, from, sector, bytes)
		|| cgd1_flash_erase(&board, to)
		|| cgd1_flash_write(&board, to, sector, bytes) ? -1 : 0;
}
static COLD void key_sector_repair(void)
{
	u8 now[8], copy[8];
	if (settings.slot || settings.length <= KEY_OFFSET || slot_room == slot_bytes
		|| cgd1_flash_read(&board, KEY_SECTOR + 64, now, 8) || cgd1_flash_read(&board, SPARE + 64, copy, 8))
		return;
	/* The key is 23 bytes, the rest of its sector is erased. */
	if ((le32(now) & le32(now + 4)) == 0xffffffff && memcmp(now, copy, 8)) {
		copy_sector(SPARE, KEY_SECTOR, 4096);
		ring_note = 27;
	}
}
static COLD int cgd1_storage_migrate(void)
{
	u32 old_base, new_base, count, block;
	struct migration_record {
		u32 magic, old_base, new_base, length, slot, block;
	} journal;
	if (settings_long())
		return -1;
	if (settings.reserved & 0x20)
		return 0;
	old_base = sound_base();
	new_base = slot_base(settings.slot);
	count = (settings.length + 4095) / 4096;
	if (settings.length && (old_base >= spi_capacity || settings.length > spi_capacity - old_base))
		return -1;
	if (flash_read_cfg(&journal, 0x67, sizeof(journal)) == sizeof(journal)
		&& journal.magic == 0x39444743 && journal.length == settings.length
		&& journal.slot == settings.slot && journal.old_base == old_base
		&& journal.new_base == new_base && journal.block <= count) {
		block = journal.block;
	} else {
		journal.magic = 0x39444743;
		journal.old_base = old_base;
		journal.new_base = new_base;
		journal.length = settings.length;
		journal.slot = settings.slot;
		journal.block = 0;
		if (flash_write_cfg(&journal, 0x67, sizeof(journal)) != sizeof(journal))
			return -1;
		block = 0;
	}
	for (; block < count; block++) {
		u32 offset = (new_base > old_base ? count - block - 1 : block) * 4096;
		unsigned bytes = settings.length - offset;
		if (bytes > 4096)
			bytes = 4096;
		if (copy_sector(old_base + offset, new_base + offset, bytes))
			return -1;
		journal.block = block + 1;
		if (flash_write_cfg(&journal, 0x67, sizeof(journal)) != sizeof(journal))
			return -1;
	}
	settings.reserved |= 0x60;
	return flash_write_cfg(&settings, CFG_ID, sizeof(settings)) == sizeof(settings) ? 0 : -1;
}

void cgd1_hw_i2c(void)
{
	init_i2c();
}
int cgd1_audio_battery_allowed(void)
{
	return !audio_running;
}
int cgd1_audio_playing(void)
{
	return audio_running;
}
/* local (v1.5): erase the free update area in the background, one 4 KB sector
 * every 300 ms while idle. An update starts by erasing whatever is left there
 * (the previous firmware); done all at once it blocked the radio for seconds and
 * the phone dropped the link at block 0 (log 2026-12-24). Never the running image:
 * the area is the one the next update writes (ota_program_offset). */
extern u32 ota_program_offset;
extern int ota_firmware_size_k;
u32 check_sector_clear(u32 addr);
void cgd1_tidy_update_area(int ota_busy)
{
	static u32 next = 0, last = 0;
	static u8 done = 0;
	if (ota_busy) { /* after a broken update: tidy again */
		done = 0; next = 0; last = clock_time();
		return;
	}
	if (done || audio_running || clock_time() - last < 300 * CLOCK_16M_SYS_TIMER_CLK_1MS)
		return;
	last = clock_time();
	u32 size = (u32)ota_firmware_size_k * 1024;
	if (size > 0x20000)
		size = 0x20000; /* one slot: never into the running firmware in the other */
	if (next >= size) {
		done = 1;
		return;
	}
	check_sector_clear(ota_program_offset + next);
	next += 4096;
}

#endif

#if DEVICE_TYPE == DEVICE_CGD1
void cgd1_hw_preview(void)
{
	if (!ringing && !cgd1_transfer_busy())
		audio_start(1);
}
#endif

#if DEVICE_TYPE == DEVICE_CGD1
uint32_t cgd1_hw_irq_source(void)
{
	return reg_irq_src;
}
void cgd1_key_irq_mask(void)
{
	reg_irq_src = FLD_IRQ_GPIO_EN;
	reg_gpio_pa_irq_en &= (u8)~BIT(1);
}
void cgd1_key_irq_rearm(void)
{
	reg_gpio_pa_irq_en |= BIT(1);
	cpu_set_gpio_wakeup(GPIO_PA1, 0, 1);
}

/* ---- Board helpers for cgd1_extra.c ---- */
int cgd1b_flash_ok(void)
{
	return !ringing && !audio_running && !light_level && !settings_pending
		&& !cgd1_transfer_busy() && !wrk.ota_is_working;
}
int cgd1b_store(unsigned id, const void *data, unsigned size)
{
	return flash_write_cfg((void *)data, id, size);
}
int cgd1b_can_store(void)
{
	return !ringing && !audio_running && !cgd1_transfer_busy() && !wrk.ota_is_working;
}
/* With the light off for that moment, as for the settings. */
void cgd1b_store_dark(unsigned id, const void *data, unsigned size)
{
	u8 level = light_level;
	light(0);
	cgd1b_store(id, data, size);
	light(level);
}
int cgd1b_load(unsigned id, void *data, unsigned size)
{
	return flash_read_cfg(data, id, size);
}
void cgd1b_redraw(void)
{
	if (cfg.flg2.screen_off)
		return;
	lcd();
	update_lcd();
}
COLD int cgd1b_set_alarm1(uint8_t hour, uint8_t minute, uint8_t snooze)
{
	struct alarm updated;
	if (!rtc_valid || audio_running || (upload.state >= 1 && upload.state <= 3))
		return -1;
	alarm_export(0, &updated);
	updated.snooze = (updated.snooze & 16) + (snooze ? 10 : 0); /* stored as on/off; the length is global */
	updated.enabled = 1;
	updated.hour = hour;
	updated.minute = minute;
	updated.once_at = updated.days ? 0 : cgd1_app_alarm_stamp(hour, minute);
	if (flash_write_cfg(&updated, ALARM_ID, sizeof(updated)) != sizeof(updated))
		return -1;
	alarm_import(0, &updated);
	settings_store();
	alarm_run_state[0] = 0;
	alarm_pending_update();
	last_alarm_minute = 0xffffffff;
	SET_LCD_UPDATE();
	return 0;
}
void cgd1b_set_time(uint32_t ut)
{
	rtc_set_utime(ut);
	wrk.utc_time_sec = ut;
	wrk.utc_time_sec_tick = clock_time();
	cgd1_app_time(ut, rtc_valid);
	SET_LCD_UPDATE();
}
int cgd1b_rtc_now(uint32_t *ut)
{
	if (!rtc_valid || rtc_read_all())
		return 0;
	*ut = rtc_to_utime(&rtc);
	return 1;
}
int cgd1b_rtc_second(uint8_t *second)
{
	if (!rtc_valid || rtc_read_all())
		return 0;
	*second = rtc.seconds;
	return 1;
}
void cgd1b_rtc_step(int8_t delta)
{
	/* rtc was read by cgd1b_rtc_second() just after its second edge. */
	u32 ut = rtc_to_utime(&rtc) + delta;
	rtc_set_utime(ut);
	wrk.utc_time_sec = ut;
	wrk.utc_time_sec_tick = clock_time();
}
int cgd1b_ble_connected(void)
{
	return !!wrk.ble_connected;
}
void cgd1b_ble_off(void)
{
	if (wrk.ble_connected)
		bls_ll_terminateConnection(0x13);
	bls_ll_setAdvEnable(0);
}
void cgd1b_ble_on(void)
{
	if (!wrk.ble_connected) {
		set_adv_con_time(1);
		bls_ll_setAdvEnable(1);
	}
}
void cgd1b_ble_enforce_off(void)
{
	if (wrk.ble_connected)
		bls_ll_terminateConnection(0x13);
	else if (blc_ll_getCurrentState() != BLS_LINK_STATE_IDLE)
		bls_ll_setAdvEnable(0);
}
void cgd1b_start_measure(void)
{
	if (!wrk.ble_connected)
		wrk.start_measure = 1;
}
/* With advertising off the BLE stack never sleeps, so sleep here:
 * suspend until just after the next clock second, or a button press. */
void cgd1_idle_sleep(void)
{
	u32 now, wake;
	if (!cgd1x_ble_blocked() || wrk.ble_connected
		|| blc_ll_getCurrentState() != BLS_LINK_STATE_IDLE)
		return;
	if (cgd1_busy() || light_level || wrk.ota_is_working || lcd_flg.update
		|| wrk.start_measure || sensor_cfg.time_measure || foot_pending
		|| !gpio_read(GPIO_PA1))
		return;
	now = clock_time();
	wake = wrk.utc_time_sec_tick + wrk.utc_time_tick_step + 2 * CLOCK_16M_SYS_TIMER_CLK_1MS;
	if ((s32)(wake - now) < 3 * CLOCK_16M_SYS_TIMER_CLK_1MS
		|| (u32)(wake - now) > wrk.utc_time_tick_step + 10 * CLOCK_16M_SYS_TIMER_CLK_1MS)
		return;
	cpu_set_gpio_wakeup(GPIO_PA1, Level_Low, 1);
	cpu_sleep_wakeup(SUSPEND_MODE, PM_WAKEUP_PAD | PM_WAKEUP_TIMER, wake);
}
#endif

