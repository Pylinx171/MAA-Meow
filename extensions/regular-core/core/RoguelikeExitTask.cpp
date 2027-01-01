#include "RoguelikeExitTask.h"

#include "Controller/Controller.h"
#include "Utils/Logger.hpp"
#include "Vision/Matcher.h"

#include <algorithm>
#include <array>

namespace asst::pylinx
{
namespace
{
// 1280x720 坐标系下的肉鸽退出门、弹窗正文与主界面右侧特征区域
const Rect ExitDoorRoi { 0, 0, 320, 160 };
const Rect PopupConfirmRoi { 630, 400, 650, 160 };
const Rect PopupTextRoi { 240, 180, 800, 260 };
const Rect HomeRightRoi { 680, 120, 580, 520 };
constexpr double ExitDoorThreshold = 0.72;
constexpr int MaxExitSteps = 12;
constexpr int MaxConsecutiveUnknown = 3;
}

/** 构造肉鸽安全退出任务，挂载在 StartUpTask 的 exit_roguelike 路径下执行。 */
RoguelikeExitTask::RoguelikeExitTask(const AsstCallback& callback, Assistant* inst, std::string_view task_chain)
    : AbstractTask(callback, inst, task_chain)
{
}

/** 最多执行 12 步逐级退出，确认回到主界面即返回成功；连续 3 帧无有效入口即快速失败。 */
bool RoguelikeExitTask::_run()
{
    LogInfo << "RoguelikeExitTask| 开始通过UI安全退出肉鸽至主界面";
    int consecutive_unknown = 0;

    for (int step = 0; step < MaxExitSteps && !need_exit(); ++step) {
        const cv::Mat image = ctrler()->get_image();
        if (image.empty()) {
            if (!sleep(500)) return false;
            continue;
        }
        if (is_at_home(image)) {
            LogInfo << "RoguelikeExitTask| 已回到主界面 step=" << step;
            return true;
        }
        if (try_click_roguelike_exit_door(image) || try_click_safe_confirm(image) || try_click_return_button(image)) {
            consecutive_unknown = 0;
            continue;
        }
        ++consecutive_unknown;
        LogInfo << "RoguelikeExitTask| 未识别到退出入口 unknown=" << consecutive_unknown << "/" << MaxConsecutiveUnknown;
        if (consecutive_unknown >= MaxConsecutiveUnknown) {
            LogWarn << "RoguelikeExitTask| 连续未识别到退出或返回入口，交由上层兜底";
            return false;
        }
        if (!sleep(1000)) return false;
    }

    LogWarn << "RoguelikeExitTask| 超过最大步数仍未回到主界面";
    return false;
}

/** 通过主界面模板或右侧导航关键字（至少命中 2 项）确认已安全返回游戏首页。 */
bool RoguelikeExitTask::is_at_home(const cv::Mat& image) const
{
    for (const char* task_name : { "StartAtHome", "StartWithSanity" }) {
        Matcher home_matcher(image);
        home_matcher.set_task_info(task_name);
        if (home_matcher.analyze()) return true;
    }
    int hits = 0;
    const auto words = run_ocr(image, HomeRightRoi);
    for (const std::string_view key : { "终端", "作战", "基建", "干员", "采购中心" }) {
        const bool matched = std::ranges::any_of(words, [&](const TextRect& item) {
            return item.text.find(key) != std::string::npos;
        });
        if (matched) ++hits;
    }
    return hits >= 2;
}

/** 匹配并点击左上角肉鸽暂离门图标（保留当前探索存档并退回肉鸽主题页）。 */
bool RoguelikeExitTask::try_click_roguelike_exit_door(const cv::Mat& image)
{
    static constexpr std::array<const char*, 2> Templates = {
        "Roguelike@ExitThenAbandon.png",
        "Roguelike@ExitThenAbandon_mode4.png",
    };
    for (const char* templ : Templates) {
        Matcher door(image);
        door.set_templ(templ);
        door.set_roi(ExitDoorRoi);
        door.set_threshold(ExitDoorThreshold);
        if (const auto res = door.analyze()) {
            LogInfo << "RoguelikeExitTask| 点击肉鸽退出门 templ=" << templ << " score=" << res->score;
            ctrler()->click(res->rect);
            return sleep(1400);
        }
    }
    return false;
}

/** 仅确认普通的离开/返回提示框，遇到含“放弃/终止/撤退”字样的危险弹窗时拒绝点击。 */
bool RoguelikeExitTask::try_click_safe_confirm(const cv::Mat& image)
{
    Matcher confirm(image);
    confirm.set_templ("PopupConfirm.png");
    confirm.set_roi(PopupConfirmRoi);
    confirm.set_threshold(0.75);
    const auto res = confirm.analyze();
    if (!res) return false;

    std::string body;
    for (const auto& item : run_ocr(image, PopupTextRoi)) body += item.text;
    if (contains_any(body, { "放弃", "终止", "撤退", "结算" })) {
        LogWarn << "RoguelikeExitTask| 检测到高危确认弹窗，拒绝点击 body=" << body;
        return false;
    }
    LogInfo << "RoguelikeExitTask| 点击安全返回确认弹窗 body=" << body;
    ctrler()->click(res->rect);
    return sleep(1100);
}

/** 匹配并点击常规左上角返回箭头，逐级从肉鸽主题页/终端退回主界面。 */
bool RoguelikeExitTask::try_click_return_button(const cv::Mat& image)
{
    Matcher back(image);
    back.set_task_info("ReturnButton");
    if (const auto res = back.analyze()) {
        LogInfo << "RoguelikeExitTask| 点击常规返回按钮 score=" << res->score;
        ctrler()->click(res->rect);
        return sleep(1100);
    }
    return false;
}

/** 在指定 ROI 上执行单次 OCR，识别失败时返回空列表。 */
std::vector<TextRect> RoguelikeExitTask::run_ocr(const cv::Mat& image, const Rect& roi) const
{
    OCRer ocr(image);
    ocr.set_roi(roi);
    return ocr.analyze() ? ocr.get_result() : std::vector<TextRect> {};
}

/** 判断文本是否包含任意目标子串。 */
bool RoguelikeExitTask::contains_any(const std::string& text, const std::vector<std::string_view>& needles)
{
    return std::ranges::any_of(needles, [&](std::string_view n) { return text.find(n) != std::string::npos; });
}
}
