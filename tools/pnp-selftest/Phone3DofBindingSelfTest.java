// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import org.freedesktop.monado.auxiliary.Cv10ControllerActions;

/**
 * 3DoF 回退 + 手机/CF20 绑定自测（无需真机）。
 *
 * <p>6DoF 套件不可用时，prober 会退到 CF20（右手）+ 手机（左手）+ 手机副手按键；
 * 通用 ALVR 仍然只会建议 {@code /interaction_profiles/oculus/touch_controller}。
 * 本测试检查这条 3DoF 链路在运行时里是否完整：
 *
 * <ul>
 *   <li>prober 的 3DoF 分支确实创建 CF20/手机；</li>
 *   <li>手机/CF20 设备暴露 ALVR Touch profile 需要的输入；</li>
 *   <li>resolver 把 TOUCH_GRIP/AIM 映射回 SIMPLE_GRIP/AIM，手机 grip 再映射到
 *       CV10_PHONE_ALVR_GRIP_POSE（Quest 模型俯仰修正）；</li>
 *   <li>ALVR quirk 对所有 "ALVR*" 应用名生效；</li>
 *   <li>3DoF 手臂模型只置 POSITION_VALID，不伪造 POSITION_TRACKED。</li>
 * </ul>
 *
 * 运行：
 * <pre>
 * javac -d /tmp/phone3dof \
 *   src/xrt/auxiliary/android/src/main/java/org/freedesktop/monado/auxiliary/Cv10ControllerActions.java \
 *   tools/pnp-selftest/Phone3DofBindingSelfTest.java
 * java -cp /tmp/phone3dof org.freedesktop.monado.openxr_runtime.Phone3DofBindingSelfTest
 * </pre>
 */
