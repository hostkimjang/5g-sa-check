package kr.sacheck.android;

import kr.sacheck.android.IRadioGuard;

// No shell command or arbitrary settings interface crosses the process boundary.
interface IDataCycle {
    int reconnect(int subscriptionId) = 1;
    int inspect(int subscriptionId) = 2;
    int inspectRadio(int subscriptionId, in int[] slots) = 3;
    int restartRadio(int subscriptionId, in int[] slots, IRadioGuard guard) = 4;
    int restoreRadio(int subscriptionId, int slot) = 5;
    int cycleAirplane(int subscriptionId, in int[] slots, IRadioGuard guard) = 6;
    int inspectAirplane(int subscriptionId, in int[] slots) = 7;
    void destroy() = 16777114;
}
