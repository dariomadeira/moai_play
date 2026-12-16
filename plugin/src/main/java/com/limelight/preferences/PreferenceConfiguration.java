package com.limelight.preferences;

/** Moai: sólo los ajustes que lee el decodificador (el original es la pantalla de ajustes de Artemis). */
public class PreferenceConfiguration {
    public enum FormatOption { AUTO, FORCE_AV1, FORCE_HEVC, FORCE_H264 }

    public static final int FRAME_PACING_MIN_LATENCY = 0;
    public static final int FRAME_PACING_BALANCED = 1;
    public static final int FRAME_PACING_CAP_FPS = 2;
    public static final int FRAME_PACING_MAX_SMOOTHNESS = 3;

    public float fps = 60;
    public int bitrate;
    public int framePacing = FRAME_PACING_MIN_LATENCY;
    public FormatOption videoFormat = FormatOption.AUTO;
    public boolean fullRange;
    public boolean enableUltraLowLatency;
    public volatile boolean enablePerfOverlay;
}
