// 基建队列交互与宿舍扫描；依据 K60 真实样本核对按钮状态与同行心情。
#include "InfrastScheduledShiftTask.h"

#include "Controller/Controller.h"
#include "Task/AbstractTask.h"
#include "Utils/Logger.hpp"
#include "Vision/Matcher.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <regex>
#include <opencv2/imgproc.hpp>

namespace asst::pylinx
{
// K60 空床姓名栏显示“--”；纯符号不计为干员，数字或字母姓名仍保留核验。
bool is_dorm_placeholder(const std::string& text)
{
    static const std::regex placeholder(R"((\s|[[:punct:]]|—|–|－|：|·|…)+)");
    return std::regex_match(text, placeholder);
}

// 真实按钮样本灰底为 RGB=105，HSV 的 S=0、V=105；保守覆盖抗锯齿且排除白色图标。
bool InfrastScheduledShiftTask::is_button_gray(const cv::Mat& image, const Rect& roi) const
{
    if (image.type() != CV_8UC3 || roi.x + roi.width > image.cols || roi.y + roi.height > image.rows) return false;
    cv::Mat hsv, mask;
    cv::cvtColor(image(cv::Rect(roi.x, roi.y, roi.width, roi.height)), hsv, cv::COLOR_BGR2HSV);
    cv::inRange(hsv, cv::Scalar(0, 0, 100), cv::Scalar(180, 10, 160), mask);
    return cv::countNonZero(mask) > roi.width * roi.height * 0.75;
}

// 每次依据可见队列文字校验滚屏位置；未知按钮既不是在岗也不是可切。
int InfrastScheduledShiftTask::queue_button_state(int queue)
{
    if (queue < 1 || queue > 3) return -1;
    if (!swipe_and_wait(640, queue == 3 ? 590 : 360, 640, queue == 3 ? 360 : 590, 600)) return -1;
    const auto image = ctrler()->get_image();
    std::string label;
    // 队列三滚到底后标签下移，不能复用队列二的裁剪区域。
    const int label_y = queue == 1 ? 355 : (queue == 2 ? 505 : 525);
    for (const auto& word : read_ocr(image, Rect { 265, label_y, 160, 45 })) label += word.text;
    if (clean_text(label) != "队列" + std::to_string(queue)) {
        LogWarn << "InfrastScheduledShiftTask| queue label mismatch queue=" << queue << " ocr=" << label;
        return -1;
    }
    const auto& roi = queue == 1 ? Queue1BtnRoi : (queue == 2 ? Queue2BtnRoi : Queue3BtnRoi);
    if (is_button_gray(image, roi)) return 1;
    if (is_button_blue(image, roi)) return 0;
    LogWarn << "InfrastScheduledShiftTask| queue button unknown queue=" << queue << " ocr=" << label;
    return -1;
}

// 切后连续两次确认同一房间及目标在岗；菲亚回岗传入无源队列，其余模式仍复核源队列可切。
bool InfrastScheduledShiftTask::confirm_room_queue(int desired, int source, const std::string& title)
{
    int stable = 0;
    for (int attempt = 0; attempt < 3 && !need_exit(); ++attempt) {
        std::string current;
        for (const auto& word : read_ocr(ctrler()->get_image(), RoomTitleRoi)) current += word.text;
        const bool confirmed = current == title && queue_button_state(desired) == 1 &&
            (source <= 0 || source == desired || queue_button_state(source) == 0);
        stable = confirmed ? stable + 1 : 0;
        if (stable == 2) return true;
        if (!sleep(500)) break;
    }
    return false;
}

/** 二队也必须识别当前队列并确认切换，禁止双蓝或未知时盲点一队。 */
bool InfrastScheduledShiftTask::rotate_current_queue(const TargetRoom& target, bool& out_swapped)
{
    int active = 0;
    for (int queue = 1; queue <= std::min(3, target.team_count); ++queue) {
        if (queue_button_state(queue) == 1) {
            if (active > 0) return false;
            active = queue;
        }
    }
    if (active == 0) return false;
    TargetRoom next = target;
    next.swap_any_active = false;
    next.primary_queue = active;
    next.secondary_queue = active % std::min(3, target.team_count) + 1;
    return swap_current_room_if_matched("rotate", next, out_swapped);
}

/** 菲亚回岗仅要求目标可切或已在岗；普通换班仍校验源队列、容量及心情，保护队列保持优先。 */
bool InfrastScheduledShiftTask::swap_current_room_if_matched(
    const std::string& mode, const TargetRoom& target, bool& out_swapped)
{
    out_swapped = false;
    if (target.swap_any_active) return rotate_current_queue(target, out_swapped);
    const bool leaving = mode == "shift_out" || mode == "rotate";
    const int desired = leaving ? target.secondary_queue : target.primary_queue;
    const int source = leaving ? target.primary_queue : target.secondary_queue;
    std::string title;
    for (const auto& word : read_ocr(ctrler()->get_image(), RoomTitleRoi)) title += word.text;
    const int desired_state = title.empty() ? -1 : queue_button_state(desired);
    const int source_state = title.empty() || source <= 0 ? -1 : queue_button_state(source);
    auto finish = [&](bool confirmed, const char* reason) {
        out_swapped = confirmed;
        LogInfo << "InfrastScheduledShiftTask| mode=" << mode << " room_key=" << target.room_key
                << " desired=" << desired << " desired_state=" << desired_state
                << " source=" << source << " source_state=" << source_state
                << " swapped=" << confirmed << " reason=" << reason;
        return confirmed;
    };
    if (title.empty()) return finish(false, "room_unknown");
    if (mode == "reapply" && target.protect_queue > 0 && target.protect_queue != desired &&
        queue_button_state(target.protect_queue) != 0) return finish(false, "protected_queue");
    // 菲亚回岗无需源队列在岗，切后也不能要求其变蓝；普通换班保留原复核。
    const int confirm_source = mode == "reapply" ? 0 : source;
    if (desired_state == 1) {
        return finish(confirm_room_queue(desired, confirm_source, title), "already_active");
    }
    if (!leaving && mode != "reapply" && !m_ready_rooms.contains(target.room_key)) {
        m_deferred_rooms[target.room_key] = "rest_unverified";
        return finish(false, "rest_unverified");
    }
    if (desired_state != 0 || (mode != "reapply" && source > 0 && source_state != 1)) {
        return finish(false, "queue_not_ready");
    }
    if (mode == "shift_out") {
        if (m_available_slots < 0 || target.op_count <= 0 || target.op_count > m_available_slots) {
            m_deferred_rooms[target.room_key] = m_available_slots < 0 ? "scan_unknown" : "capacity_insufficient";
            return finish(false, "capacity_insufficient");
        }
        m_available_slots -= target.op_count;
    }
    if (queue_button_state(desired) != 0) return finish(false, "desired_changed");
    const int button_y = desired == 1 ? Queue1BtnY : (desired == 2 ? Queue2BtnY : Queue3BtnY);
    if (!tap_and_wait(QueueBtnX, button_y, 1200)) return finish(false, "tap_failed");
    return finish(confirm_room_queue(desired, confirm_source, title), "after_tap");
}

// 有界等待休整提示，只返回实际识别、点击并确认提示消失的结果。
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
        rested = click_bell_and_rest_once();
    }
    return rested && !need_exit();
}

