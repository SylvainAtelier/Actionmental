package com.actionmental.platform.shizuku;

/** 特权进程把「某应用读剪贴板被拒」推回主进程。oneway：不等主进程处理完。 */
oneway interface IClipReadSink {
    void onBlocked(String packageName);
}
