package com.ringly.app.input;

interface IShizukuGrantService {
    // Reserved Shizuku transaction code for graceful remote service shutdown.
    void destroy() = 16777114;
    void exit() = 1;
    String grantReadLogs() = 2;
    String tapGeminiMicButton(int fallbackX, int fallbackY) = 3;
}
