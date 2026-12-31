// 定时换班规划与候选队执行；保留本机已使用的状态流转。
#include "InfrastScheduledShiftTask.h"

#include "Controller/Controller.h"
#include "Task/AbstractTask.h"
#include "Utils/Logger.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <regex>
#include <iterator>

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

// 去除空白；含汉字且以 ASCII 噪声开头时剥离前导 ASCII（如 L至简 -> 至简、1苍苔 -> 苍苔）。
std::string normalize_operator_name(std::string text)
{
    std::erase_if(text, [](unsigned char ch) { return std::isspace(ch) != 0; });
    size_t first_cjk = std::string::npos;
    for (size_t i = 0; i < text.size(); ++i) {
        if (static_cast<unsigned char>(text[i]) >= 0xE4) {
            first_cjk = i;
            break;
        }
    }
    if (first_cjk != std::string::npos && first_cjk > 0) {
        bool ascii_prefix = true;
        for (size_t i = 0; i < first_cjk; ++i) {
            if (static_cast<unsigned char>(text[i]) >= 0x80) {
                ascii_prefix = false;
                break;
            }
        }
        if (ascii_prefix) {
            text.erase(0, first_cjk);
        }
    }
    return text;
}

// 提取 UTF-8 字符串前 target_count 个汉字（3 字节且首字节 0xE4..0xEF）；不足返回空串。
std::string leading_cjk_prefix(const std::string& text, int target_count)
{
    std::string prefix;
    int count = 0;
    for (size_t i = 0; i < text.size();) {
        const unsigned char ch = static_cast<unsigned char>(text[i]);
        if (ch >= 0xE4 && ch <= 0xEF && i + 2 < text.size()) {
            prefix.append(text, i, 3);
            if (++count == target_count) return prefix;
            i += 3;
        } else {
            ++i;
        }
    }
    return {};
}

// 归一化后相等，或双方前 4 个汉字相同视为同一干员（兼容宿舍截断/尾字错认，防短名与异格误配）。
bool operator_names_match(const std::string& a, const std::string& b)
{
    const auto na = normalize_operator_name(a);
    const auto nb = normalize_operator_name(b);
    if (na.empty() || nb.empty()) return false;
    if (na == nb) return true;
    const auto pa = leading_cjk_prefix(na, 4);
    return !pa.empty() && pa == leading_cjk_prefix(nb, 4);
}

// 必须逐行识别为满心情或空床；保护名单按现有 OCR 容错匹配，未知住户禁止清空。
bool can_clear_fiammetta_dorm(const std::set<std::string>& names, const std::set<std::string>& full,
    int empty_slots, const std::vector<std::string>& protected_ops)
{
    return names.size() + empty_slots == 5 && names == full &&
        std::none_of(names.begin(), names.end(), [&](const auto& name) {
            return std::any_of(protected_ops.begin(), protected_ops.end(),
                [&](const auto& op) { return operator_names_match(name, op); });
        });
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

// 宿舍扫描成功时，不在休息名单内的干员均视为已满心情/已就绪；中枢未就绪则其他房间一并等待。
std::vector<InfrastScheduledShiftTask::TargetRoom> filter_ready_rescan_targets(
    const std::vector<InfrastScheduledShiftTask::TargetRoom>& targets,
    const std::map<std::string, int>& rest_seconds,
    bool scanned)
{
    if (!scanned) return {};
    const auto is_resting = [&](const std::string& op) {
        return std::any_of(rest_seconds.begin(), rest_seconds.end(),
            [&](const auto& kv) { return operator_names_match(kv.first, op); });
    };
    const auto ready = [&](const auto& target) {
        return !target.primary_ops.empty() &&
            std::none_of(target.primary_ops.begin(), target.primary_ops.end(), is_resting);
    };
    for (const auto& target : targets) {
        if (target.room_key.rfind("控制中枢", 0) == 0 && !ready(target)) return {};
    }
    std::vector<InfrastScheduledShiftTask::TargetRoom> result;
    std::copy_if(targets.begin(), targets.end(), std::back_inserter(result), ready);
    return result;
}
}

InfrastScheduledShiftTask::InfrastScheduledShiftTask(AbstractTask& task)
    : InstHelper(task.inst())
{
}