// 休整文字必须唯一且高置信；有界轮询等待网络动画结束，仅在底栏仍展开时收起。
bool InfrastScheduledShiftTask::click_bell_and_rest_once()
{
    if (!tap_and_wait(BellPoint.x, BellPoint.y, 700)) return false;
    const auto action = find_harvest_action("干员休整");
    const bool clicked = action && tap_and_wait(action->x + action->width / 2, action->y + action->height / 2, 1200);
    bool rested = false;
    for (int attempt = 0; clicked && attempt < 3 && !need_exit(); ++attempt) {
        if (!find_harvest_action("干员休整")) {
            rested = true;
            break;
        }
        if (attempt < 2) sleep(800);
    }
    // 底栏自动关闭后禁止再点空白，避免点击穿透进入建筑。
    if (!need_exit() && find_harvest_action("待办事项")) {
        tap_and_wait(BlankDismissPoint.x, BlankDismissPoint.y, 500);
    }
    return rested;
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
            LogWarn << "InfrastScheduledShiftTask| 休整点击后仍有提示，尝试安全收栏后停止 rotated=" << rotated;
        }
    }
    // 用“待办事项”确认底栏仍处于展开态后再点空白收起，避免未收栏干扰后续非工作区导航。
    if (!need_exit() && find_harvest_action("待办事项")) {
        tap_and_wait(BlankDismissPoint.x, BlankDismissPoint.y, 500);
        if (!need_exit() && find_harvest_action("待办事项")) {
            LogWarn << "InfrastScheduledShiftTask| 点击空白后待办底栏仍未关闭";
        }
    }
    LogInfo << "InfrastScheduledShiftTask| 收菜待办完成 rotated=" << rotated << " rest_clicked=" << rested;
    return rotated;
}

