// 基建队伍识别：保留本机实测的扫描与有效性判据。
#include "InfrastTeamScanTask.h"

#include "Controller/Controller.h"
#include "Task/AbstractTask.h"
#include "Utils/Logger.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <map>
#include <regex>

namespace asst::pylinx
{
namespace
{
// 1280x720 坐标系下的固定交互点与识别区域（源自 2026-12-08 K60 真机探针）
const Rect OverviewEnterPoint { 120, 120, 1, 1 };
const Rect FirstEditQueueBtn { 508, 232, 1, 1 };
const Rect NextRoomArrowBtn { 1140, 340, 1, 1 };
const Rect DetailBackBtn { 46, 56, 1, 1 };
const Rect PopupDismissPoint { 80, 340, 1, 1 };
const Rect NonWorkAreaTabBtn { 1140, 62, 1, 1 };

const Rect RoomTitleRoi { 245, 32, 340, 68 };
const Rect RoomProgressRoi { 910, 32, 180, 68 };
const Rect QueueHeaderRoi { 250, 290, 260, 50 };
const Rect DormListRoi { 420, 110, 90, 590 };
const Rect DormCountRoi { 100, 220, 200, 50 };

// 编辑队列详情页 5 个高亮槽位的蓝边顶条 ROI 与底部名字 ROI（左边界对齐卡片内缘，避免裁掉 6~7 字超长名首字）
struct DetailSlotRoi
{
    Rect border;
    Rect name;
};
const std::array<DetailSlotRoi, 5> DetailSlots = { {
    { { 410, 74, 136, 8 },  { 414, 316, 134, 36 } },
    { { 410, 631, 136, 8 }, { 414, 596, 134, 36 } },
    { { 556, 74, 136, 8 },  { 560, 316, 134, 36 } },
    { { 556, 631, 136, 8 }, { 560, 596, 134, 36 } },
    { { 702, 74, 136, 8 },  { 706, 316, 134, 36 } },
} };

constexpr std::array<std::string_view, 7> SupportedFacilities = {
    "控制中枢", "会客室", "制造站", "贸易站", "发电站", "办公室", "回收站",
};
}

InfrastTeamScanTask::InfrastTeamScanTask(AbstractTask& task)
    : InstHelper(task.inst())
{
}

bool InfrastTeamScanTask::run(json::value& out_details)
{
    LogInfo << "InfrastTeamScanTask| 开始基建队伍与宿舍识别";
    if (!enter_overview_and_edit_queue()) {
        LogError << "InfrastTeamScanTask| 进入进驻总览或编辑队列失败";
        return false;
    }

    std::vector<RoomInfo> rooms;
    if (!scan_all_rooms(rooms)) {
        LogError << "InfrastTeamScanTask| 扫描工作区房间队列失败";
        return false;
    }

    int dorm_count = 0;
    std::vector<std::string> dorm_names;
    if (!scan_dormitories(dorm_count, dorm_names)) {
        LogError << "InfrastTeamScanTask| 识别非工作区宿舍失败";
        return false;
    }

    json::array rooms_json;
    for (const auto& room : rooms) {
        json::array teams_json;
        for (const auto& team : room.teams) {
            json::array ops_json;
            for (const auto& op : team.operators) {
                ops_json.emplace_back(op);
            }
            teams_json.emplace_back(json::object {
                { "queue_index", team.queue_index },
                { "operators", std::move(ops_json) },
            });
        }
        rooms_json.emplace_back(json::object {
            { "room_key", room.room_key },
            { "display_name", room.display_name },
            { "teams", std::move(teams_json) },
        });
    }

    json::array dorm_names_json;
    for (const auto& dname : dorm_names) {
        dorm_names_json.emplace_back(dname);
    }

    out_details["dorm_count"] = dorm_count;
    out_details["dorm_capacity"] = dorm_count * 5;
    out_details["dorm_names"] = std::move(dorm_names_json);
    out_details["rooms"] = std::move(rooms_json);
    LogInfo << "InfrastTeamScanTask| 识别完成 rooms=" << rooms.size() << " dorm_count=" << dorm_count;
    return true;
}

bool InfrastTeamScanTask::enter_overview_and_edit_queue()
{
    if (!tap_and_wait(OverviewEnterPoint.x, OverviewEnterPoint.y, 1200)) {
        return false;
    }
    if (!tap_and_wait(FirstEditQueueBtn.x, FirstEditQueueBtn.y, 1000)) {
        return false;
    }
    const auto img = ctrler()->get_image();
    const auto header = read_ocr(img, QueueHeaderRoi);
    return !header.empty();
}

bool InfrastTeamScanTask::scan_all_rooms(std::vector<RoomInfo>& rooms)
{
    std::map<std::string, int> facility_seq;
    for (int step = 0; step < 16 && !need_exit(); ++step) {
        int cur = 0;
        int total = 0;
        RoomInfo room;
        if (!scan_single_room(cur, total, room)) {
            return false;
        }
        if (!room.display_name.empty()) {
            const int seq = ++facility_seq[room.display_name];
            room.room_key = room.display_name + "#" + std::to_string(seq);
            if (room.display_name != "控制中枢" && room.display_name != "会客室" &&
                room.display_name != "办公室" && room.display_name != "回收站") {
                room.display_name += " " + std::to_string(seq);
            }
            if (!room.teams.empty()) {
                rooms.push_back(std::move(room));
            }
        }
        if (total > 0 && cur >= total) {
            break;
        }
        if (!tap_and_wait(NextRoomArrowBtn.x, NextRoomArrowBtn.y, 700)) {
            return false;
        }
    }
    return !rooms.empty();
}

bool InfrastTeamScanTask::scan_single_room(int& out_cur, int& out_total, RoomInfo& out_room)
{
    const auto img = ctrler()->get_image();
    std::string title_text;
    for (const auto& w : read_ocr(img, RoomTitleRoi)) {
        title_text += w.text;
    }
    std::string prog_text;
    for (const auto& w : read_ocr(img, RoomProgressRoi)) {
        prog_text += w.text;
    }
    std::string queue_text;
    for (const auto& w : read_ocr(img, QueueHeaderRoi)) {
        queue_text += w.text;
    }

    parse_room_progress(prog_text, out_cur, out_total);
    const std::string base = normalize_room_base(title_text);
    const int q_count = parse_queue_count(queue_text);
    LogInfo << "InfrastTeamScanTask| 房间=" << title_text << " (" << out_cur << "/" << out_total
            << ") queues=" << q_count;
    if (base.empty() || q_count <= 0) {
        return true;
    }

    out_room.display_name = base;
    for (int q = 0; q < q_count && !need_exit(); ++q) {
        auto ops = scan_queue_operators(q);
        if (!ops.empty()) {
            out_room.teams.push_back(QueueInfo { q + 1, std::move(ops) });
        }
    }
    return true;
}

std::vector<std::string> InfrastTeamScanTask::scan_queue_operators(int queue_idx)
{
    // 队列 3 需在编辑队列弹窗内上滑露出后再点击第二行位置
    if (queue_idx >= 2) {
        if (!swipe_and_wait(640, 590, 640, 360, 600)) {
            return {};
        }
    }
    const int tap_y = (queue_idx == 0) ? 410 : 565;
    if (!tap_and_wait(510, tap_y, 900)) {
        return {};
    }

    const auto detail_img = ctrler()->get_image();
    std::vector<std::string> ops;
    for (const auto& slot : DetailSlots) {
        if (!is_slot_selected(detail_img, slot.border)) {
            break;
        }
        std::string name;
        for (const auto& w : read_ocr(detail_img, slot.name)) {
            name += w.text;
        }
        name = clean_text(std::move(name));
        if (!name.empty()) {
            ops.push_back(std::move(name));
        }
    }

    tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 700);
    std::string joined;
    for (size_t i = 0; i < ops.size(); ++i) {
        if (i > 0) joined += ",";
        joined += ops[i];
    }
    LogInfo << "InfrastTeamScanTask| 队列" << (queue_idx + 1) << " 干员(" << ops.size() << "): " << joined;
    return ops;
}

