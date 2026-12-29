package com.literdp.client;

/** 与 RdpClient 输入常量对应的小助手 (避免 UI 直接依赖协议常量命名)。 */
public final class RdpClientHelper {
    public static final int PTR_MOVE = 0x0800;
    public static final int PTR_DOWN = 0x8000;
    public static final int PTR_BUTTON1 = 0x1000;
    public static final int PTR_BUTTON2 = 0x2000;
    public static final int PTR_BUTTON3 = 0x4000;
    public static final int PTR_BUTTON1_DOWN = PTR_DOWN | PTR_BUTTON1;
    public static final int PTR_BUTTON1_UP = PTR_BUTTON1;
    public static final int PTR_BUTTON2_DOWN = PTR_DOWN | PTR_BUTTON2;
    public static final int PTR_BUTTON2_UP = PTR_BUTTON2;
    public static final int PTR_BUTTON3_DOWN = PTR_DOWN | PTR_BUTTON3;
    public static final int PTR_BUTTON3_UP = PTR_BUTTON3;
}
