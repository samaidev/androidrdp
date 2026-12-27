package com.literdp.client;

/** 与 RdpClient 输入常量对应的小助手 (避免 UI 直接依赖协议常量命名)。 */
public final class RdpClientHelper {
    public static final int PTR_MOVE = 0x0800;
    public static final int PTR_DOWN = 0x8000;
    public static final int PTR_BUTTON1_DOWN = PTR_DOWN | 0x01;
    public static final int PTR_BUTTON1_UP = 0x01;
    public static final int PTR_BUTTON2_DOWN = PTR_DOWN | 0x02;
    public static final int PTR_BUTTON2_UP = 0x02;
    public static final int PTR_BUTTON3_DOWN = PTR_DOWN | 0x04;
    public static final int PTR_BUTTON3_UP = 0x04;
}