bool InfrastTeamScanTask::scan_dormitories(int& out_count, std::vector<std::string>& out_names)
{
    if (!tap_and_wait(PopupDismissPoint.x, PopupDismissPoint.y, 600)) {
        return false;
    }
    if (!tap_and_wait(NonWorkAreaTabBtn.x, NonWorkAreaTabBtn.y, 900)) {
        return false;
    }
    const auto img = ctrler()->get_image();
    for (const auto& w : read_ocr(img, DormListRoi)) {
        const std::string t = clean_text(w.text);
        if (t.find("宿舍") != std::string::npos &&
            std::find(out_names.begin(), out_names.end(), t) == out_names.end()) {
            out_names.push_back(t);
        }
    }

    int count_from_card = 0;
    std::string card_text;
    for (const auto& w : read_ocr(img, DormCountRoi)) {
        card_text += w.text;
    }
    static const std::regex re_num(R"((\d+))");
    std::smatch m;
    if (std::regex_search(card_text, m, re_num)) {
        count_from_card = std::stoi(m[1].str());
    }
    out_count = !out_names.empty() ? static_cast<int>(out_names.size()) : count_from_card;
    if (out_names.empty() && out_count > 0) {
        for (int i = 1; i <= out_count; ++i) {
            out_names.push_back("宿舍" + std::to_string(i));
        }
    }
    tap_and_wait(DetailBackBtn.x, DetailBackBtn.y, 600);
    return out_count > 0;
}

