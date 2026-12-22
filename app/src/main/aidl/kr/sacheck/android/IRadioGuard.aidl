package kr.sacheck.android;

// Recheck the current route, consent and SIM selection immediately before a radio reset.
interface IRadioGuard {
    boolean allowOff();
}
