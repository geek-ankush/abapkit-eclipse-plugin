package com.abapkit.eclipse.ai;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;

/**
 * Thin wrapper around Eclipse's Error Log (Platform.getLog) for AbapKit diagnostics.
 */
public final class PluginLog {
    private PluginLog() {}

    private static ILog log() {
        return Platform.getLog(PluginLog.class);
    }

    public static void info(String message) {
        try {
            log().log(new Status(Status.INFO, Activator.PLUGIN_ID, message));
        } catch (Exception ignored) {
            // Outside OSGi runtime
        }
    }

    public static void warn(String message, Throwable error) {
        try {
            log().log(new Status(Status.WARNING, Activator.PLUGIN_ID, message, error));
        } catch (Exception ignored) {
            // Outside OSGi runtime
        }
    }

    public static void error(String message, Throwable error) {
        try {
            log().log(new Status(Status.ERROR, Activator.PLUGIN_ID, message, error));
        } catch (Exception ignored) {
            // Outside OSGi runtime
        }
    }
}
