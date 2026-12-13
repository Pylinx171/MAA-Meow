#pragma once

#include "InstHelper.h"
#include "Vision/OCRer.h"

#include <string>
#include <vector>

namespace asst
{
class AbstractTask;
}

namespace asst::pylinx
{
/**
 * 定期除草「更新数据 · 队伍识别」任务：
 * 1. 从基建主页进入「进驻总览」，打开「编辑队列」弹窗并按 >> 顺序遍历全部工作区房间；
 * 2. 逐队点开干员选择详情页，通过蓝边高亮检测与 OCR 提取每支预设队列的干员名单；
 * 3. 切至右上角「非工作区」，识别宿舍数量并推算宿舍总空位（dorm_count * 5）。
 */
class InfrastTeamScanTask final : private InstHelper
{
public:
    struct QueueInfo
    {
        int queue_index = 0;
        std::vector<std::string> operators;
    };

    struct RoomInfo
    {
        std::string room_key;
        std::string display_name;
        std::vector<QueueInfo> teams;
    };

    explicit InfrastTeamScanTask(AbstractTask& task);

    /** 执行队伍与宿舍识别，成功时将结构化结果写入 [out_details]。 */
    bool run(json::value& out_details);

private:
    bool enter_overview_and_edit_queue();
    bool scan_all_rooms(std::vector<RoomInfo>& rooms);
    bool scan_single_room(int& out_cur, int& out_total, RoomInfo& out_room);
    std::vector<std::string> scan_queue_operators(int queue_idx);
    bool scan_dormitories(int& out_count, std::vector<std::string>& out_names);

    std::vector<TextRect> read_ocr(const cv::Mat& image, const Rect& roi);
    static bool is_slot_selected(const cv::Mat& image, const Rect& border_roi);
    static bool parse_room_progress(const std::string& text, int& cur, int& total);
    static int parse_queue_count(const std::string& text);
    static std::string normalize_room_base(const std::string& raw);
    static std::string clean_text(std::string text);

    bool tap_and_wait(int x, int y, int delay_ms);
    bool swipe_and_wait(int x1, int y1, int x2, int y2, int delay_ms);
};
}
