#pragma once

#include "InstHelper.h"
#include "Vision/OCRer.h"

#include <array>
#include <map>
#include <optional>
#include <set>
#include <string_view>
#include <string>
#include <vector>

namespace asst
{
class AbstractTask;
}

namespace asst::pylinx
{
/**
 * 定期除草「基建定时换班」执行任务：
 * 1. shift_out：纯扫描核验宿舍容量，再进入编辑队列确认来源并切换至目标二队；
 *    退回基建主页延时 30 秒并监测右上铃铛点击「干员休整」；再进「非工作区」逐宿舍 OCR 剩余休息时间。
 * 2. shift_back/shift_back_rescan：仅全队明确满心情时换回，切后复核队列；未知保留待办。
 * 3. 返回宿舍空位状态，供调用方决定是否补满空闲干员。
 */
class InfrastScheduledShiftTask final : private InstHelper
{
public:
    struct TargetRoom
    {
        std::string room_key;
        std::string display_name;
        int primary_queue = 0;
        int secondary_queue = 0;
        int team_count = 2;
        // 按完整主队人数保守预留，不能凭静态交集低估本次离岗人数。
        int op_count = 5;
        bool swap_any_active = false;
        std::vector<std::string> primary_ops;
        // 当目标为二队时需保护的同房间高优先级主力队列索引，0 表示不保护。
        int protect_queue = 0;
    };

    struct FiammettaDormStatus
    {
        // 汇总各宿舍仍在恢复的干员，供候选队列避让。
        std::map<std::string, int> resting_operators;
        int fiammetta_rest_seconds = 0;
        int preferred_dorm_index = 0;
        int stationed = 0;
        int capacity = 0;
        int active_resting = 0;
        bool scanned = false;

        /** 只有已完整核验且不含待回岗主队、在休干员的宿舍才允许配对清空。 */
        bool has_available_slot() const
        {
            return scanned && capacity > 0 && preferred_dorm_index > 0;
        }
    };

    explicit InfrastScheduledShiftTask(AbstractTask& task);

    /** 执行定时换班，输出 [out_details] 并通过 [out_need_dorm_fill] 指示宿舍是否仍有空位。 */
    bool run(const json::value& params, json::value& out_details, bool& out_need_dorm_fill);
    /** 扫描非工作区宿舍：返回菲亚梅塔剩余休息秒数、空位状态及优先配对宿舍编号（1-based）。 */
    FiammettaDormStatus scan_dorm_status_for_fiammetta(
        int dorm_count, const std::vector<std::string>& protected_ops = {});
    /** 只核验总览物理人数，不读取休息名单，也不触发游戏休整。 */
    bool read_dorm_occupancy(int dorm_count, int& stationed, int& capacity);
    /** 重套目标设施的主力队列，将刚换满心情的目标干员立即送回上班。 */
    bool reapply_room_queue(const TargetRoom& target);
    /** 等待并点击基建主页铃铛「干员休整」。 */
    bool wait_bell_and_rest_operators(int wait_seconds);
    /** 收菜后独立处理轮换与休整；返回值仅表示本轮发生轮换，供上层决定宿舍补位。 */
    bool handle_harvest_queue_rotation_and_rest();
    /** 轻量扫描非工作区确认宿舍是否存在空位，供收菜等场景决定是否补位。 */
    bool has_empty_dorm_slot(int dorm_count = 4);

private:
    bool m_dorm_scan_ok = false;
    bool m_dorm_occupancy_ok = false;
    int m_dorm_empty_slots = 0;
    int m_available_slots = -1;
    std::set<std::string> m_full_operators;
    std::set<std::string> m_dorm_seen;
    std::set<std::string> m_ready_rooms;
    json::object m_deferred_rooms;
    bool scan_single_dorm(int index, std::map<std::string, int>& rest_seconds);
    void fill_shift_evidence(json::value& details) const;
    int queue_button_state(int queue);
    bool confirm_room_queue(int desired, int source, const std::string& title);
    bool is_button_gray(const cv::Mat& image, const Rect& roi) const;
    inline static const Rect OverviewEnterPoint { 120, 120, 1, 1 };
    inline static const Rect FirstEditQueueBtn { 508, 232, 1, 1 };
    inline static const Rect NextRoomArrowBtn { 1140, 340, 1, 1 };
    inline static const Rect DetailBackBtn { 46, 56, 1, 1 };
    inline static const Rect PopupDismissPoint { 80, 340, 1, 1 };
    inline static const Rect NonWorkAreaTabBtn { 1140, 62, 1, 1 };
    inline static const Rect BellPoint { 1220, 95, 1, 1 };
    inline static const Rect BellCheckRoi { 1170, 65, 100, 60 };
// 铃铛展开后的通知操作按钮位于屏幕底部栏
    inline static const Rect BellListRoi { 0, 640, 1100, 80 };
    inline static const Rect BlankDismissPoint { 120, 340, 1, 1 };

