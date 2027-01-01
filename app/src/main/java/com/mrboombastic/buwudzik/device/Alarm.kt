package com.mrboombastic.buwudzik.device

import java.util.Locale

data class Alarm(
    val id: Int,
    val enabled: Boolean,
    val hour: Int,
    val minute: Int,
    val days: Int,  // Bitmask: 0x01=Mon, 0x02=Tue, 0x04=Wed, 0x08=Thu, 0x10=Fri, 0x20=Sat, 0x40=Sun, 0x00=Once
    val snooze: Boolean,
    val title: String = "",  // Optional user-defined title, stored locally
    /** One-time alarm: the clock's local seconds at the moment it rings (0 = next time it comes). */
    val date: Long = 0,
    /** Clock firmware 1.41+: a timer, which rings also while all alarms are off. */
    val timer: Boolean = false,
    /** Clock firmware 1.43+, repeating alarms: the one time it does not ring (the clock's local seconds, a whole minute); 0 = none. */
    val skip: Long = 0,
    /** Clock firmware 1.44+: rings at its volume from the first second, also when "Soft start" is on for the others. */
    val loud: Boolean = false
) {

    fun getTimeString(): String {
        return String.format(Locale.getDefault(), "%02d:%02d", hour, minute)
    }
}

