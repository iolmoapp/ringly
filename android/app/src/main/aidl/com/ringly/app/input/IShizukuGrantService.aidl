package com.ringly.app.input;

import com.ringly.app.input.IHidLogCallback;

interface IShizukuGrantService {
    // Reserved Shizuku transaction code for graceful remote service shutdown.
    void destroy() = 16777114;
    void exit() = 1;
    String grantReadLogs() = 2;
    boolean startHidLogStream(IHidLogCallback callback) = 3;
    void stopHidLogStream() = 4;
    boolean isHidLogStreamRunning() = 5;
    boolean startEvdevGrabStream(String evgrabPath, IHidLogCallback callback) = 6;
}