// 前扫禁用休整副作用；总人数和逐宿舍选中框均核验，漏页或漏姓名不能冒充完整扫描。
bool InfrastScheduledShiftTask::scan_non_work_area(
    bool scan_rest_times, int dorm_count, std::map<std::string, int>& out_rest_seconds,
    int& out_stationed, int& out_capacity, bool allow_rest)
{
    m_dorm_scan_ok = false;
    m_dorm_occupancy_ok = false;
    m_dorm_empty_slots = 0;
    m_full_operators.clear();
    m_dorm_seen.clear();
    out_rest_seconds.clear();
    if (!tap_and_wait(OverviewEnterPoint.x, OverviewEnterPoint.y, 1200) ||
        !tap_and_wait(NonWorkAreaTabBtn.x, NonWorkAreaTabBtn.y, 900)) return false;
    auto image = ctrler()->get_image();
    if (allow_rest && is_button_blue(image, Rect { 1040, 615, 180, 70 })) {
        for (const auto& word : read_ocr(image, Rect { 1020, 600, 220, 100 })) {
            if (word.text == "干员休整" && word.score >= 0.85) {
                tap_and_wait(word.rect.x + word.rect.width / 2, word.rect.y + word.rect.height / 2, 900);
                image = ctrler()->get_image();
                break;
            }
        }
    }
    std::string progress;
    for (const auto& word : read_ocr(image, DormStationRoi)) progress += word.text;
    const bool entered_non_work = parse_room_progress(progress, out_stationed, out_capacity) &&
        out_capacity == dorm_count * 5 && out_stationed >= 0 && out_stationed <= out_capacity;
    m_dorm_occupancy_ok = entered_non_work;
    bool complete = entered_non_work;
    for (int index = 0; complete && scan_rest_times && index < dorm_count; ++index) {
        complete = scan_single_dorm(index, out_rest_seconds);
    }
    m_dorm_scan_ok = complete && !need_exit() &&
        (!scan_rest_times || static_cast<int>(m_dorm_seen.size()) == out_stationed);
    LogInfo << "宿舍扫描 overview=" << out_stationed << " names=" << m_dorm_seen.size()
            << " empty=" << m_dorm_empty_slots << " complete=" << m_dorm_scan_ok;
    if (entered_non_work) {
        tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
    } else {
        LogWarn << "InfrastScheduledShiftTask| 未确认进入非工作区，跳过返回点击避免触发离开基建弹窗 progress=" << progress;
    }
    return m_dorm_scan_ok;
}

// 真实样本选中宿舍顶边白色占比100%，未选中最高8.8%；容忍顶边中心上下2px偏移。
bool InfrastScheduledShiftTask::scan_single_dorm(int index, std::map<std::string, int>& rest_seconds)
{
    if (!tap_and_wait(480, DormTabY[index], 600)) return false;
    const auto image = ctrler()->get_image();
    if (image.cols < 1280 || image.rows < 720 || image.type() != CV_8UC3) return false;
    cv::Mat white;
    double max_white_ratio = 0.0;
    const int center_y = DormTopBorderY[index];
    for (int y = center_y - 2; y <= center_y + 2; ++y) {
        cv::inRange(image(cv::Rect(450, y, 750, 1)), cv::Scalar(240, 240, 240), cv::Scalar(255, 255, 255), white);
        max_white_ratio = std::max(max_white_ratio, cv::countNonZero(white) / static_cast<double>(white.total()));
    }
    if (max_white_ratio < 0.95) {
        LogWarn << "InfrastScheduledShiftTask| dorm border unverified index=" << index << " max_white_ratio=" << max_white_ratio;
        return false;
    }
    return read_single_dorm_rest_times(rest_seconds) && !need_exit();
}

// 同行核对姓名、时间与完整的24/24，空白和横杠均不作为零秒证据。
bool InfrastScheduledShiftTask::read_single_dorm_rest_times(std::map<std::string, int>& out_rest_seconds)
{
    const auto img = ctrler()->get_image();
    if (img.cols < 1280 || img.rows < 720 || img.type() != CV_8UC3) return false;
    cv::Mat mood_image;
    cv::cvtColor(img, mood_image, cv::COLOR_BGR2GRAY);
    // 真实样本阈值170可同时保留黑色当前值与低对比度的“/24”，150会漏掉后者。
    cv::threshold(mood_image, mood_image, 170, 255, cv::THRESH_BINARY);
    cv::cvtColor(mood_image, mood_image, cv::COLOR_GRAY2BGR);
    for (int row = 0; row < 5; ++row) {
        const int y = 502 + row * 32;
        std::string name;
        for (const auto& w : read_ocr(img, Rect { 20, y, 138, 32 })) name += w.text;
        name = clean_text(std::move(name));
        if (name.empty()) continue;
        if (is_dorm_placeholder(name)) {
            ++m_dorm_empty_slots;
            continue;
        }
        m_dorm_seen.insert(name);

        std::string time_str;
        for (const auto& w : read_ocr(img, Rect { 265, y, 120, 32 })) time_str += w.text;
        const int sec = parse_hms_seconds(time_str);
        if (sec > 0) {
            out_rest_seconds[name] = sec;
            m_full_operators.erase(name);
        } else {
            std::string mood;
            for (const auto& word : read_ocr(mood_image, Rect { 158, y, 107, 32 })) mood += word.text;
            if (clean_text(mood) == "24/24" && !out_rest_seconds.contains(name)) m_full_operators.insert(name);
        }
    }
    return true;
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

// 非法分秒不计入正休息时间，是否恢复完成必须另有满心情证据。
int InfrastScheduledShiftTask::parse_hms_seconds(const std::string& text)
{
    static const std::regex re_hms(R"((\d{1,2})\s*[:：]\s*(\d{2})\s*[:：]\s*(\d{2}))");
    std::smatch m;
    if (std::regex_search(text, m, re_hms)) {
        const int minutes = std::stoi(m[2].str());
        const int seconds = std::stoi(m[3].str());
        if (minutes < 60 && seconds < 60) return std::stoi(m[1].str()) * 3600 + minutes * 60 + seconds;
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
