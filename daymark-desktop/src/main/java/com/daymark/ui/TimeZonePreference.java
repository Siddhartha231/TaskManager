package com.daymark.ui;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.prefs.Preferences;

/**
 * The time zone that decides "today" on this device (SYNC-CONTRACT section 9). It is a per-device
 * setting saved with java.util.prefs, like the theme, and is never synced. No saved choice means the
 * operating system's zone.
 */
public final class TimeZonePreference {

    private static final String ZONE_KEY = "timeZone";
    private static final Preferences PREFS = openPreferences();
    private static volatile String sessionZone = "";

    private TimeZonePreference() { }

    private static Preferences openPreferences() {
        try {
            return Preferences.userNodeForPackage(TimeZonePreference.class);
        } catch (SecurityException denied) {
            // The choice still works for this session on accounts without preference access.
            return null;
        }
    }

    /** The chosen zone ID, or null when the system zone is used. */
    public static ZoneId chosenZone() {
        String saved = PREFS == null ? sessionZone : PREFS.get(ZONE_KEY, "");
        if (saved == null || saved.isBlank()) {
            return null;
        }
        try {
            return ZoneId.of(saved);
        } catch (DateTimeException unknown) {
            // A zone this Java runtime no longer knows falls back to the system zone.
            return null;
        }
    }

    /** The zone to use now: the chosen one, or the operating system's. */
    public static ZoneId zone() {
        ZoneId chosen = chosenZone();
        return chosen == null ? ZoneId.systemDefault() : chosen;
    }

    /** Saves a zone, or null to follow the operating system's zone again. */
    public static void setChosenZone(ZoneId zone) {
        sessionZone = zone == null ? "" : zone.getId();
        if (PREFS != null) {
            if (zone == null) {
                PREFS.remove(ZONE_KEY);
            } else {
                PREFS.put(ZONE_KEY, zone.getId());
            }
        }
    }
}
