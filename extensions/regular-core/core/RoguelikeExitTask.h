#pragma once

#include "Task/AbstractTask.h"
#include "Vision/OCRer.h"

#include <string>
#include <string_view>
#include <vector>

namespace asst::pylinx
{
/**
 * 肉鸽退出并放弃存档至主界面任务：
 * 在定期除草高优模块抢占运行中的自动肉鸽后，通过 UI 依次退出探索、放弃当前肉鸽存档、
 * 跳过结算画面并逐级返回主界面，确保后续自动肉鸽恢复时可直接开新局；
 * 若卡在战斗或未知弹窗则快速失败，交由上层关闭游戏兜底。
 */
class RoguelikeExitTask final : public AbstractTask
{
public:
    RoguelikeExitTask(const AsstCallback& callback, Assistant* inst, std::string_view task_chain);
    ~RoguelikeExitTask() override = default;

protected:
    bool _run() override;

private:
    bool is_at_home(const cv::Mat& image) const;
    bool try_click_roguelike_exit_door(const cv::Mat& image);
    bool try_click_roguelike_abandon_confirm(const cv::Mat& image, bool abandon_clicked);
    bool try_click_roguelike_abandon(const cv::Mat& image);
    bool try_click_safe_confirm(const cv::Mat& image);
    bool try_click_return_button(const cv::Mat& image);
    bool try_advance_settlement();
    std::vector<TextRect> run_ocr(const cv::Mat& image, const Rect& roi) const;
    static bool contains_any(const std::string& text, const std::vector<std::string_view>& needles);
};
}
