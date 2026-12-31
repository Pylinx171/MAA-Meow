#pragma once

#include "Task/AbstractTask.h"
#include "Vision/OCRer.h"

#include <string>
#include <vector>

namespace asst::pylinx
{
/**
 * 采购中心「组合包」倒计时只读扫描任务：
 * 1. 从采购中心顶部页签切入「组合包」；
 * 2. 若勾选 ID 信息更新礼包，在「查看全部礼包」横向滑动定位免费卡并读取剩余天数与售罄状态；
 * 3. 若勾选月卡，点击左侧「月卡」页签并读取右上角「当期月卡剩余X天」徽标；
 * 4. 通过 SubTaskExtraInfo(what="MallPackCountdown") 回传结果，绝不触发任何购买或领取操作。
 */
class MallPackScanTask final : public AbstractTask
{
public:
    MallPackScanTask(const AsstCallback& callback, Assistant* inst, std::string_view task_chain);
    ~MallPackScanTask() override = default;

    /** 设置本次需要扫描的目标项；均未勾选时任务保持禁用。 */
    void set_scan_options(bool scan_monthly_card, bool scan_id_info_pack) noexcept;

protected:
    bool _run() override;

private:
    bool enter_packs_tab();
    bool scan_id_info_pack(int& out_days, bool& out_claimed);
    bool scan_monthly_card(int& out_days);
    bool try_read_id_pack_on_screen(const cv::Mat& image, int& out_days, bool& out_claimed);
    int read_monthly_badge_days(const cv::Mat& image);

    std::vector<TextRect> run_ocr(const cv::Mat& image, const Rect& roi);
    static int parse_remaining_days(const std::string& text);
    static bool contains_any(const std::string& text, const std::vector<std::string_view>& needles);
    static cv::Mat enhance_monthly_badge(const cv::Mat& bgr_roi);
    bool click_and_sleep(const Rect& rect, int delay_ms);

    bool m_scan_monthly_card = false;
    bool m_scan_id_info_pack = false;
};
}
