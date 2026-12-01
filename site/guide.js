(() => {
    "use strict";

    const devices = {
        fold7: {
            name: "Galaxy Z Fold7",
            note: "Fold7 已实测全功能 C-C 直连和原厂线。出现三星外接显示提示时选「已镜像」。",
            display: "保持 Fold7 解锁。三星的外接显示弹窗出现时选择「已镜像」，已有 DeX 会话时先切回镜像。",
            baseline: "Fold7 的成功基线是 3200×1600 @ 90 Hz。实际呈现频率还受手机主屏刷新率影响。",
        },
        p40: {
            name: "HUAWEI P40 Pro+",
            note: "P40 Pro+ 使用华为原厂 VR 验证过直连和有辅助供电的原厂线。请在 Monado CV10 中单独验证 USB、外显和样例。",
            display: "保持手机解锁。若系统自动打开华为 VR，返回手机桌面，从 Monado「设备」页检查系统外显和 USB 访问。",
            baseline: "华为原厂 VR 能出图可作为线材和头显的对照。用 hello_xr 单独验收 Monado CV10。",
        },
        matepad: {
            name: "MatePad Pro 11 2024",
            note: "先确认当前系统能安装并运行 Android APK。这个型号曾反馈 USB 已授权但 Monado 未检测到外显。",
            display: "按系统提示选择镜像，随后回到 Monado 确认读到了外显分辨率和刷新率。若只看到 USB 已授权，先验证全功能 C-C 直连。",
            baseline: "如果 Monado 仍未检测到外显，先按「USB 已授权，仍显示未检测到外显」排查，再启动 OpenXR 应用。",
        },
        other: {
            name: "其他安卓设备",
            note: "按具体机型和系统确认 ARM64、Vulkan、USB Host 和 DP Alt Mode。先用全功能 C-C 直连做基线。",
            display: "保持设备解锁。如果系统询问外显模式，先选择镜像。回到 Monado 确认已经读取到可用外显。",
            baseline: "记录 Monado 实际协商到的分辨率和刷新率。以镜片出图和眼镜转动时的场景更新为准。",
        },
    };

    const cables = {
        direct: {
            name: "全功能 C-C 线",
            note: "解锁手机，用同时支持视频和 USB 数据的全功能 C-C 线直连，眼镜由手机供电。",
        },
        original: {
            name: "华为原厂线",
            note: "先给线盒辅助口供电，接好眼镜端，再把标有「连接手机」的一端插到已解锁的手机。",
            detail: "确认主机支持 DP Pin C 时，可参考项目的 C9.53.6 3 A Pin C 版方案，并配备支持 5 V / 3 A 固定档的 PD 电源。升级前保存原固件备份。",
            link: ["查看原厂线固件、Windows 工具与回刷说明", "#cable-firmware"],
        },
        hub: {
            name: "带视频输出的 Hub",
            note: "先确认同一台手机可以用全功能 C-C 线直连。再将 Hub 接到手机，CV10 接在兼具 DP Alt Mode 视频输出、USB 数据与供电的下行 USB-C 口。",
            detail: "需要给手机回充时，另查 Hub 的 USB PD 透传规格。换接后分别复查 USB 授权、协商时序和镜片画面。",
            link: ["VESA 的 USB-C 视频输出说明", "https://vesa.org/dp-usb-type-c/"],
        },
    };

    const byId = (id) => document.getElementById(id);
    const panels = Array.from(document.querySelectorAll("[data-panel]"));
    const stepButtons = Array.from(document.querySelectorAll("[data-step]"));
    const checkboxes = Array.from(document.querySelectorAll("[data-check]"));
    const choices = Array.from(document.querySelectorAll('.choice input[type="radio"]'));
    const storageKey = "cv10-android-guide-v1";
    const cableChecks = ["connected", "usb", "external", "image", "tracking"];

    let saved = {};
    try {
        saved = JSON.parse(localStorage.getItem(storageKey)) || {};
    } catch {
        // The guide also works with blocked storage.
    }

    const state = {
        device: Object.hasOwn(devices, saved.device) ? saved.device : "fold7",
        cable: Object.hasOwn(cables, saved.cable) ? saved.cable : "direct",
        step: Number.isInteger(saved.step) && panels[saved.step] ? saved.step : 0,
        checked: new Set(checkboxes.filter((input) => Array.isArray(saved.checked)
            && saved.checked.includes(input.dataset.check)).map((input) => input.dataset.check)),
    };

    function persist() {
        try {
            localStorage.setItem(storageKey, JSON.stringify({ ...state, checked: [...state.checked] }));
        } catch {
            // Keep the current progress in memory.
        }
    }

    function updateProfile() {
        const device = devices[state.device];
        const cable = cables[state.cable];
        byId("route-device").textContent = device.name;
        byId("route-cable").textContent = cable.name;
        byId("device-note").textContent = device.note;
        byId("display-instruction").textContent = device.display;
        byId("display-baseline").textContent = device.baseline;
        byId("cable-note").textContent = cable.note;
        const detail = byId("cable-detail");
        detail.hidden = !cable.detail;
        detail.textContent = cable.detail ?? "";
        const link = byId("cable-link");
        link.hidden = !cable.link;
        if (cable.link) {
            link.textContent = cable.link[0];
            link.href = cable.link[1];
        } else {
            link.removeAttribute("href");
            link.textContent = "";
        }
    }

    function updateProgress() {
        for (const input of checkboxes) {
            input.checked = state.checked.has(input.dataset.check);
        }
        byId("progress").max = checkboxes.length;
        byId("progress").value = state.checked.size;
        byId("progress-count").textContent = `已确认 ${state.checked.size} / ${checkboxes.length}`;
        for (const [index, button] of stepButtons.entries()) {
            const checks = [...panels[index].querySelectorAll("[data-check]")];
            const completed = checks.every((input) => input.checked);
            button.dataset.complete = String(completed);
            button.querySelector(".step-number").textContent = completed ? "✓" : String(index + 1);
            if (completed) button.setAttribute("aria-label", `${button.lastElementChild.textContent}，已完成`);
            else button.removeAttribute("aria-label");
        }
        byId("copy-status").textContent = "";
        byId("clipboard-fallback").hidden = true;
    }

    function showStep(index, moveFocus = false) {
        if (!panels[index]) return;
        state.step = index;
        for (const [position, panel] of panels.entries()) {
            panel.hidden = position !== index;
            if (position === index) stepButtons[position].setAttribute("aria-current", "step");
            else stepButtons[position].removeAttribute("aria-current");
        }
        const last = index === panels.length - 1;
        byId("prev-step").disabled = index === 0;
        byId("next-step").hidden = last;
        byId("see-help").hidden = !last;
        byId("step-count").textContent = `第 ${index + 1} 步，共 ${panels.length} 步`;
        if (moveFocus) panels[index].querySelector("h3").focus();
        persist();
    }

    for (const input of choices) {
        input.checked = state[input.name] === input.value;
        input.addEventListener("change", () => {
            if (!input.checked || state[input.name] === input.value) return;
            state[input.name] = input.value;
            if (input.name === "device") state.checked.clear();
            else for (const key of cableChecks) state.checked.delete(key);
            updateProfile();
            updateProgress();
            persist();
        });
    }

    for (const input of checkboxes) {
        input.addEventListener("change", () => {
            if (input.checked) state.checked.add(input.dataset.check);
            else state.checked.delete(input.dataset.check);
            byId("reset-status").textContent = "";
            updateProgress();
            persist();
        });
    }

    for (const button of stepButtons) {
        button.addEventListener("click", () => showStep(Number(button.dataset.step), true));
    }
    byId("prev-step").addEventListener("click", () => showStep(state.step - 1, true));
    byId("next-step").addEventListener("click", () => showStep(state.step + 1, true));
    byId("reset-progress").addEventListener("click", () => {
        state.checked.clear();
        updateProgress();
        byId("reset-status").textContent = "已清空进度，设备与接法选择已保留。";
        persist();
    });
    byId("copy-checklist").addEventListener("click", async () => {
        const device = devices[state.device];
        const cable = cables[state.cable];
        const text = [
            "CV10 安卓连接配置",
            `接线　${device.name} / ${cable.name} / CV10`,
            cable.note,
            "",
            ...checkboxes.map((input) => {
                const marker = input.checked ? "已确认" : "待检查";
                return `[${marker}] ${input.labels[0].textContent.trim()}`;
            }),
            "",
            "教程　https://rayforloy.github.io/HUAWEI_CV10_EVO/",
        ].join("\n");
        try {
            await navigator.clipboard.writeText(text);
            byId("copy-status").textContent = "已复制配置清单。";
        } catch {
            const fallback = byId("clipboard-fallback");
            fallback.value = text;
            fallback.hidden = false;
            fallback.focus();
            fallback.select();
            byId("copy-status").textContent = "请复制下方已选中的清单文字。";
        }
    });

    updateProfile();
    updateProgress();
    showStep(state.step);
    document.documentElement.classList.add("is-enhanced");
    for (const element of document.querySelectorAll("[data-enhanced]")) element.hidden = false;
})();