// 换下前纯扫描预留容量，换回与重扫共用完整证据门控；部分失败也回传已确认结果。
bool InfrastScheduledShiftTask::run(
    const json::value& params, json::value& out_details, bool& out_need_dorm_fill)
{
    const std::string mode = params.get("mode", std::string {});
    const auto targets = parse_targets(params);
    const int dorm_count = std::clamp(params.get("dorm_count", 4), 1, 4);
    const int wait_seconds = std::clamp(params.get("wait_bell_seconds", 30), 3, 60);
    if (targets.empty()) return false;
    if (mode == "secondary_shift") return run_secondary(targets, wait_seconds, dorm_count, out_details, out_need_dorm_fill);
    if (mode != "shift_out" && mode != "shift_back" && mode != "shift_back_rescan") return false;
    m_deferred_rooms.clear();
    std::map<std::string, int> rest_seconds;
    int stationed = 0;
    int capacity = dorm_count * 5;
    scan_non_work_area(true, dorm_count, rest_seconds, stationed, capacity, false);
    m_available_slots = m_dorm_scan_ok ? capacity - stationed + static_cast<int>(m_full_operators.size()) : -1;
    const auto eligible = mode == "shift_out" ? targets
        : filter_ready_rescan_targets(targets, rest_seconds, m_dorm_scan_ok);
    m_ready_rooms.clear();
    for (const auto& target : eligible) m_ready_rooms.insert(target.room_key);
    std::vector<std::string> swapped;
    const bool navigated = execute_room_swaps(mode, targets, swapped);
    if (!navigated) m_dorm_scan_ok = false;
    if (navigated && !swapped.empty()) {
        wait_bell_and_rest_operators(mode == "shift_out" ? wait_seconds : 3);
        scan_non_work_area(true, dorm_count, rest_seconds, stationed, capacity);
    }
    const auto candidates = mode != "shift_out" && m_dorm_scan_ok
        ? swap_candidates(params, dorm_count, rest_seconds, stationed, capacity) : std::vector<std::string> {};
    // 休息名单不完整只阻止回岗；已确认的物理空床仍允许保留住户补位。
    out_need_dorm_fill = m_dorm_occupancy_ok && stationed < capacity;
    fill_shift_details(mode, swapped, rest_seconds, stationed, capacity, out_details, candidates);
    fill_shift_evidence(out_details);
    LogInfo << "InfrastScheduledShiftTask| 换班核验" << out_details;
    return true;
}

