package kr.sacheck.android;

// Recheck the current route, consent and SIM selection immediately before a radio reset.
interface IRadioGuard {
    boolean allowOff();
    // Completion only. No callback is required while power is off.
    void onRadioTiming(long request, long detached, long online);
}
