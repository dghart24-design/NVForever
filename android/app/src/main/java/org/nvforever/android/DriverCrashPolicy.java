package org.nvforever.android;

/**
 * Decides whether a game launch that never reported a clean end counts against the custom GPU driver.
 * Pure: the numbers are ApplicationExitInfo's reason values, which AdrenoDriver reads on Android 11+.
 */
final class DriverCrashPolicy {
    /** Launches in a row that must fail before the custom driver is set aside. */
    static final int LIMIT = 2;
    /** No exit record: Android 10, or the device itself went down with the game. */
    static final int NO_RECORD = -1;

    static final int EXIT_SELF = 1, SIGNALED = 2, LOW_MEMORY = 3, CRASH = 4, CRASH_NATIVE = 5, ANR = 6,
        INITIALIZATION_FAILURE = 7;
    static final int SIGKILL = 9;

    private DriverCrashPolicy() {}

    /**
     * @param faultReported the engine itself reported an error (such as a lost GPU device) before it stopped
     * @param reason the exit reason, or {@link #NO_RECORD}
     * @param status the exit status; for {@link #SIGNALED}, the signal number
     */
    static boolean blamesDriver(boolean faultReported, int reason, int status) {
        if (faultReported) return true;
        return switch (reason) {
            case NO_RECORD, CRASH, CRASH_NATIVE, ANR, INITIALIZATION_FAILURE -> true;
            // SIGKILL is Android or the launcher ending the process; any other signal is a fault in it.
            case SIGNALED -> status != SIGKILL;
            // Low memory, swiped away, force-stopped, updated and so on: not the driver's doing.
            default -> false;
        };
    }
}