std::vector<TextRect> InfrastTeamScanTask::read_ocr(const cv::Mat& image, const Rect& roi)
{
    if (image.empty() || image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) {
        return {};
    }
    OCRer reader(image, roi, inst());
    reader.set_log_tracing(false);
    if (const auto res = reader.analyze()) {
        return *res;
    }
    return {};
}

bool InfrastTeamScanTask::is_slot_selected(const cv::Mat& image, const Rect& border_roi)
{
    if (image.empty() || border_roi.x + border_roi.width > image.cols ||
        border_roi.y + border_roi.height > image.rows) {
        return false;
    }
    int blue_count = 0;
    const int total = border_roi.width * border_roi.height;
    for (int r = border_roi.y; r < border_roi.y + border_roi.height; ++r) {
        for (int c = border_roi.x; c < border_roi.x + border_roi.width; ++c) {
            const auto& px = image.at<cv::Vec3b>(r, c);
            // 直接判定 BGR 青蓝色选中边框（B>180, G>120, R<80），避免色彩空间转换偏差
            if (px[0] > 180 && px[1] > 120 && px[2] < 80) {
                ++blue_count;
            }
        }
    }
    return total > 0 && static_cast<double>(blue_count) / total > 0.20;
}

bool InfrastTeamScanTask::parse_room_progress(const std::string& text, int& cur, int& total)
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

int InfrastTeamScanTask::parse_queue_count(const std::string& text)
{
    static const std::regex re_q(R"((\d+)\s*/\s*3)");
    std::smatch m;
    if (std::regex_search(text, m, re_q)) {
        return std::clamp(std::stoi(m[1].str()), 0, 3);
    }
    return 0;
}

std::string InfrastTeamScanTask::normalize_room_base(const std::string& raw)
{
    for (const auto fac : SupportedFacilities) {
        if (raw.find(fac) != std::string::npos) {
            return std::string(fac);
        }
    }
    return {};
}

std::string InfrastTeamScanTask::clean_text(std::string text)
{
    std::erase_if(text, [](unsigned char ch) { return std::isspace(ch) != 0; });
    return text;
}

bool InfrastTeamScanTask::tap_and_wait(int x, int y, int delay_ms)
{
    return !need_exit() && ctrler()->click(Rect { x, y, 1, 1 }) && sleep(delay_ms);
}

bool InfrastTeamScanTask::swipe_and_wait(int x1, int y1, int x2, int y2, int delay_ms)
{
    return !need_exit() && ctrler()->swipe(Rect { x1, y1, 1, 1 }, Rect { x2, y2, 1, 1 }, 400) &&
           sleep(delay_ms);
}
}
