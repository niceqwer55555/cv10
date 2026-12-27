// SPDX-License-Identifier: BSL-1.0
// 主机侧验证注视停留判定与面板求交，不需要 Android / EGL / OpenXR 运行时。
#include <cassert>
#include <cmath>
#include <cstdio>

#include "cv10_launcher_pointer.hpp"

using namespace cv10_launcher;

static constexpr XrTime kSecond = 1'000'000'000LL;
static int pass = 0, fail = 0;

static void
check(const char *name, bool ok)
{
	if (ok) {
		++pass;
		std::printf("PASS  %s\n", name);
	} else {
		++fail;
		std::printf("FAIL  %s\n", name);
	}
}

int
main()
{
	// 1 s 凝视后触发一次，之后持续凝视不重复触发。
	{
		GazeDwell dwell;
		int clicks = 0;
		XrTime t = 5 * kSecond;
		for (int i = 0; i < 60; ++i) {
			if (dwell.update(t, true, 0.2f, -0.1f)) ++clicks;
			t += 16'000'000LL;
		}
		check("1 秒内不触发", clicks == 0);
		check("接近 1 秒时进度递增", dwell.progress(t) > 0.9f && dwell.progress(t) < 1.0f);
		for (int i = 0; i < 120; ++i) {
			if (dwell.update(t, true, 0.2f, -0.1f)) ++clicks;
			t += 16'000'000LL;
		}
		check("满 1 秒触发且持续凝视仅触发一次", clicks == 1);
		check("触发后进度保持 1", dwell.progress(t) >= 1.0f);
	}

	// 手抖容差内不重置；移到另一个目标必须重新计时。
	{
		GazeDwell dwell;
		XrTime t = 0;
		for (int i = 0; i < 55; ++i) {
			dwell.update(t, true, 0.2f + (i % 2 ? 0.01f : -0.01f), -0.1f);
			t += 16'000'000LL;
		}
		check("轻微抖动不重置停留", dwell.progress(t) > 0.8f);
		dwell.update(t, true, -0.4f, 0.3f);
		check("切换目标重置停留", dwell.progress(t) == 0.0f);
		check("新目标凝视 1 秒后触发", dwell.update(t + kSecond, true, -0.4f, 0.3f));
	}

	// 视线移开后回到目标，重新累计。
	{
		GazeDwell dwell;
		dwell.update(0, true, 0.1f, 0.1f);
		dwell.update(500'000'000LL, false, 0.0f, 0.0f);
		check("视线移开重置停留", dwell.progress(500'000'000LL) == 0.0f);
		check("回看后未立即触发", !dwell.update(600'000'000LL, true, 0.1f, 0.1f));
		check("回看满 1 秒后触发", dwell.update(1'700'000'000LL, true, 0.1f, 0.1f));
	}

	// 头控凝视射线与面板求交：正对面板中心时应命中，且能生成准星。
	{
		const XrPosef panel{{0, 0, 0, 1}, {0, 0, -2.0f}};
		const Aim aim{{0, 0, 0}, {0, 0, -1}};
		const PanelHit hit = intersect_panel(aim, panel, 3.2f, 1.8f);
		check("头控视线命中面板中心", hit.valid && std::abs(hit.x) < 0.01f && std::abs(hit.y) < 0.01f);
		const Pointer pointer = pointer_geometry(aim, hit, 0.5f);
		check("注视准星可见", pointer.near_hit && pointer.ring_alpha > 0.5f && pointer.ring_size > 0);
		check("未命中面板时无准星", !pointer_geometry(aim, {}, 0.0f).near_hit);
	}

	std::printf("\n结果: %d passed, %d failed\n", pass, fail);
	return fail == 0 ? 0 : 1;
}
