// 定时换班规划与候选队执行；保留本机已使用的状态流转。
#include "InfrastScheduledShiftTask.h"

#include "Controller/Controller.h"
#include "Task/AbstractTask.h"
#include "Utils/Logger.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <regex>

namespace asst::pylinx
{
namespace
{
std::vector<InfrastScheduledShiftTask::TargetRoom> parse_targets(const json::value& params, const std::string& key = "targets")
{
    std::vector<InfrastScheduledShiftTask::TargetRoom> result;
    const auto arr_opt = params.find<json::array>(key);
    if (!arr_opt) {
        return result;
    }
    for (const auto& item : *arr_opt) {
        InfrastScheduledShiftTask::TargetRoom t;
        t.room_key = item.get("room_key", std::string {});
        t.display_name = item.get("display_name", std::string {});
        t.primary_queue = item.get("primary_queue", 0);
        t.secondary_queue = item.get("secondary_queue", 0);
        t.op_count = std::max(0, item.get("op_count", 5));
        t.team_count = std::max(2, item.get("team_count", 2));
        t.swap_any_active = item.get("swap_any_active", false);
        if (const auto ops_opt = item.find<json::array>("primary_ops")) {
            for (const auto& op : *ops_opt) {
                if (op.is_string() && !op.as_string().empty()) {
                    t.primary_ops.emplace_back(op.as_string());
                }
            }
        }
        if (!t.room_key.empty() && (t.primary_queue > 0 || t.swap_any_active)) {
            result.push_back(std::move(t));
        }
    }
    return result;
}

// 从房间标题（如「制造站2贵金属」「发电站3」）直接解析房间序号，未带数字时返回 0
int parse_room_seq_from_title(const std::string& title, const std::string& base)
{
    const auto pos = title.find(base);
    if (pos == std::string::npos) return 0;
    size_t idx = pos + base.size();
    while (idx < title.size() && std::isspace(static_cast<unsigned char>(title[idx]))) ++idx;
    if (idx < title.size() && title[idx] >= '1' && title[idx] <= '9') {
        return title[idx] - '0';
    }
    return 0;
}

void fill_shift_details(
    const std::string& mode,
    const std::vector<std::string>& swapped,
    const std::map<std::string, int>& rest_seconds,
    int stationed,
    int capacity,
    json::value& out_details,
    const std::vector<std::string>& candidate_swapped = {})
{
    json::array swapped_json;
    for (const auto& key : swapped) swapped_json.emplace_back(key);
    json::array candidate_json;
    for (const auto& key : candidate_swapped) candidate_json.emplace_back(key);
    json::object rest_json;
    for (const auto& [name, sec] : rest_seconds) rest_json[name] = sec;
    out_details["mode"] = mode;
    out_details["swapped_rooms"] = std::move(swapped_json);
    out_details["candidate_swapped_rooms"] = std::move(candidate_json);
    out_details["dorm_rest_times"] = std::move(rest_json);
    out_details["dorm_stationed"] = stationed;
    out_details["dorm_capacity"] = capacity;
}

bool is_op_resting(const std::string& op, const std::map<std::string, int>& rest_seconds)
{
    if (op.empty()) return false;
    if (const auto it = rest_seconds.find(op); it != rest_seconds.end() && it->second > 0) return true;
    for (const auto& [name, sec] : rest_seconds) {
        if (sec > 0 && (name.find(op) != std::string::npos || op.find(name) != std::string::npos)) {
            return true;
        }
    }
    return false;
}

// 恢复定时后重扫筛选：若控制中枢仍在休息则全体延后，否则返回已恢复完成的房间
std::vector<InfrastScheduledShiftTask::TargetRoom> filter_ready_rescan_targets(
    const std::vector<InfrastScheduledShiftTask::TargetRoom>& targets,
    const std::map<std::string, int>& rest_seconds)
{
    for (const auto& t : targets) {
        if (t.room_key.rfind("控制中枢", 0) == 0) {
            for (const auto& op : t.primary_ops) {
                if (is_op_resting(op, rest_seconds)) return {};
            }
        }
    }
    std::vector<InfrastScheduledShiftTask::TargetRoom> ready;
    for (const auto& t : targets) {
        bool any_resting = false;
        for (const auto& op : t.primary_ops) {
            if (is_op_resting(op, rest_seconds)) {
                any_resting = true;
                break;
            }
        }
        if (!any_resting) ready.push_back(t);
    }
    return ready;
}
}

InfrastScheduledShiftTask::InfrastScheduledShiftTask(AbstractTask& task)
    : InstHelper(task.inst())
{
}

bool InfrastScheduledShiftTask::run(
    const json::value& params,
    json::value& out_details,
    bool& out_need_dorm_fill)
{
    const std::string mode = params.get("mode", std::string {});
    const auto targets = parse_targets(params);
    const int dorm_count = std::clamp(params.get("dorm_count", 4), 1, 4);
    const int wait_seconds = std::clamp(params.get("wait_bell_seconds", 30), 3, 60);
    const bool valid_mode =
        mode == "shift_out" || mode == "shift_back" || mode == "shift_back_rescan" || mode == "secondary_shift";
    if (!valid_mode || targets.empty()) {
        LogError << "InfrastScheduledShiftTask| 无效换班参数 mode=" << mode;
        return false;
    }

    if (mode == "secondary_shift") return run_secondary(targets, wait_seconds, dorm_count, out_details, out_need_dorm_fill);
    if (mode == "shift_back_rescan") return run_rescan(targets, dorm_count, out_details, out_need_dorm_fill);

    LogInfo << "InfrastScheduledShiftTask| 开始定时换班 mode=" << mode << " targets=" << targets.size();
    std::vector<std::string> swapped;
    if (!execute_room_swaps(mode, targets, swapped)) {
        return false;
    }

    // 仅在本次实际换出过队伍时等待铃铛并点击干员休整，避免无换班时无效空等
    if (!swapped.empty()) {
        const int delay_sec = (mode == "shift_out") ? wait_seconds : 3;
        wait_bell_and_rest_operators(delay_sec);
    }

    std::map<std::string, int> rest_seconds;
    int stationed = 0;
    int capacity = dorm_count * 5;
    const bool scanned = scan_non_work_area(true, dorm_count, rest_seconds, stationed, capacity);
    const auto candidate_swapped = mode == "shift_back" && scanned
        ? swap_candidates(params, dorm_count, rest_seconds, stationed, capacity) : std::vector<std::string> {};

    out_need_dorm_fill = (capacity > 0 && stationed < capacity);
    fill_shift_details(mode, swapped, rest_seconds, stationed, capacity, out_details, candidate_swapped);
    LogInfo << "InfrastScheduledShiftTask| 完成 swapped=" << swapped.size()
            << " rest_ops=" << rest_seconds.size() << " dorm=" << stationed << "/" << capacity;
    return true;
}

// 二队轮换与宿舍重扫分别封装，避免把多种模式的状态混入一次换班。
bool InfrastScheduledShiftTask::run_secondary(
    const std::vector<TargetRoom>& targets, int wait_seconds, int dorm_count,
    json::value& out_details, bool& out_need_dorm_fill)
{
    const std::string mode = "secondary_shift";
    LogInfo << "InfrastScheduledShiftTask| 开始二队换班 targets=" << targets.size();
    std::vector<std::string> swapped;
    if (!execute_room_swaps(mode, targets, swapped)) {
        return false;
    }
    if (!swapped.empty()) {
        wait_bell_and_rest_operators(wait_seconds);
    }
    std::map<std::string, int> dummy_rest;
    int stationed = 0;
    int capacity = dorm_count * 5;
    const bool scanned = scan_non_work_area(false, dorm_count, dummy_rest, stationed, capacity);
    out_need_dorm_fill = (scanned && capacity > 0 && stationed < capacity);
    fill_shift_details(mode, swapped, {}, stationed, capacity, out_details);
    LogInfo << "InfrastScheduledShiftTask| 二队换班完成 swapped=" << swapped.size()
            << " dorm=" << stationed << "/" << capacity;
    return true;
}

bool InfrastScheduledShiftTask::has_empty_dorm_slot(int dorm_count)
{
    std::map<std::string, int> dummy_rest;
    int stationed = 0;
    const int safe_dorms = std::clamp(dorm_count, 1, 4);
    int capacity = safe_dorms * 5;
    const bool scanned = scan_non_work_area(false, safe_dorms, dummy_rest, stationed, capacity);
    LogInfo << "InfrastScheduledShiftTask| 收菜宿舍空位检查 scanned=" << scanned
            << " dorm=" << stationed << "/" << capacity;
    return scanned && capacity > 0 && stationed < capacity;
}

bool InfrastScheduledShiftTask::run_rescan(
    const std::vector<TargetRoom>& targets, int dorm_count,
    json::value& out_details, bool& out_need_dorm_fill)
{
    const std::string mode = "shift_back_rescan";
    std::map<std::string, int> rest_seconds;
    int stationed = 0;
    int capacity = dorm_count * 5;
    scan_non_work_area(true, dorm_count, rest_seconds, stationed, capacity);
    const auto ready = filter_ready_rescan_targets(targets, rest_seconds);
    std::vector<std::string> swapped;
    if (!ready.empty() && execute_room_swaps("shift_back", ready, swapped) && !swapped.empty()) {
        wait_bell_and_rest_operators(3);
        std::map<std::string, int> dummy_rest;
        scan_non_work_area(false, dorm_count, dummy_rest, stationed, capacity);
    }
    out_need_dorm_fill = (capacity > 0 && stationed < capacity);
    fill_shift_details(mode, swapped, rest_seconds, stationed, capacity, out_details);
    LogInfo << "InfrastScheduledShiftTask| 重扫恢复 ready=" << ready.size()
        << " swapped=" << swapped.size() << " rest_ops=" << rest_seconds.size();
    return true;
}

// 使用本次宿舍实测容量筛选候选，识别失败时由调用方禁止换下。
std::vector<std::string> InfrastScheduledShiftTask::swap_candidates(
    const json::value& params, int dorm_count, std::map<std::string, int>& rest_seconds,
    int& stationed, int& capacity)
{
    const int active_resting = static_cast<int>(rest_seconds.size());
    int available_slots = std::max(capacity - stationed, capacity - active_resting);
    std::vector<TargetRoom> selected_candidates;
    // 只接收明确勾选且尚未换下的候选；不再盲猜会客室或当前队列。
    if (available_slots > 0) {
        for (const auto& candidate : parse_targets(params, "candidate_targets")) {
            if (candidate.op_count <= 0 || candidate.op_count > available_slots) continue;
            selected_candidates.push_back(candidate);
            available_slots -= candidate.op_count;
        }
    }
    std::vector<std::string> candidate_swapped;
    if (!selected_candidates.empty()) {
        execute_room_swaps("shift_out", selected_candidates, candidate_swapped);
        if (!candidate_swapped.empty()) {
            wait_bell_and_rest_operators(15);
            rest_seconds.clear();
            scan_non_work_area(true, dorm_count, rest_seconds, stationed, capacity);
        }
        LogInfo << "InfrastScheduledShiftTask| 候选换下 selected=" << selected_candidates.size()
                << " swapped=" << candidate_swapped.size() << " available_slots=" << available_slots;
    }

    return candidate_swapped;
}

// 扫描真实宿舍恢复时间，同时保留目标与队友的休息证据。
InfrastScheduledShiftTask::FiammettaDormStatus InfrastScheduledShiftTask::scan_dorm_status_for_fiammetta(int dorm_count)
{
    FiammettaDormStatus status;
    const int safe_dorms = std::clamp(dorm_count, 1, 4);
    status.preferred_dorm_index = safe_dorms;
    status.capacity = safe_dorms * 5;
    if (!tap_and_wait(OverviewEnterPoint.x, OverviewEnterPoint.y, 1200) ||
        !tap_and_wait(NonWorkAreaTabBtn.x, NonWorkAreaTabBtn.y, 900)) {
        return status;
    }
    std::string stat_text;
    for (const auto& w : read_ocr(ctrler()->get_image(), DormStationRoi)) stat_text += w.text;
    parse_room_progress(stat_text, status.stationed, status.capacity);
    for (int i = 0; i < safe_dorms && !need_exit(); ++i) {
        if (!tap_and_wait(480, DormTabY[i], 600)) continue;
        std::map<std::string, int> dorm_rest;
        read_single_dorm_rest_times(dorm_rest);
        status.active_resting += static_cast<int>(dorm_rest.size());
        if (dorm_rest.empty()) {
            status.preferred_dorm_index = i + 1;
        }
        for (const auto& [name, sec] : dorm_rest) {
            if (sec > 0) status.resting_operators[name] = std::max(status.resting_operators[name], sec);
            if (name.find("菲亚梅塔") != std::string::npos && sec > status.fiammetta_rest_seconds) {
                status.fiammetta_rest_seconds = sec;
            }
        }
    }
    tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
    status.scanned = true;
    return status;
}

bool InfrastScheduledShiftTask::reapply_room_queue(const TargetRoom& target)
{
    if (target.room_key.empty() || target.primary_queue <= 0) return false;
    std::vector<std::string> swapped;
    return execute_room_swaps("reapply", { target }, swapped);
}

bool InfrastScheduledShiftTask::execute_room_swaps(
    const std::string& mode,
    const std::vector<TargetRoom>& targets,
    std::vector<std::string>& out_swapped)
{
    if (!tap_and_wait(OverviewEnterPoint.x, OverviewEnterPoint.y, 1200) ||
        !tap_and_wait(FirstEditQueueBtn.x, FirstEditQueueBtn.y, 1000)) {
        return false;
    }
    std::map<std::string, int> facility_seq;
    int last_cur = 0;
    int stuck_retries = 0;
    int matched_targets = 0;
    for (int step = 0; step < 28 && !need_exit(); ++step) {
        const auto img = ctrler()->get_image();
        std::string title_text;
        for (const auto& w : read_ocr(img, RoomTitleRoi)) title_text += w.text;
        std::string prog_text;
        for (const auto& w : read_ocr(img, RoomProgressRoi)) prog_text += w.text;
        int cur = 0;
        int total = 0;
        parse_room_progress(prog_text, cur, total);
        if (cur > 0 && cur == last_cur) {
            // 换队动画未结束时右箭头点击可能被吞，停在原地则重试翻页而不重复累加房间序号
            if (++stuck_retries >= 3) {
                LogInfo << "InfrastScheduledShiftTask| 房间翻页连续停滞 cur=" << cur << "，提前结束";
                break;
            }
            if (!tap_and_wait(NextRoomArrowBtn.x, NextRoomArrowBtn.y, 900)) return false;
            continue;
        }
        stuck_retries = 0;
        if (cur > 0) last_cur = cur;
        const std::string base = normalize_room_base(title_text);
        if (!base.empty()) {
            const int title_seq = parse_room_seq_from_title(title_text, base);
            const int seq = (title_seq > 0) ? title_seq : ++facility_seq[base];
            facility_seq[base] = std::max(facility_seq[base], seq);
            const std::string room_key = base + "#" + std::to_string(seq);
            for (const auto& t : targets) {
                if (t.room_key == room_key) {
                    bool swapped = false;
                    swap_current_room_if_matched(mode, t, swapped);
                    if (swapped) out_swapped.push_back(room_key);
                    ++matched_targets;
                    break;
                }
            }
            if (matched_targets >= static_cast<int>(targets.size())) break;
        }
        if (total > 0 && cur >= total) break;
        if (!tap_and_wait(NextRoomArrowBtn.x, NextRoomArrowBtn.y, 700)) return false;
    }
    tap_and_wait(PopupDismissPoint.x, PopupDismissPoint.y, 600);
    tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
    return true;
}
}
