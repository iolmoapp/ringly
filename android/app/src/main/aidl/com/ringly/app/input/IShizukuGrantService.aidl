package com.ringly.app.input;

interface IShizukuGrantService {
    // Reserved Shizuku transaction code for graceful remote service shutdown.
    void destroy() = 16777114;
    void exit() = 1;
    String grantReadLogs() = 2;
    String sendAssistKeyEvent(int keyCode) = 3;
    String submitAssistText(String text) = 4;
    String sendInputText(String text) = 5;
    String sendDeleteKeys(int count) = 6;
    String tapScreen(int x, int y) = 7;
}
