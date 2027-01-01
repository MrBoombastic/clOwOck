/* Local (v1.21): PIN for the Bluetooth connection.
 * The code never travels readable: phone and clock agree on a fresh key for every connection
 * (ECDH P-256, keys big-endian X|Y), so a recording of the radio is of no use, not even for
 * trying all codes.
 *   S = shared X;  K = AES(S[0..15], S[16..31]) ^ S[16..31]
 *   message = action, counter, code ^ AES(K, 1|action|counter|0..)[0..3],
 *             AES(K, 2|action|counter|code LE32|0..)[0..7]
 * No Bluetooth pairing is involved: until the phone has sent the code, every command and
 * update packet of this connection is refused. Forgotten code: the 20 s button reset clears it.
 * Stored value: digits | (number of digits << 24), 0 = off, so 0000 is a valid code. */
#ifndef CGD1_PIN_H
#define CGD1_PIN_H
#define CGD1_PIN_TRIES 5
#define CGD1_PIN_PAUSE 60 /* seconds without tries after CGD1_PIN_TRIES wrong codes */
#define CGD1_PIN_WAIT 30  /* seconds a phone may stay connected without the code */
struct cgd1_pin {
	unsigned int code, pause_from;
	unsigned char unlocked, wrong, paused;
};
struct cgd1_pin_link {
	unsigned char state; /* 0 idle, 1 receiving, 2 make our key, 3 shared key, 4 ready */
	unsigned char got, counter, rounds, peer[64], pub[64], priv[32], key[16];
};
typedef int (*cgd1_pin_aes)(unsigned char *key, unsigned char *data, unsigned char *result);
#define CGD1_PIN_ROUNDS 8 /* key exchanges per connection: each keeps the clock busy ~2-3 s */
/* One 16-byte piece of the phone's key. 0 = taken, 1 = refused. */
static int cgd1_pin_key_part(struct cgd1_pin_link *l, unsigned int i, const unsigned char *d)
{
	unsigned int k;
	if (i > 3 || l->state == 2 || l->state == 3)
		return 1;
	if (!i) {
		if (l->rounds >= CGD1_PIN_ROUNDS)
			return 1;
		l->rounds++;
		l->state = 1;
		l->got = 0;
		l->counter = 0;
	}
	if (l->state != 1)
		return 1;
	for (k = 0; k < 16; k++)
		l->peer[i * 16 + k] = d[k];
	l->got |= 1 << i;
	if (l->got == 15)
		l->state = 2;
	return 0;
}
static void cgd1_pin_derive(struct cgd1_pin_link *l, unsigned char *shared, cgd1_pin_aes aes)
{
	unsigned int k;
	aes(shared, shared + 16, l->key);
	for (k = 0; k < 16; k++) {
		l->key[k] ^= shared[16 + k];
		shared[k] = shared[16 + k] = 0;
	}
	for (k = 0; k < 32; k++)
		l->priv[k] = 0;
	l->state = 4;
}
/* Opens a message (14 bytes): 0 = genuine, *code set. A counter is accepted only once. */
static int cgd1_pin_open(struct cgd1_pin_link *l, const unsigned char *m, unsigned int *code, cgd1_pin_aes aes)
{
	unsigned char in[16] = {0}, out[16];
	unsigned int k, bad = 0;
	if (l->state != 4 || m[1] <= l->counter)
		return 1;
	in[0] = 1;
	in[1] = m[0];
	in[2] = m[1];
	aes(l->key, in, out);
	for (k = 0; k < 4; k++)
		in[3 + k] = m[2 + k] ^ out[k];
	in[0] = 2;
	aes(l->key, in, out);
	for (k = 0; k < 8; k++)
		bad |= out[k] ^ m[6 + k];
	if (bad)
		return 1;
	l->counter = m[1];
	*code = in[3] | (in[4] << 8) | (in[5] << 16) | ((unsigned int)in[6] << 24);
	return 0;
}
static int cgd1_pin_valid(unsigned int v)
{
	unsigned int digits = v >> 24, limit = 1;
	if (!v)
		return 1;
	if (digits < 4 || digits > 6)
		return 0;
	while (digits--)
		limit *= 10;
	return (v & 0xffffff) < limit;
}
static int cgd1_pin_locked(const struct cgd1_pin *s)
{
	return s->code && !s->unlocked;
}
/* 0 = right, 6 = wrong, 7 = too many wrong codes, wait */
static unsigned char cgd1_pin_try(struct cgd1_pin *s, unsigned int v, unsigned int now)
{
	if (!cgd1_pin_locked(s))
		return 0;
	if (s->paused) {
		if (now - s->pause_from < CGD1_PIN_PAUSE)
			return 7;
		s->paused = 0;
	}
	if (v == s->code) {
		s->unlocked = 1;
		s->wrong = 0;
		return 0;
	}
	if (++s->wrong >= CGD1_PIN_TRIES) {
		s->wrong = 0;
		s->paused = 1;
		s->pause_from = now;
	}
	return 6;
}
#endif
