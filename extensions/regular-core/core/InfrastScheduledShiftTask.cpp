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

// 统计 UTF-8 中文字符数（首字节 >= 0xE4）。
int count_cjk_chars(const std::string& text)
{
    int count = 0;
    for (unsigned char ch : text) {
        if (ch >= 0xE4 && ch <= 0xEF) {
            ++count;
        }
    }
    return count;
}

// 归一化后相等，或较短方含 >=4 汉字且为较长方前缀时视为同一干员（避免 夜刀 误配 麒麟R夜刀）。
bool operator_names_match(const std::string& a, const std::string& b)
{
    const auto na = normalize_operator_name(a);
    const auto nb = normalize_operator_name(b);
    if (na.empty() || nb.empty()) return false;
    if (na == nb) return true;
    const auto& shorter = na.size() <= nb.size() ? na : nb;
    const auto& longer = na.size() <= nb.size() ? nb : na;
    return count_cjk_chars(shorter) >= 4 && longer.rfind(shorter, 0) == 0;
}

// 解析 Android 下发的已确认入宿且已到期的干员名单。
std::vector<std::string> parse_verified_ready_ops(const json::value& params)
{
    std::vector<std::string> result;
    if (const auto arr = params.find<json::array>("verified_ready_ops")) {
        for (const auto& item : *arr) {
            if (item.is_string() && !item.as_string().empty()) {
                result.emplace_back(item.as_string());
            }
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

// 全队均明确满心情或已确认入宿到期且当前不在休息时就绪；中枢未就绪则其他房间一并等待。
std::vector<InfrastScheduledShiftTask::TargetRoom> filter_ready_rescan_targets(
    const std::vector<InfrastScheduledShiftTask::TargetRoom>& targets,
    const std::map<std::string, int>& rest_seconds,
    const std::set<std::string>& full_operators,
    const std::vector<std::string>& verified_ready_ops,
    bool scanned)
{
    if (!scanned) return {};
    const auto is_resting = [&](const std::string& op) {
        return std::any_of(rest_seconds.begin(), rest_seconds.end(),
            [&](const auto& kv) { return operator_names_match(kv.first, op); });
    };
    const auto is_ready_op = [&](const std::string& op) {
        if (is_resting(op)) return false;
        const bool in_full = std::any_of(full_operators.begin(), full_operators.end(),
            [&](const auto& full_op) { return operator_names_match(full_op, op); });
        if (in_full) return true;
        return std::any_of(verified_ready_ops.begin(), verified_ready_ops.end(),
            [&](const auto& ready_op) { return operator_names_match(ready_op, op); });
    };
    const auto ready = [&](const auto& target) {
        return !target.primary_ops.empty() &&
            std::all_of(target.primary_ops.begin(), target.primary_ops.end(), is_ready_op);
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
    const auto verified_ready_ops = parse_verified_ready_ops(params);
    const auto eligible = mode == "shift_out" ? targets
        : filter_ready_rescan_targets(targets, rest_seconds, m_full_operators, verified_ready_ops, m_dorm_scan_ok);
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
    out_need_dorm_fill = m_dorm_scan_ok && stationed < capacity;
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