    inline static const Rect RoomTitleRoi { 245, 32, 340, 68 };
    inline static const Rect RoomProgressRoi { 910, 32, 180, 68 };
    inline static const Rect DormStationRoi { 50, 145, 310, 80 };

// 编辑队列右侧切换按钮（实测青蓝色 RGB=(10,105,130)）
    inline static const Rect Queue1BtnRoi { 1030, 385, 32, 60 };
    inline static const Rect Queue2BtnRoi { 1030, 535, 32, 60 };
    // 队列三上滑到底后比队列二下移20px，识别与点击均使用实际位置。
    inline static const Rect Queue3BtnRoi { 1030, 555, 32, 60 };
    inline static constexpr int QueueBtnX = 1046;
    inline static constexpr int Queue1BtnY = 415;
    inline static constexpr int Queue2BtnY = 565;
    inline static constexpr int Queue3BtnY = 585;

    inline static constexpr std::array<int, 4> DormTabY = { 155, 315, 475, 635 };
    // K60实测选中框顶边中心，宿舍间距为159px。
    inline static constexpr std::array<int, 4> DormTopBorderY = { 118, 277, 436, 595 };
    inline static constexpr std::array<std::string_view, 7> SupportedFacilities = {
    "控制中枢", "会客室", "制造站", "贸易站", "发电站", "办公室", "回收站",
};

    bool swap_room_by_key(const std::string& mode, const std::vector<TargetRoom>& targets,
                          const std::string& key, std::vector<std::string>& confirmed);
    bool rotate_current_queue(const TargetRoom& target, bool& out_swapped);
    // 二队保留独立调度，主队普通换回与重扫共用证据门控。
    bool run_secondary(const std::vector<TargetRoom>& targets, int wait_seconds, int dorm_count,
                       json::value& out_details, bool& out_need_dorm_fill);
    std::vector<std::string> swap_candidates(
        const json::value& params, int dorm_count, std::map<std::string, int>& rest_seconds,
        int& stationed, int& capacity);
    bool execute_room_swaps(
        const std::string& mode,
        const std::vector<TargetRoom>& targets,
        std::vector<std::string>& out_swapped);
    bool swap_current_room_if_matched(
        const std::string& mode,
        const TargetRoom& target,
        bool& out_swapped);
    bool click_bell_and_rest_once();
    /** 仅返回底栏内唯一且高置信度的完整动作文字，歧义时不点击。 */
    std::optional<Rect> find_harvest_action(const std::string& text);
    bool scan_non_work_area(
        bool scan_rest_times,
        int dorm_count,
        std::map<std::string, int>& out_rest_seconds,
        int& out_stationed,
        int& out_capacity,
        bool allow_rest = true);
    bool read_single_dorm_rest_times(std::map<std::string, int>& out_rest_seconds);

    bool is_button_blue(const cv::Mat& image, const Rect& roi) const;
    std::vector<TextRect> read_ocr(const cv::Mat& image, const Rect& roi);
    static int parse_hms_seconds(const std::string& text);
    static std::string normalize_room_base(const std::string& raw);
    static std::string clean_text(std::string text);
    static bool parse_room_progress(const std::string& text, int& cur, int& total);
    bool tap_and_wait(int x, int y, int delay_ms);
    bool swipe_and_wait(int x1, int y1, int x2, int y2, int delay_ms);
};
}