// 新证据单独扩展回报，正休息秒数保持旧协议和菲亚路径的语义。
void InfrastScheduledShiftTask::fill_shift_evidence(json::value& details) const
{
    json::array full;
    for (const auto& name : m_full_operators) full.emplace_back(name);
    details["shift_evidence_version"] = 1;
    details["dorm_scan_ok"] = m_dorm_scan_ok;
    details["dorm_full_operators"] = std::move(full);
    details["deferred_rooms"] = m_deferred_rooms;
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

// 补前与补后复用轻量扫描，避免完整休息名单失败误拦空床补位。
bool InfrastScheduledShiftTask::read_dorm_occupancy(int dorm_count, int& stationed, int& capacity)
{
    std::map<std::string, int> dummy_rest;
    return scan_non_work_area(false, std::clamp(dorm_count, 1, 4), dummy_rest, stationed, capacity, false);
}

// 收菜仅在总览可靠且实际未满时补位，未知人数不作为空床。
bool InfrastScheduledShiftTask::has_empty_dorm_slot(int dorm_count)
{
    int stationed = 0;
    const int safe_dorms = std::clamp(dorm_count, 1, 4);
    int capacity = safe_dorms * 5;
    const bool scanned = read_dorm_occupancy(safe_dorms, stationed, capacity);
    LogInfo << "InfrastScheduledShiftTask| 收菜宿舍空位检查 scanned=" << scanned
            << " dorm=" << stationed << "/" << capacity;
    return scanned && capacity > 0 && stationed < capacity;
}

// 候选与普通换下共用逐房间预算，已在目标队列时可幂等确认而不重复扣位。
std::vector<std::string> InfrastScheduledShiftTask::swap_candidates(
    const json::value& params, int dorm_count, std::map<std::string, int>& rest_seconds,
    int& stationed, int& capacity)
{
    const auto candidates = parse_targets(params, "candidate_targets");
    std::vector<std::string> swapped;
    m_available_slots = m_dorm_scan_ok ? capacity - stationed + static_cast<int>(m_full_operators.size()) : -1;
    if (!candidates.empty() && !execute_room_swaps("shift_out", candidates, swapped)) m_dorm_scan_ok = false;
    if (m_dorm_scan_ok && !swapped.empty()) {
        wait_bell_and_rest_operators(15);
        scan_non_work_area(true, dorm_count, rest_seconds, stationed, capacity);
    }
    return swapped;
}

// 扫描真实宿舍恢复时间，同时保留目标与队友的休息证据。
InfrastScheduledShiftTask::FiammettaDormStatus InfrastScheduledShiftTask::scan_dorm_status_for_fiammetta(
    int dorm_count, const std::vector<std::string>& protected_ops)
{
    FiammettaDormStatus status;
    const int safe_dorms = std::clamp(dorm_count, 1, 4);
    status.capacity = safe_dorms * 5;
    if (!tap_and_wait(OverviewEnterPoint.x, OverviewEnterPoint.y, 1200) ||
        !tap_and_wait(NonWorkAreaTabBtn.x, NonWorkAreaTabBtn.y, 900)) {
        return status;
    }
    std::string stat_text;
    for (const auto& w : read_ocr(ctrler()->get_image(), DormStationRoi)) stat_text += w.text;
    bool complete = parse_room_progress(stat_text, status.stationed, status.capacity) &&
        status.capacity == safe_dorms * 5 && status.stationed >= 0 && status.stationed <= status.capacity;
    std::set<std::string> seen;
    for (int i = 0; complete && i < safe_dorms && !need_exit(); ++i) {
        m_dorm_seen.clear();
        m_full_operators.clear();
        m_dorm_empty_slots = 0;
        std::map<std::string, int> dorm_rest;
        complete = scan_single_dorm(i, dorm_rest);
        seen.insert(m_dorm_seen.begin(), m_dorm_seen.end());
        status.active_resting += static_cast<int>(dorm_rest.size());
        if (complete && can_clear_fiammetta_dorm(m_dorm_seen, m_full_operators, m_dorm_empty_slots, protected_ops)) {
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
    status.scanned = complete && !need_exit() && static_cast<int>(seen.size()) == status.stationed;
    LogInfo << "菲亚宿舍核验 scanned=" << status.scanned << " safe_dorm=" << status.preferred_dorm_index;
    return status;
}

// 导航成功不代表回岗成功，必须在视觉确认列表中找到目标房间。
bool InfrastScheduledShiftTask::reapply_room_queue(const TargetRoom& target)
{
    if (target.room_key.empty() || target.primary_queue <= 0) return false;
    std::vector<std::string> swapped;
    return execute_room_swaps("reapply", { target }, swapped) &&
        std::find(swapped.begin(), swapped.end(), target.room_key) != swapped.end();
}

// 逐房间确认结果；未找到、导航失败和点击未生效均保留可重试原因。
bool InfrastScheduledShiftTask::execute_room_swaps(
    const std::string& mode,
    const std::vector<TargetRoom>& targets,
    std::vector<std::string>& out_swapped)
{
    for (const auto& target : targets) m_deferred_rooms[target.room_key] = "queue_unverified";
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
            if (!tap_and_wait(NextRoomArrowBtn.x, NextRoomArrowBtn.y, 900)) break;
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
            matched_targets += swap_room_by_key(mode, targets, room_key, out_swapped) ? 1 : 0;
            if (matched_targets >= static_cast<int>(targets.size())) break;
        }
        if (total > 0 && cur >= total) break;
        if (!tap_and_wait(NextRoomArrowBtn.x, NextRoomArrowBtn.y, 700)) break;
    }
    return tap_and_wait(PopupDismissPoint.x, PopupDismissPoint.y, 600) &&
        tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
}
// 匹配与确认分开：导航计数只统计找到的房间，成功列表只收录已经视觉确认的目标。
bool InfrastScheduledShiftTask::swap_room_by_key(
    const std::string& mode, const std::vector<TargetRoom>& targets, const std::string& key,
    std::vector<std::string>& confirmed)
{
    for (const auto& target : targets) {
        if (target.room_key != key) continue;
        bool swapped = false;
        swap_current_room_if_matched(mode, target, swapped);
        if (swapped) {
            confirmed.push_back(key);
            m_deferred_rooms.erase(key);
        }
        return true;
    }
    return false;
}

}
