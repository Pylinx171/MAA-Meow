#include "MallPackScanTask.h"

#include "Controller/Controller.h"
#include "Utils/Logger.hpp"

#include <algorithm>
#include <cctype>
#include <regex>

namespace asst::pylinx
{
namespace
{
// 1280x720 坐标系下的采购中心「组合包」区域（源自 2026-12-31 K60 真机实测截图）
const Rect TopTabsRoi { 300, 75, 360, 75 };
const Rect LeftSidebarRoi { 40, 150, 210, 340 };
const Rect CardTitleBandRoi { 240, 500, 1020, 115 };
const Rect MonthlyBadgeRoi { 890, 155, 360, 85 };
const Rect MonthlyBuyBtnRoi { 880, 420, 360, 220 };
const Rect SwipeStartRect { 1050, 420, 10, 10 };
const Rect SwipeEndRect { 380, 420, 10, 10 };
constexpr int MaxPackSwipes = 7;
}

MallPackScanTask::MallPackScanTask(const AsstCallback& callback, Assistant* inst, std::string_view task_chain)
    : AbstractTask(callback, inst, task_chain)
{
}

void MallPackScanTask::set_scan_options(bool scan_monthly_card, bool scan_id_info_pack) noexcept
{
    m_scan_monthly_card = scan_monthly_card;
    m_scan_id_info_pack = scan_id_info_pack;
}

bool MallPackScanTask::_run()
{
    if (!m_scan_monthly_card && !m_scan_id_info_pack) return true;
    LogInfo << "MallPackScanTask| 开始扫描组合包倒计时 monthly=" << m_scan_monthly_card
            << " id_pack=" << m_scan_id_info_pack;
    if (!enter_packs_tab()) {
        LogWarn << "MallPackScanTask| 未能进入采购中心组合包页签";
        return false;
    }

    bool id_pack_scanned = false;
    int id_pack_days = -1;
    bool id_pack_claimed = false;
    if (m_scan_id_info_pack) {
        id_pack_scanned = scan_id_info_pack(id_pack_days, id_pack_claimed);
    }

    bool monthly_scanned = false;
    int monthly_days = -1;
    if (m_scan_monthly_card) {
        monthly_scanned = scan_monthly_card(monthly_days);
    }

    json::object info {
        { "taskchain", m_task_chain },
        { "what", "MallPackCountdown" },
        { "details", json::object {
            { "monthly_card_scanned", monthly_scanned },
            { "monthly_card_days", monthly_days },
            { "id_info_pack_scanned", id_pack_scanned },
            { "id_info_pack_days", id_pack_days },
            { "id_info_pack_claimed", id_pack_claimed },
        } },
    };
    LogInfo << "MallPackScanTask| 上报结果 monthly=" << monthly_scanned << "(" << monthly_days
            << ") id_pack=" << id_pack_scanned << "(" << id_pack_days << ",claimed=" << id_pack_claimed << ")";
    callback(AsstMsg::SubTaskExtraInfo, std::move(info));
    return monthly_scanned || id_pack_scanned;
}

bool MallPackScanTask::enter_packs_tab()
{
    for (int attempt = 0; attempt < 4; ++attempt) {
        if (need_exit()) return false;
        const cv::Mat image = ctrler()->get_image();
        for (const auto& item : run_ocr(image, TopTabsRoi)) {
            if (contains_any(item.text, { "组合包" })) {
                if (!click_and_sleep(item.rect, 1000)) return false;
                const cv::Mat after = ctrler()->get_image();
                for (const auto& side : run_ocr(after, LeftSidebarRoi)) {
                    if (contains_any(side.text, { "全部礼包", "月卡", "寻访补给" })) return true;
                }
            }
        }
        if (!sleep(500)) return false;
    }
    return false;
}

bool MallPackScanTask::scan_id_info_pack(int& out_days, bool& out_claimed)
{
    for (int step = 0; step <= MaxPackSwipes; ++step) {
        if (need_exit()) return false;
        const cv::Mat image = ctrler()->get_image();
        if (try_read_id_pack_on_screen(image, out_days, out_claimed)) return true;
        if (step < MaxPackSwipes) {
            ctrler()->swipe(SwipeStartRect, SwipeEndRect, 450);
            if (!sleep(900)) return false;
        }
    }
    LogWarn << "MallPackScanTask| 滑动完毕未找到免费 ID信息更新礼包卡片";
    return false;
}

bool MallPackScanTask::try_read_id_pack_on_screen(const cv::Mat& image, int& out_days, bool& out_claimed)
{
    const auto titles = run_ocr(image, CardTitleBandRoi);
    for (const auto& title : titles) {
        if (!contains_any(title.text, { "信息更新礼包", "ID信息" })) continue;
        const int card_cx = title.rect.x + title.rect.width / 2;
        const int card_x = std::clamp(card_cx - 115, 220, 1040);
        const int card_w = std::min(230, 1275 - card_x);

        // 存在免费与付费两张同名卡片，跳过含 ¥/30 且非免费的付费卡。
        std::string price_text;
        for (const auto& p : run_ocr(image, Rect { card_x, 610, card_w, 75 })) price_text += p.text;
        const bool is_free = contains_any(price_text, { "免费" });
        const bool is_paid = !is_free && contains_any(price_text, { "30", "¥", "￥" });
        if (is_paid) continue;

        std::string badge_text;
        for (const auto& b : run_ocr(image, Rect { card_x, 155, card_w, 70 })) badge_text += b.text;
        std::string body_text;
        for (const auto& m : run_ocr(image, Rect { card_x, 280, card_w, 220 })) body_text += m.text;

        out_claimed = contains_any(body_text, { "售罄", "已领取", "STOCK", "已购买" });
        out_days = parse_remaining_days(badge_text);
        LogInfo << "MallPackScanTask| 命中ID礼包 badge=" << badge_text << " price=" << price_text
                << " claimed=" << out_claimed << " days=" << out_days;
        return out_days >= 0 || out_claimed;
    }
    return false;
}

bool MallPackScanTask::scan_monthly_card(int& out_days)
{
    bool clicked = false;
    for (int attempt = 0; attempt < 3 && !clicked; ++attempt) {
        if (need_exit()) return false;
        const cv::Mat image = ctrler()->get_image();
        for (const auto& item : run_ocr(image, LeftSidebarRoi)) {
            if (contains_any(item.text, { "月卡" })) {
                clicked = click_and_sleep(item.rect, 900);
                break;
            }
        }
        if (!clicked && !sleep(400)) return false;
    }
    if (!clicked) {
        LogWarn << "MallPackScanTask| 左侧栏未找到月卡入口";
        return false;
    }
    const cv::Mat page = ctrler()->get_image();
    const int days = read_monthly_badge_days(page);
    if (days >= 0) {
        out_days = days;
        return true;
    }
    // 确认已进入月卡详情页且无剩余天数徽标时，判定为未生效(-1)。
    for (const auto& btn : run_ocr(page, MonthlyBuyBtnRoi)) {
        if (contains_any(btn.text, { "购买月卡", "月卡", "30" })) {
            out_days = -1;
            return true;
        }
    }
    return false;
}

int MallPackScanTask::read_monthly_badge_days(const cv::Mat& image)
{
    std::string raw_text;
    for (const auto& item : run_ocr(image, MonthlyBadgeRoi)) raw_text += item.text;
    int days = parse_remaining_days(raw_text);
    if (days >= 0) return days;

    // 蓝色天数在酒红底色上对比度偏低，做通道增强后复检一次。
    const cv::Rect cv_roi(MonthlyBadgeRoi.x, MonthlyBadgeRoi.y, MonthlyBadgeRoi.width, MonthlyBadgeRoi.height);
    if (cv_roi.x + cv_roi.width > image.cols || cv_roi.y + cv_roi.height > image.rows) return -1;
    cv::Mat boosted = enhance_monthly_badge(image(cv_roi));
    OCRer ocr(boosted);
    ocr.set_roi(Rect { 0, 0, boosted.cols, boosted.rows });
    if (!ocr.analyze()) return -1;
    std::string boosted_text;
    for (const auto& item : ocr.get_result()) boosted_text += item.text;
    LogInfo << "MallPackScanTask| 月卡徽标增强复检 raw=" << raw_text << " boosted=" << boosted_text;
    return parse_remaining_days(boosted_text);
}

cv::Mat MallPackScanTask::enhance_monthly_badge(const cv::Mat& bgr_roi)
{
    cv::Mat out(bgr_roi.rows, bgr_roi.cols, CV_8UC3, cv::Scalar(20, 20, 20));
    for (int y = 0; y < bgr_roi.rows; ++y) {
        const auto* src = bgr_roi.ptr<cv::Vec3b>(y);
        auto* dst = out.ptr<cv::Vec3b>(y);
        for (int x = 0; x < bgr_roi.cols; ++x) {
            const int b = src[x][0];
            const int g = src[x][1];
            const int r = src[x][2];
            const bool is_white = r > 185 && g > 185 && b > 185;
            const bool is_blue = b > 135 && b - r > 35;
            if (is_white || is_blue) dst[x] = cv::Vec3b(255, 255, 255);
        }
    }
    return out;
}

std::vector<TextRect> MallPackScanTask::run_ocr(const cv::Mat& image, const Rect& roi)
{
    OCRer ocr(image);
    ocr.set_roi(roi);
    return ocr.analyze() ? ocr.get_result() : std::vector<TextRect> {};
}

int MallPackScanTask::parse_remaining_days(const std::string& text)
{
    if (text.empty()) return -1;
    static const std::regex days_re(R"((\d{1,4})\s*天)");
    std::smatch match;
    if (std::regex_search(text, match, days_re)) {
        return std::clamp(std::stoi(match[1].str()), 0, 3650);
    }
    if (contains_any(text, { "小时", "分钟", "不足1天", "不足一天" })) {
        return 1;
    }
    return -1;
}

bool MallPackScanTask::contains_any(const std::string& text, const std::vector<std::string_view>& needles)
{
    return std::ranges::any_of(needles, [&](std::string_view n) { return text.find(n) != std::string::npos; });
}

bool MallPackScanTask::click_and_sleep(const Rect& rect, int delay_ms)
{
    ctrler()->click(rect);
    return sleep(delay_ms);
}
}
