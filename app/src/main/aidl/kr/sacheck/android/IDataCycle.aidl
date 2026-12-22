package kr.sacheck.android;

// No shell command or arbitrary settings interface crosses the process boundary.
interface IDataCycle {
    int reconnect(int subscriptionId) = 1;
    int inspect(int subscriptionId) = 2;
    void destroy() = 16777114;
}
