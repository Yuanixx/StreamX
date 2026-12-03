/*
 * Copyright (C) 2024 NagramX Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.telegram.ui.Components.preview;

import android.util.Log;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;

/**
 * Preview diagnostics. Everything here honours {@link BuildVars#LOGS_ENABLED},
 * so a release build with logging off writes nothing: the preview runs on the
 * drag path and used to log per decoded frame and per range request.
 *
 * Call {@link #enabled()} before building a message on a hot path, so the string
 * concatenation is skipped too, not just the write.
 */
public final class PreviewLog {

    private static final String TAG = "ABPV";

    private PreviewLog() {
    }

    /** True when diagnostics are on; guard hot-path message building with this. */
    public static boolean enabled() {
        return BuildVars.LOGS_ENABLED;
    }

    public static void d(String message) {
        FileLog.d("ABPV: " + message);
    }

    public static void w(String message) {
        if (BuildVars.LOGS_ENABLED) {
            Log.w(TAG, message);
        }
        FileLog.w("ABPV: " + message);
    }

    public static void w(String message, Throwable throwable) {
        if (BuildVars.LOGS_ENABLED) {
            Log.w(TAG, message, throwable);
        }
        FileLog.e("ABPV: " + message, throwable);
    }

    public static void e(String message, Throwable throwable) {
        if (BuildVars.LOGS_ENABLED) {
            Log.e(TAG, message, throwable);
        }
        FileLog.e("ABPV: " + message, throwable);
    }
}
