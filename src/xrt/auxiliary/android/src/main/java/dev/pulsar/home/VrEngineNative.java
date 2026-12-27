// SPDX-License-Identifier: BSL-1.0
package dev.pulsar.home;

/**
 * Pure-Java constants shared by the PULSAR phone-cast media subsystems ported into CV10.
 *
 * <p>Upstream PULSAR-Home's {@code VrEngineNative} also declares JNI bindings into its own
 * {@code libpulsar_home.so} rendering engine. CV10 renders these content sources through its
 * built-in OpenXR OES external-texture spatial window instead, so only the stereo/window
 * constants are needed here; no native library is loaded.
 */
public final class VrEngineNative {
    public static final int SLOT_PHONE_APP  = 0;
    public static final int SLOT_CINEMA_3D  = 1;
    public static final int SLOT_PC_DESKTOP = 2;
    public static final int SLOT_SUBTITLE   = 3;
    public static final int SLOT_HUD        = 4;
    public static final int MAX_WINDOWS     = 5;

    public static final int STEREO_2D              = 0;
    public static final int STEREO_HALF_SBS        = 1;
    public static final int STEREO_FULL_SBS        = 2;
    public static final int STEREO_HALF_OU         = 3;
    public static final int STEREO_FULL_OU         = 4;
    public static final int STEREO_VR180           = 5;
    public static final int STEREO_VR360           = 6;
    public static final int STEREO_VR360_OU        = 7;
    public static final int STEREO_VR180_2D        = 8;
    public static final int STEREO_VR180_OU        = 9;
    public static final int STEREO_VR360_SBS       = 10;
    public static final int STEREO_FISHEYE_180_2D  = 11;
    public static final int STEREO_FISHEYE_180_SBS = 12;
    public static final int STEREO_FISHEYE_180_OU  = 13;
    public static final int STEREO_EAC_360_2D      = 14;
    public static final int STEREO_EAC_360_SBS     = 15;
    public static final int STEREO_EAC_360_OU      = 16;
    public static final int STEREO_MAX             = 16;

    public static final int PROJ_FLAT        = 0;
    public static final int PROJ_180         = 1;
    public static final int PROJ_FISHEYE_180 = 2;
    public static final int PROJ_360         = 3;
    public static final int PROJ_EAC_360     = 4;

    public static final int LAYOUT_2D  = 0;
    public static final int LAYOUT_SBS = 1;
    public static final int LAYOUT_OU  = 2;

    public static final int UPSCALE_FSR1     = 0;
    public static final int UPSCALE_SGSR1    = 1;
    public static final int UPSCALE_LOCAL_SR = 2;
    public static final int UPSCALE_OFF      = 3;

    private VrEngineNative() {}

    public static int projectionOf(int stereoMode) {
        if (stereoMode == STEREO_VR180 || stereoMode == STEREO_VR180_2D || stereoMode == STEREO_VR180_OU) {
            return PROJ_180;
        }
        if (stereoMode >= STEREO_FISHEYE_180_2D && stereoMode <= STEREO_FISHEYE_180_OU) {
            return PROJ_FISHEYE_180;
        }
        if (stereoMode == STEREO_VR360 || stereoMode == STEREO_VR360_OU || stereoMode == STEREO_VR360_SBS) {
            return PROJ_360;
        }
        if (stereoMode >= STEREO_EAC_360_2D && stereoMode <= STEREO_EAC_360_OU) {
            return PROJ_EAC_360;
        }
        return PROJ_FLAT;
    }

    public static int layoutOf(int stereoMode) {
        if (stereoMode == STEREO_HALF_SBS || stereoMode == STEREO_FULL_SBS
                || stereoMode == STEREO_VR180 || stereoMode == STEREO_VR360_SBS
                || stereoMode == STEREO_FISHEYE_180_SBS || stereoMode == STEREO_EAC_360_SBS) {
            return LAYOUT_SBS;
        }
        if (stereoMode == STEREO_HALF_OU || stereoMode == STEREO_FULL_OU
                || stereoMode == STEREO_VR180_OU || stereoMode == STEREO_VR360_OU
                || stereoMode == STEREO_FISHEYE_180_OU || stereoMode == STEREO_EAC_360_OU) {
            return LAYOUT_OU;
        }
        return LAYOUT_2D;
    }

    public static boolean isFullAspect3d(int stereoMode) {
        return stereoMode == STEREO_FULL_SBS || stereoMode == STEREO_FULL_OU;
    }

    public static int combineStereoMode(int proj, int layout, boolean fullAspect) {
        if (proj == PROJ_180) {
            if (layout == LAYOUT_SBS) return STEREO_VR180;
            if (layout == LAYOUT_OU)  return STEREO_VR180_OU;
            return STEREO_VR180_2D;
        }
        if (proj == PROJ_FISHEYE_180) {
            if (layout == LAYOUT_SBS) return STEREO_FISHEYE_180_SBS;
            if (layout == LAYOUT_OU)  return STEREO_FISHEYE_180_OU;
            return STEREO_FISHEYE_180_2D;
        }
        if (proj == PROJ_360) {
            if (layout == LAYOUT_SBS) return STEREO_VR360_SBS;
            if (layout == LAYOUT_OU)  return STEREO_VR360_OU;
            return STEREO_VR360;
        }
        if (proj == PROJ_EAC_360) {
            if (layout == LAYOUT_SBS) return STEREO_EAC_360_SBS;
            if (layout == LAYOUT_OU)  return STEREO_EAC_360_OU;
            return STEREO_EAC_360_2D;
        }
        if (layout == LAYOUT_SBS) return fullAspect ? STEREO_FULL_SBS : STEREO_HALF_SBS;
        if (layout == LAYOUT_OU)  return fullAspect ? STEREO_FULL_OU : STEREO_HALF_OU;
        return STEREO_2D;
    }

    public static String stereoShortName(int stereoMode) {
        switch (stereoMode) {
            case STEREO_HALF_SBS:        return "平面·半SBS";
            case STEREO_FULL_SBS:        return "平面·全SBS";
            case STEREO_HALF_OU:         return "平面·半OU";
            case STEREO_FULL_OU:         return "平面·全OU";
            case STEREO_VR180:           return "180°·左右3D";
            case STEREO_VR180_2D:        return "180°·2D";
            case STEREO_VR180_OU:        return "180°·上下3D";
            case STEREO_FISHEYE_180_2D:  return "鱼眼180°·2D";
            case STEREO_FISHEYE_180_SBS: return "鱼眼180°·左右3D";
            case STEREO_FISHEYE_180_OU:  return "鱼眼180°·上下3D";
            case STEREO_VR360:           return "360°·2D";
            case STEREO_VR360_SBS:       return "360°·左右3D";
            case STEREO_VR360_OU:        return "360°·上下3D";
            case STEREO_EAC_360_2D:      return "EAC360°·2D";
            case STEREO_EAC_360_SBS:     return "EAC360°·左右3D";
            case STEREO_EAC_360_OU:      return "EAC360°·上下3D";
            default:                     return "2D";
        }
    }

    public static String upscaleShortName(int mode) {
        switch (mode) {
            case UPSCALE_SGSR1:    return "SGSR 1.0";
            case UPSCALE_LOCAL_SR: return "局部轻AI";
            case UPSCALE_OFF:      return "关闭";
            default:               return "FSR 1.0";
        }
    }
}