public final class Phone3DofBindingSelfTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        System.out.println("=== CV10 3DoF phone/CF20 binding self-test ===");

        SourceContract c = SourceContract.read();

        section("prober");
        check("3DoF fallback creates CF20 and phone",
                c.proberFallsBackToPhone,
                "android_prober.c: !position_tracking -> cv10_controller_create(head,false/true)");
        check("phone-only buttons device is created",
                c.proberCreatesPhoneButtons,
                "android_prober.c: cv10_phone_buttons_create()");
        check("kit path still takes priority when 6DoF head",
                c.proberKeepsKitFirst,
                "android_prober.c: position_tracking -> cv10_kit_controller_create()");

        section("device inputs");
        check("phone/CF20 expose Touch trigger/squeeze/stick",
                c.touchInputsComplete,
                "cv10_controller.c: touch_inputs[] has TOUCH_TRIGGER_VALUE/SQUEEZE_VALUE/THUMBSTICK");
        check("phone/CF20 expose Touch buttons and system",
                c.touchButtonsComplete,
                "cv10_controller.c: touch_inputs[] has A/B/X/Y/MENU/SYSTEM");
        check("touch profile update reads per-hand button masks",
                c.touchProfileUsesMasks,
                "update_touch_profile(): values[20] | values[21]");
        check("phone exposes ALVR-specific grip pose",
                c.phoneHasAlvrGrip,
                "cv10_controller.c: XRT_INPUT_CV10_PHONE_ALVR_GRIP_POSE");

        section("binding resolver");
        check("Touch poses remap to native Simple poses",
                c.remapsTouchPoses,
                "oxr_resolver_for_bindings.c: TOUCH_*_POSE -> SIMPLE_*_POSE for phone/CF20/kit");
        check("phone grip remap uses the binding path, not action name",
                c.phoneGripByPath,
                "binding_point_path_ends_with(..., \"/input/grip/pose\")");
        check("ALVR quirk matches all ALVR builds",
                c.quirkMatchesAllAlvr,
                "oxr_instance.c: starts_with(\"ALVR\", applicationName)");

        section("3DoF pose semantics");
        check("arm model sets POSITION_VALID",
                c.armSetsPositionValid,
                "cv10_pose_models.c: relation_flags |= POSITION_VALID_BIT");
        check("arm model does not claim POSITION_TRACKED",
                !c.armSetsPositionTracked,
                "3DoF position is derived, not tracked");
        check("Touch profile used by ALVR is present",
                c.touchProfilePresent,
                "bindings.json: /interaction_profiles/oculus/touch_controller");
        check("native Huawei profile remains for 3DoF controllers",
                c.huaweiProfilePresent,
                "bindings.json: /interaction_profiles/huawei/controller");

        section("button mask ABI");
        check("Java actions match native CV10_ACTION_* bits",
                Cv10ControllerActions.TRIGGER == 1 && Cv10ControllerActions.MENU == 2
                        && Cv10ControllerActions.STICK == 4 && Cv10ControllerActions.A == 8
                        && Cv10ControllerActions.B == 16 && Cv10ControllerActions.X == 32
                        && Cv10ControllerActions.Y == 64 && Cv10ControllerActions.GRIP == 128
                        && Cv10ControllerActions.HOME == 256,
                "Cv10ControllerActions: TRIGGER..HOME == cv10_controller.c CV10_ACTION_*");
        check("per-hand lane extraction keeps the primary mask",
                Cv10ControllerActions.forHand(Cv10ControllerActions.TRIGGER
                        | Cv10ControllerActions.explicit(Cv10ControllerActions.MENU, true), true, true)
                        == (Cv10ControllerActions.TRIGGER | Cv10ControllerActions.MENU),
                "forHand(actions, right, primary)");

        System.out.println("\n=== summary ===");
        System.out.printf("passed=%d failed=%d%n", passed, failed);
        if (failed != 0) {
            System.out.println("FAIL: 3DoF phone/CF20 binding contract is broken.");
            System.exit(1);
        }
        System.out.println("ALL PASS: 3DoF phone/CF20 inputs bind to the generic ALVR Touch profile.");
    }

    private static void section(String name) {
        System.out.println("\n[" + name + "]");
    }

    private static void check(String what, boolean ok, String evidence) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + what + "  (" + evidence + ")");
        } else {
            failed++;
            System.out.println("  FAIL  " + what + "  (" + evidence + ")");
        }
    }

    /** 静态源码契约；任何重构破坏 3DoF 绑定都会让本测试失败。 */
    private static final class SourceContract {
        boolean proberFallsBackToPhone;
        boolean proberCreatesPhoneButtons;
        boolean proberKeepsKitFirst;
        boolean touchInputsComplete;
        boolean touchButtonsComplete;
        boolean touchProfileUsesMasks;
        boolean phoneHasAlvrGrip;
        boolean remapsTouchPoses;
        boolean phoneGripByPath;
        boolean quirkMatchesAllAlvr;
        boolean armSetsPositionValid;
        boolean armSetsPositionTracked;
        boolean touchProfilePresent;
        boolean huaweiProfilePresent;

        static SourceContract read() {
            SourceContract c = new SourceContract();
            String prober = readFile("src/xrt/drivers/android/android_prober.c");
            String ctrl = readFile("src/xrt/drivers/android/cv10_controller.c");
            String bind = readFile("src/xrt/state_trackers/oxr/actions/oxr_resolver_for_bindings.c");
            String inst = readFile("src/xrt/state_trackers/oxr/oxr_instance.c");
            String models = readFile("src/xrt/drivers/android/cv10_pose_models.c");
            String bindings = readFile("src/xrt/auxiliary/bindings/bindings.json");

            c.proberFallsBackToPhone = prober.contains("cv10_controller_create(out_xdevs[0], false)")
                    && prober.contains("cv10_controller_create(out_xdevs[0], true)");
            c.proberCreatesPhoneButtons = prober.contains("cv10_phone_buttons_create(");
            c.proberKeepsKitFirst = prober.contains("cv10_kit_controller_create(origin, false)")
                    && prober.contains("supported.position_tracking");

            c.touchInputsComplete = ctrl.contains("XRT_INPUT_TOUCH_TRIGGER_VALUE")
                    && ctrl.contains("XRT_INPUT_TOUCH_SQUEEZE_VALUE")
                    && ctrl.contains("XRT_INPUT_TOUCH_THUMBSTICK");
            c.touchButtonsComplete = ctrl.contains("XRT_INPUT_TOUCH_A_CLICK")
                    && ctrl.contains("XRT_INPUT_TOUCH_B_CLICK")
                    && ctrl.contains("XRT_INPUT_TOUCH_X_CLICK")
                    && ctrl.contains("XRT_INPUT_TOUCH_Y_CLICK")
                    && ctrl.contains("XRT_INPUT_TOUCH_MENU_CLICK")
                    && ctrl.contains("XRT_INPUT_TOUCH_SYSTEM_CLICK");
            c.touchProfileUsesMasks = ctrl.contains("values[20]") && ctrl.contains("values[21]");
            c.phoneHasAlvrGrip = ctrl.contains("XRT_INPUT_CV10_PHONE_ALVR_GRIP_POSE");

            c.remapsTouchPoses = bind.contains("XRT_INPUT_TOUCH_GRIP_POSE")
                    && bind.contains("XRT_INPUT_SIMPLE_GRIP_POSE")
                    && bind.contains("XRT_DEVICE_CV10_PHONE")
                    && bind.contains("XRT_DEVICE_HUAWEI_CONTROLLER");
            c.phoneGripByPath = bind.contains("binding_point_path_ends_with(binding_point, \"/input/grip/pose\")");
            c.quirkMatchesAllAlvr = inst.contains("starts_with(\"ALVR\"");
            c.armSetsPositionValid = models.contains("XRT_SPACE_RELATION_POSITION_VALID_BIT");
            // The arm model *clears* POSITION_TRACKED, so only look for a positive claim.
            c.armSetsPositionTracked = models.contains("|= XRT_SPACE_RELATION_POSITION_TRACKED_BIT");
            c.touchProfilePresent = bindings.contains("\"/interaction_profiles/oculus/touch_controller\"");
            c.huaweiProfilePresent = bindings.contains("\"/interaction_profiles/huawei/controller\"");
            return c;
        }

        private static String readFile(String rel) {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of(System.getProperty("user.dir"), rel));
            } catch (Exception e) {
                try {
                    return java.nio.file.Files.readString(java.nio.file.Path.of(rel));
                } catch (Exception ignored) {
                    return "";
                }
            }
        }
    }

    private Phone3DofBindingSelfTest() {}
}
