// 基建队列交互与宿舍扫描；沿用原真机识别区域及等待时序。
#include "InfrastScheduledShiftTask.h"

#include "Controller/Controller.h"
#include "Task/AbstractTask.h"
#include "Utils/Logger.hpp"
#include "Vision/Matcher.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <regex>

namespace asst::pylinx
{
/** 二队轮换单独处理，主力队换下/换回仍走原有固定队列判据。 */
bool InfrastScheduledShiftTask::rotate_current_queue(const TargetRoom& target, bool& out_swapped)
{
    // 补换或二队轮换：判断当前在岗队列并切换至下一支空闲队列（支持 2 队及 >=3 队顺序轮换）
    const auto img = ctrler()->get_image();
    const bool q1_blue = is_button_blue(img, Queue1BtnRoi);
    const bool q2_blue = is_button_blue(img, Queue2BtnRoi);
    LogInfo << "InfrastScheduledShiftTask| 轮换检查 " << target.room_key
            << " teams=" << target.team_count << " Q1_blue=" << q1_blue << " Q2_blue=" << q2_blue;
    int tap_q = 0;
    if (!q1_blue && q2_blue) {
        tap_q = 2;
    } else if (q1_blue && !q2_blue) {
        tap_q = (target.team_count >= 3) ? 3 : 1;
    } else {
        tap_q = 1;
    }
    bool tapped = false;
    if (tap_q == 3) {
        swipe_and_wait(640, 590, 640, 360, 600);
        if (is_button_blue(ctrler()->get_image(), Queue2BtnRoi)) {
            tapped = tap_and_wait(QueueBtnX, Queue2BtnY, 1200);
        } else {
            swipe_and_wait(640, 360, 640, 590, 600);
            tapped = tap_and_wait(QueueBtnX, Queue1BtnY, 1200);
            tap_q = 1;
        }
    } else if (tap_q > 0) {
        tapped = tap_and_wait(QueueBtnX, (tap_q == 1) ? Queue1BtnY : Queue2BtnY, 1200);
    }
    if (tapped) {
        out_swapped = true;
        LogInfo << "InfrastScheduledShiftTask| 已轮换 " << target.room_key << " -> Q" << tap_q;
    }
    return true;

}

/** 回岗前先检查高优先级队列，滚屏状态随检查与目标位置恢复。 */
bool InfrastScheduledShiftTask::swap_current_room_if_matched(
    const std::string& mode,
    const TargetRoom& target,
    bool& out_swapped)
{
    out_swapped = false;
    if (target.swap_any_active) return rotate_current_queue(target, out_swapped);
    const int desired_q = (mode == "shift_out") ? target.secondary_queue : target.primary_queue;
    const int active_check_q = (mode == "shift_out") ? target.primary_queue : 0;
    if (desired_q <= 0 || desired_q > 3) return false;
    bool scrolled = false;
    if (active_check_q > 0) {
        if (active_check_q >= 3) {
            swipe_and_wait(640, 590, 640, 360, 600);
            scrolled = true;
        }
        const auto img = ctrler()->get_image();
        const Rect& check_roi = (active_check_q == 1) ? Queue1BtnRoi : Queue2BtnRoi;
        // 主力一队在岗时对应按钮应为灰色（非蓝）；若仍为蓝色说明当前已非一队，跳过
        if (is_button_blue(img, check_roi)) {
            LogInfo << "InfrastScheduledShiftTask| " << target.room_key << " 当前非主力一队，跳过";
            return true;
        }
    }
    // 菲亚二队回岗不能撤下同房间正在岗的一队或候选队。
    if (mode == "reapply" && target.protect_queue > 0 && target.protect_queue <= 3 &&
        target.protect_queue != desired_q) {
        if (target.protect_queue >= 3) {
            swipe_and_wait(640, 590, 640, 360, 600);
            scrolled = true;
        }
        const Rect& protect_roi = (target.protect_queue == 1) ? Queue1BtnRoi : Queue2BtnRoi;
        if (!is_button_blue(ctrler()->get_image(), protect_roi)) {
            LogInfo << "InfrastScheduledShiftTask| " << target.room_key << " 高优先级队列 Q"
                    << target.protect_queue << " 正在岗，跳过二队 Q" << desired_q << " 回岗";
            return true;
        }
    }
    if (desired_q >= 3 && !scrolled) {
        swipe_and_wait(640, 590, 640, 360, 600);
    } else if (desired_q <= 2 && scrolled) {
        swipe_and_wait(640, 360, 640, 590, 600);
        scrolled = false;
    }
    const auto img_after = ctrler()->get_image();
    const Rect& tap_roi = (desired_q == 1) ? Queue1BtnRoi : Queue2BtnRoi;
    const int tap_y = (desired_q == 1) ? Queue1BtnY : Queue2BtnY;
    if (!is_button_blue(img_after, tap_roi)) {
        LogInfo << "InfrastScheduledShiftTask| " << target.room_key << " 目标队列已在岗";
        return true;
    }
    // 换队提交存在短暂动画与网络回包，留足等待避免后续右箭头翻页被吞
    if (tap_and_wait(QueueBtnX, tap_y, 1200)) {
        out_swapped = true;
        LogInfo << "InfrastScheduledShiftTask| 已切换 " << target.room_key << " -> Q" << desired_q;
    }
    return true;
}

bool InfrastScheduledShiftTask::wait_bell_and_rest_operators(int wait_seconds)
{
    bool rested = false;
    const int loops = std::max(1, wait_seconds / 3);
    for (int i = 0; i < loops && !need_exit(); ++i) {
        if (!rested && is_button_blue(ctrler()->get_image(), BellCheckRoi)) {
            rested = click_bell_and_rest_once();
            if (rested) {
                sleep(1500);
                break;
            }
        }
        sleep(3000);
    }
    if (!rested && !need_exit()) {
        click_bell_and_rest_once();
    }
    return true;
}

bool InfrastScheduledShiftTask::click_bell_and_rest_once()
{
    if (!tap_and_wait(BellPoint.x, BellPoint.y, 700)) return false;
    const auto img = ctrler()->get_image();
    bool clicked_rest = false;
    for (const auto& w : read_ocr(img, BellListRoi)) {
        if (w.text.find("休整") != std::string::npos) {
            tap_and_wait(w.rect.x + w.rect.width / 2, w.rect.y + w.rect.height / 2, 700);
            clicked_rest = true;
            break;
        }
    }
    tap_and_wait(BlankDismissPoint.x, BlankDismissPoint.y, 500);
    return clicked_rest;
}

std::optional<Rect> InfrastScheduledShiftTask::find_harvest_action(const std::string& text)
{
    std::optional<Rect> found;
    for (const auto& word : read_ocr(ctrler()->get_image(), BellListRoi)) {
        if (word.text != text || word.score < 0.85) continue;
        if (found) {
            LogWarn << "InfrastScheduledShiftTask| 收菜动作不唯一，停止点击 " << text;
            return std::nullopt;
        }
        found = word.rect;
        LogInfo << "InfrastScheduledShiftTask| 收菜动作 " << text << " score=" << word.score;
    }
    return found;
}

/** 无队列轮换时也处理休整；识别或点击失败时停止，不把休整结果当成轮换结果。 */
bool InfrastScheduledShiftTask::handle_harvest_queue_rotation_and_rest()
{
    Matcher bell(ctrler()->get_image());
    bell.set_task_info("InfrastNotification");
    if (!bell.analyze() || need_exit()) return false;
    const auto& rect = bell.get_result().rect;
    if (!tap_and_wait(rect.x + rect.width / 2, rect.y + rect.height / 2, 700)) return false;
    bool rotated = false;
    for (int i = 0; i < 3 && !need_exit(); ++i) {
        const auto action = find_harvest_action("队列轮换");
        if (!action) break;
        if (!tap_and_wait(action->x + action->width / 2, action->y + action->height / 2, 1000)) return rotated;
        rotated = true;
    }
    if (need_exit()) return rotated;
    bool rested = false;
    if (const auto action = find_harvest_action("干员休整")) {
        rested = tap_and_wait(action->x + action->width / 2, action->y + action->height / 2, 700);
        if (!rested || need_exit()) return rotated;
        if (find_harvest_action("干员休整")) {
            LogWarn << "InfrastScheduledShiftTask| 休整点击后仍有提示，停止重复操作 rotated=" << rotated;
            return rotated;
        }
    }
    // 仅在仍可确认基建铃铛时关闭底栏，避免未知页面上的坐标点击。
    Matcher after(ctrler()->get_image());
    after.set_task_info("InfrastNotification");
    if (!after.analyze() || need_exit()) return rotated;
    tap_and_wait(BlankDismissPoint.x, BlankDismissPoint.y, 500);
    LogInfo << "InfrastScheduledShiftTask| 收菜待办完成 rotated=" << rotated << " rest_clicked=" << rested;
    return rotated;
}

bool InfrastScheduledShiftTask::scan_non_work_area(
    bool scan_rest_times,
    int dorm_count,
    std::map<std::string, int>& out_rest_seconds,
    int& out_stationed,
    int& out_capacity)
{
    bool entered = false;
    for (int attempt = 0; attempt < 2 && !need_exit(); ++attempt) {
        if (!tap_and_wait(OverviewEnterPoint.x, OverviewEnterPoint.y, 1200) ||
            !tap_and_wait(NonWorkAreaTabBtn.x, NonWorkAreaTabBtn.y, 900)) {
            return false;
        }
        auto img = ctrler()->get_image();
        // 兜底：若铃铛未点到休整，非工作区右下角仍有蓝色「干员休整」按钮则直接补点
        if (is_button_blue(img, Rect { 1040, 615, 180, 70 })) {
            for (const auto& w : read_ocr(img, Rect { 1020, 600, 220, 100 })) {
                if (w.text.find("休整") != std::string::npos) {
                    tap_and_wait(1130, 650, 900);
                    img = ctrler()->get_image();
                    break;
                }
            }
        }
        std::string stat_text;
        for (const auto& w : read_ocr(img, DormStationRoi)) stat_text += w.text;
        if (parse_room_progress(stat_text, out_stationed, out_capacity)) {
            entered = true;
            break;
        }
        if (attempt == 0) {
            tap_and_wait(BlankDismissPoint.x, BlankDismissPoint.y, 500);
        }
    }
    if (!entered) {
        tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
        return false;
    }

    if (scan_rest_times) {
        for (int i = 0; i < dorm_count && i < 4 && !need_exit(); ++i) {
            if (tap_and_wait(480, DormTabY[i], 600)) {
                read_single_dorm_rest_times(out_rest_seconds);
            }
        }
    }
    tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
    return true;
}

void InfrastScheduledShiftTask::read_single_dorm_rest_times(std::map<std::string, int>& out_rest_seconds)
{
    const auto img = ctrler()->get_image();
    for (int row = 0; row < 5; ++row) {
        const int y = 502 + row * 34;
        std::string name;
        for (const auto& w : read_ocr(img, Rect { 20, y, 138, 32 })) name += w.text;
        name = clean_text(std::move(name));
        if (name.empty()) continue;

        std::string time_str;
        for (const auto& w : read_ocr(img, Rect { 265, y, 120, 32 })) time_str += w.text;
        const int sec = parse_hms_seconds(time_str);
        if (sec > 0) {
            out_rest_seconds[name] = sec;
        }
    }
}

bool InfrastScheduledShiftTask::is_button_blue(const cv::Mat& image, const Rect& roi) const
{
    if (image.empty() || roi.x + roi.width > image.cols || roi.y + roi.height > image.rows) {
        return false;
    }
    int blue = 0;
    const int total = roi.width * roi.height;
    for (int r = roi.y; r < roi.y + roi.height; ++r) {
        for (int c = roi.x; c < roi.x + roi.width; ++c) {
            const auto& px = image.at<cv::Vec3b>(r, c);
            // 适配基建青蓝色按钮（如编辑队列按钮实测 BGR=(130,105,10)）
            if (px[0] >= 100 && px[0] - px[2] >= 60) ++blue;
        }
    }
    return total > 0 && static_cast<double>(blue) / total > 0.12;
}

std::vector<TextRect> InfrastScheduledShiftTask::read_ocr(const cv::Mat& image, const Rect& roi)
{
    if (image.empty() || image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) return {};
    OCRer reader(image, roi, inst());
    reader.set_log_tracing(false);
    if (const auto res = reader.analyze()) return *res;
    return {};
}

int InfrastScheduledShiftTask::parse_hms_seconds(const std::string& text)
{
    static const std::regex re_hms(R"((\d{1,2})\s*[:：]\s*(\d{2})\s*[:：]\s*(\d{2}))");
    std::smatch m;
    if (std::regex_search(text, m, re_hms)) {
        return std::stoi(m[1].str()) * 3600 + std::stoi(m[2].str()) * 60 + std::stoi(m[3].str());
    }
    return 0;
}

std::string InfrastScheduledShiftTask::normalize_room_base(const std::string& raw)
{
    for (const auto fac : SupportedFacilities) {
        if (raw.find(fac) != std::string::npos) return std::string(fac);
    }
    return {};
}

std::string InfrastScheduledShiftTask::clean_text(std::string text)
{
    std::erase_if(text, [](unsigned char ch) { return std::isspace(ch) != 0; });
    return text;
}

bool InfrastScheduledShiftTask::parse_room_progress(const std::string& text, int& cur, int& total)
{
    static const std::regex re_prog(R"((\d+)\s*/\s*(\d+))");
    std::smatch m;
    if (std::regex_search(text, m, re_prog)) {
        cur = std::stoi(m[1].str());
        total = std::stoi(m[2].str());
        return true;
    }
    return false;
}

bool InfrastScheduledShiftTask::tap_and_wait(int x, int y, int delay_ms)
{
    return !need_exit() && ctrler()->click(Rect { x, y, 1, 1 }) && sleep(delay_ms);
}

bool InfrastScheduledShiftTask::swipe_and_wait(int x1, int y1, int x2, int y2, int delay_ms)
{
    return !need_exit() && ctrler()->swipe(Rect { x1, y1, 1, 1 }, Rect { x2, y2, 1, 1 }, 400) &&
           sleep(delay_ms);
}
}
