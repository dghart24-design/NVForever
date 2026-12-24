package org.nvforever.android;

public final class DriverCrashPolicyTest {
    private static void check(boolean expected, boolean fault, int reason, int status, String what) {
        if (DriverCrashPolicy.blamesDriver(fault, reason, status) != expected) throw new AssertionError(what);
    }
    public static void main(String[] args) {
        check(true, false, DriverCrashPolicy.CRASH_NATIVE, 11, "native crash");
        check(true, false, DriverCrashPolicy.ANR, 0, "hang");
        check(true, false, DriverCrashPolicy.SIGNALED, 6, "abort");
        check(true, false, DriverCrashPolicy.NO_RECORD, 0, "no record, such as a device reboot");
        check(true, true, DriverCrashPolicy.SIGNALED, DriverCrashPolicy.SIGKILL, "engine reported a lost GPU, then ended itself");
        check(false, false, DriverCrashPolicy.SIGNALED, DriverCrashPolicy.SIGKILL, "killed by Android or the launcher");
        check(false, false, DriverCrashPolicy.LOW_MEMORY, 0, "low memory");
        check(false, false, DriverCrashPolicy.EXIT_SELF, 0, "ordinary exit");
        check(false, false, 10, 0, "swiped away");
        System.out.println("DriverCrashPolicyTest passed");
    }
}
