#include "ClueReciprocityTask.h"
#include "ClueReciprocityPlayerStore.h"

#include <algorithm>
#include <array>
#include <ctime>
#include <fstream>
#include <iomanip>
#include <regex>
#include <sstream>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "Config/GeneralConfig.h"
#include "Config/TaskData.h"
#include "Config/TemplResource.h"
#include "Controller/Controller.h"
#include "Task/ProcessTask.h"
#include "Utils/Logger.hpp"
#include "Utils/DebugImageHelper.hpp"
#include "Utils/WorkingDir.hpp"
#include "Vision/Infrast/InfrastClueVacancyImageAnalyzer.h"
#include "Vision/Matcher.h"

namespace asst::clue_reciprocity
{
namespace
{
// ==================== 01 识别常量与文本归一化 ====================
// 集中定义既有 1280×720 搜索区域、翻页上限、文本与筛选开关判据。
// 契约：沿用原 ROI 和阈值；无效姓名、时间或不唯一的圆钮返回空，不新增猜测结果。
constexpr std::string_view LogTag = "PylinxClueReciprocity";
constexpr int PageLimit = 35;
const Rect RightDrawer { 850, 0, 430, 720 };
const Rect DrawerTabs { 850, 0, 430, 70 };
const Rect LibraryLabel { 1100, 460, 180, 155 };
const Rect PageArrows { 1020, 645, 260, 75 };
const cv::Rect FriendRows { 467, 72, 710, 573 };
const Rect FilterLabel { 380, 0, 340, 62 };
const Rect StockLabel { 240, 0, 200, 62 };
const Rect ClueTabStrip { 50, 55, 420, 62 };
const Rect FirstClueTab { 74, 68, 28, 38 };
constexpr int ClueTabSpacing = 51;
constexpr std::array WallSlots { "No1", "No2", "No3", "No4", "No5", "No6", "No7" };

std::string compact(std::string value)
{
    return ClueReciprocityPolicy::normalize_player_name(value);
}

std::string local_iso_date(
    std::chrono::sys_seconds ts = std::chrono::floor<std::chrono::seconds>(std::chrono::system_clock::now()))
{
    const auto raw_time = std::chrono::system_clock::to_time_t(ts);
    std::tm tm_buf {};
#ifdef _WIN32
    localtime_s(&tm_buf, &raw_time);
#else
    localtime_r(&raw_time, &tm_buf);
#endif
    std::ostringstream oss;
    oss << std::put_time(&tm_buf, "%Y-%m-%d");
    return oss.str();
}

std::string sanitize_id(std::string_view raw)
{
    std::string out;
    out.reserve(raw.size());
    for (unsigned char ch : raw) {
        if ((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch == '_' ||
            ch == '-') {
            out.push_back(static_cast<char>(ch));
        }
    }
    return out;
}

std::optional<std::chrono::seconds> time_left(const std::string& text)
{
    static const std::regex pattern(R"(^(?:剩余)?([0-9]{1,2})(天|小时|时|分钟|分)$)");
    std::smatch match;
    if (!std::regex_match(text, match, pattern)) {
        return std::nullopt;
    }
    const auto value = std::stoi(match[1].str());
    const auto unit = match[2].str();
    if (unit == "天") {
        return value <= 10 ? std::optional<std::chrono::seconds>(std::chrono::days(value)) : std::nullopt;
    }
    if (unit == "时" || unit == "小时") {
        return value <= 24 ? std::optional<std::chrono::seconds>(std::chrono::hours(value)) : std::nullopt;
    }
    return value <= 60 ? std::optional<std::chrono::seconds>(std::chrono::minutes(value)) : std::nullopt;
}

bool is_player_id(const std::string& value)
{
    const auto hash = value.rfind('#');
    return hash != std::string::npos && hash > 0 && value.size() > hash + 2 &&
           std::ranges::all_of(std::string_view(value).substr(hash + 1), [](char ch) {
               return ch >= '0' && ch <= '9';
           });
}

std::optional<std::string> extract_sender(const std::string& raw)
{
    std::string text = compact(raw);
    static const std::array<std::string_view, 4> prefixes { "来自", "来白", "来目", "来日" };
    for (auto prefix : prefixes) {
        if (const auto pos = text.find(prefix); pos != std::string::npos) {
            text = text.substr(pos + prefix.size());
            break;
        }
    }
    if (is_player_id(text)) {
        return text;
    }
    static const std::regex player_regex(R"(([^#\s:：]+#[0-9]{2,6}))");
    std::smatch match;
    if (std::regex_search(text, match, player_regex)) {
        return match[1].str();
    }
    return std::nullopt;
}

bool has_text(const std::vector<TextRect>& texts, std::string_view value)
{
    return std::ranges::any_of(texts, [&](const auto& word) { return word.text.find(value) != std::string::npos; });
}

std::optional<Rect> filter_knob(const cv::Mat& image, const Rect& label)
{
    // 关闭态圆钮有时会直接包含在 OCR 检测框内，回看末尾 32px 再找完整圆钮。
    const int left = std::max(label.x, label.x + label.width - 32);
    const int top = std::max(0, label.y - 10);
    const int width = std::min(100, image.cols - left);
    const int height = std::min(label.height + 20, image.rows - top);
    if (width < 12 || height < 12 || image.type() != CV_8UC3) {
        return std::nullopt;
    }
    cv::Mat white, components, stats, centroids;
    cv::inRange(image(cv::Rect { left, top, width, height }), cv::Scalar(210, 210, 210),
                cv::Scalar(255, 255, 255), white);
    const int count = cv::connectedComponentsWithStats(white, components, stats, centroids);
    std::optional<Rect> result;
    for (int i = 1; i < count; ++i) {
        const int w = stats.at<int>(i, cv::CC_STAT_WIDTH);
        const int h = stats.at<int>(i, cv::CC_STAT_HEIGHT);
        const int area = stats.at<int>(i, cv::CC_STAT_AREA);
        if (w >= 10 && w <= 28 && h >= 10 && h <= 28 && std::abs(w - h) <= 6 &&
            area * 100 >= w * h * 50) {
            if (result) {
                return std::nullopt;
            }
            result = Rect { left + stats.at<int>(i, cv::CC_STAT_LEFT), top + stats.at<int>(i, cv::CC_STAT_TOP), w, h };
        }
    }
    return result;
}

bool filter_is_on(const cv::Mat& image, const Rect& knob)
{
    const auto roi = cv::Rect(knob.x - 24, knob.y - 2, knob.width + 48, knob.height + 4) &
                     cv::Rect(0, 0, image.cols, image.rows);
    cv::Mat orange;
    cv::inRange(image(roi), cv::Scalar(0, 60, 155), cv::Scalar(110, 215, 255), orange);
    return cv::countNonZero(orange) >= knob.width * knob.height / 2;
}
}

// ==================== 02 重置代数与玩家账本定位 ====================
// 同步 App 下发的重置代数，优先按当前玩家保存账本，否则使用配置档回退键。
// 契约：清理失败可中止；缓存玩家提示属于原有回退路径，不能视为本轮重新识别成功。
ClueReciprocityTask::ClueReciprocityTask(AbstractTask& task) : InstHelper(task.inst()), m_task(task) {}

bool ClueReciprocityTask::sync_reset_epoch(const std::filesystem::path& dir, long long reset_epoch)
{
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    if (ec) {
        return false;
    }
    const auto epoch_file = dir / ".epoch";
    long long stored_epoch = 0;
    if (std::filesystem::exists(epoch_file, ec)) {
        std::ifstream in(epoch_file);
        in >> stored_epoch;
    }
    if (reset_epoch > stored_epoch) {
        Log.info(LogTag, "reset_epoch advanced", stored_epoch, "->", reset_epoch, "; clearing all clue-reciprocity ledgers");
        for (const auto& entry : std::filesystem::directory_iterator(dir, ec)) {
            if (entry.path().filename() == ".epoch") {
                continue;
            }
            std::error_code rm_ec;
            std::filesystem::remove_all(entry.path(), rm_ec);
        }
        std::ofstream out(epoch_file, std::ios::trunc);
        out << reset_epoch << "\n";
        if (!out) {
            return false;
        }
    }
    else if (!std::filesystem::exists(epoch_file, ec) && reset_epoch > 0) {
        std::ofstream out(epoch_file, std::ios::trunc);
        out << reset_epoch << "\n";
    }
    return true;
}

std::filesystem::path ClueReciprocityTask::resolve_ledger_path(
    const std::filesystem::path& dir,
    const std::string& fallback_key,
    const std::string& client,
    std::string& resolved_player_id)
{
    const auto safe_client = sanitize_id(client.empty() ? "Default" : client);
    const auto hint_file = dir / ("last_player_" + fallback_key + ".txt");

    std::string pid = sanitize_id(ClueReciprocityPlayerStore::get(inst()));
    if (!pid.empty()) {
        std::ofstream out(hint_file, std::ios::trunc);
        out << pid << "\n";
    }
    else {
        std::error_code ec;
        if (std::filesystem::exists(hint_file, ec)) {
            std::ifstream in(hint_file);
            std::string cached;
            if (in >> cached) {
                pid = sanitize_id(cached);
            }
        }
    }

    resolved_player_id = pid;
    if (!pid.empty()) {
        return dir / ("player_" + safe_client + "_" + pid + ".json");
    }
    return dir / (fallback_key + ".json");
}

// ==================== 03 主流程与首次初始化 ====================
// 按清墙、扫描登记、接收上墙、自有线索赠送的顺序编排，阶段标记支持下次续接。
// 契约：仅在对应阶段完成并落盘后推进标记；关键步骤失败或请求退出时保留原停止语义。
bool ClueReciprocityTask::run(
    const std::string& key,
    const std::string& client,
    long long reset_epoch,
    const std::function<bool()>& receive_own_clue,
    bool allow_unlock,
    const GiftSentCallback& on_gift_sent)
{
    m_on_gift_sent = on_gift_sent;
    Log.info(LogTag, "begin", "client", client, "epoch", reset_epoch, "allow_unlock", allow_unlock);
    if (key.empty() || key.size() > 240 || key.find_first_not_of("0123456789abcdef") != std::string::npos) {
        return false;
    }

    const auto dir = UserDir.get() / "clue-reciprocity";
    if (!sync_reset_epoch(dir, reset_epoch)) {
        Log.warn(LogTag, "failed to sync reset epoch");
        return false;
    }

    std::string player_id;
    const auto path = resolve_ledger_path(dir, key, client, player_id);
    Log.info(LogTag, "using ledger", path.filename().string(), "player_id", player_id.empty() ? "(fallback)" : player_id);

    auto ledger = load_ledger(path);
    if (!ledger) {
        Log.warn(LogTag, "cannot read clue ledger");
        return false;
    }
    if (!player_id.empty()) {
        ledger->player_id = player_id;
    }
    if (!prune_expired_if_needed(path, *ledger)) {
        return false;
    }

    // 规则 1 & 2：首次启用 → 清空线索墙 → 打开线索抽屉扫描接收库并入库登记
    if (!ledger->initialized) {
        if (!ledger->wall_cleared) {
            if (!clear_wall()) {
                Log.warn(LogTag, "wall verification incomplete; leaving other clue steps for next run");
                return false;
            }
            ledger->wall_cleared = true;
            if (!save_ledger(path, *ledger)) {
                return false;
            }
        }
        if (!open_received_library()) {
            Log.warn(LogTag, "failed to open received library");
            return false;
        }
        const auto own = [this]() -> std::optional<int> {
            static const std::regex count(R"(自有库([0-9]{1,2})/10)");
            for (const auto& word : read_merged_lines(ctrler()->get_image(), DrawerTabs)) {
                std::smatch match;
                if (std::regex_search(word.text, match, count) && std::stoi(match[1].str()) <= 10) {
                    return std::stoi(match[1].str());
                }
            }
            return std::nullopt;
        }();
        const auto cards = scan_cards(false);
        const bool drawer_closed = close_drawer();
        if (!cards || !drawer_closed) {
            Log.warn(LogTag, "initial inventory scan incomplete", "cards_ok", cards.has_value(), "drawer_closed", drawer_closed);
            return false;
        }
        ledger->initial_own_stock = own.value_or(0);
        register_gifts(*ledger, *cards, false);
        ledger->initialized = true;
        if (!save_ledger(path, *ledger)) {
            return false;
        }
        Log.info(LogTag, "initial inventory registered", "own", ledger->initial_own_stock,
                 "received_entries", ledger->gifts.size(), "player_id", ledger->player_id);
    }

    // 规则 3 & 6：接收新好友线索（登记并消账 1 条未回赠记录），然后只上墙好友线索
    if (!receive_new_gifts(path, *ledger) || !pin_received_gifts(allow_unlock) || need_exit()) {
        return false;
    }
    // 只有出现新产出提示才进入领取页，绕开会在空库存时误开的满库探测。
    if (match(ctrler()->get_image(), "InfrastClueSelfNew") && !receive_own_clue()) {
        Log.warn(LogTag, "could not return from self-clue panel");
        return false;
    }
    // 规则 4, 5, 6：赠送自有线索（优先回赠 + 满库兜底避开未回赠好友 + 记录已赠未回赠表）
    return !need_exit() && send_own_gifts(path, *ledger);
}

// ==================== 04 账本序列化与双向欠账 ====================
// 读取历史字段并用临时文件替换保存；新收到的回赠先抵扣已赠未回记录，否则登记待回赠。
// 契约：gifts 与 sent_pending 分别表示收与送，逐条抵扣；同批卡片按既有姓名和到期日规则去重。
std::optional<ClueReciprocityTask::Ledger> ClueReciprocityTask::load_ledger(const std::filesystem::path& path)
{
    std::error_code error;
    if (!std::filesystem::exists(path, error)) {
        return error ? std::nullopt : std::optional<Ledger>(Ledger {});
    }
    try {
        const auto document = json::open(path);
        if (!document || !document->contains("initialized") || !document->contains("gifts")) {
            return std::nullopt;
        }
        Ledger ledger;
        ledger.schema_version = document->get("schema_version", 1);
        ledger.player_id = document->get("player_id", std::string {});
        ledger.initialized = document->at("initialized").as_boolean();
        ledger.wall_cleared = document->get("wall_cleared", ledger.initialized);
        ledger.initial_own_stock = document->get("initial_own_stock", 0);
        for (const auto& entry : document->at("gifts").as_array()) {
            const auto expires = std::chrono::sys_seconds(std::chrono::seconds(entry.at("expires").as_long_long()));
            std::string received_date = entry.get("received_date", std::string {});
            if (received_date.empty() && expires.time_since_epoch().count() > 0) {
                // 兼容历史账本：缺失 received_date 时用线索到期日作为保守起始日，避免提前误删。
                received_date = local_iso_date(expires);
            }
            ledger.gifts.push_back({
                entry.at("sender").as_string(),
                expires,
                std::move(received_date),
            });
        }
        if (document->contains("sent_pending") && document->at("sent_pending").is_array()) {
            for (const auto& entry : document->at("sent_pending").as_array()) {
                ledger.sent_pending.push_back({
                    entry.at("recipient").as_string(),
                    entry.get("sent_date", std::string {}),
                });
            }
        }
        return ledger;
    }
    catch (const std::exception&) {
        return std::nullopt;
    }
}

bool ClueReciprocityTask::save_ledger(const std::filesystem::path& path, const Ledger& ledger)
{
    auto gifts = json::array();
    for (const auto& gift : ledger.gifts) {
        gifts.emplace_back(json::object {
            { "sender", gift.sender },
            { "expires", static_cast<long long>(gift.expires.time_since_epoch().count()) },
            { "received_date", gift.received_date },
        });
    }
    auto sent_pending = json::array();
    for (const auto& sent : ledger.sent_pending) {
        sent_pending.emplace_back(json::object {
            { "recipient", sent.recipient },
            { "sent_date", sent.sent_date },
        });
    }
    std::error_code error;
    std::filesystem::create_directories(path.parent_path(), error);
    if (error) {
        return false;
    }
    const auto temporary = path.string() + ".tmp";
    std::ofstream file(temporary, std::ios::binary | std::ios::trunc);
    file << json::value(json::object {
        { "schema_version", 2 },
        { "player_id", ledger.player_id },
        { "initialized", ledger.initialized },
        { "wall_cleared", ledger.wall_cleared },
        { "initial_own_stock", ledger.initial_own_stock },
        { "gifts", std::move(gifts) },
        { "sent_pending", std::move(sent_pending) },
    }).dumps();
    file.close();
    if (!file) {
        return false;
    }
    std::filesystem::rename(temporary, path, error);
    return !error;
}

bool ClueReciprocityTask::prune_expired_if_needed(const std::filesystem::path& path, Ledger& ledger)
{
    const auto pruned = ClueReciprocityPolicy::prune_expired_records(
        ledger.gifts, ledger.sent_pending, local_iso_date());
    if (pruned.removed_gifts == 0 && pruned.removed_sent == 0) {
        return true;
    }
    Log.info(LogTag, "pruned expired clue records (>=180d)",
             "removed_gifts", pruned.removed_gifts, "removed_sent", pruned.removed_sent);
    if (!save_ledger(path, ledger)) {
        Log.warn(LogTag, "failed to save ledger after pruning expired records");
        return false;
    }
    return true;
}

// 按实际收到的每一张好友线索逐条结算：对方在 sent_pending 中有欠账则先销账 1 条，
// 剩余多出的每一条都记入待回赠队列 gifts（同好友同日送多条按实际条数分别记账）。
size_t ClueReciprocityTask::register_gifts(Ledger& ledger, const std::vector<Card>& cards, bool consume_pending_on_new)
{
    size_t added = 0;
    for (const auto& card : cards) {
        if (ClueReciprocityPolicy::settle_one_received_gift(
                ledger.gifts, ledger.sent_pending, card.gift, consume_pending_on_new)) {
            Log.info(LogTag, "reciprocation detected; consumed 1 sent_pending record for", card.gift.sender,
                     "remaining", ClueReciprocityPolicy::unreciprocated_count(card.gift.sender, ledger.sent_pending));
            continue;
        }
        ++added;
    }
    return added;
}

// ==================== 05 OCR、模板与基础页面定位 ====================
// 统一图像尺寸检查、文字框合并、模板匹配、翻页箭头及接收标签定位。
// 契约：返回值表示本次识别结果；空结果不能作为点击成功或页面切换完成的证据。
std::vector<TextRect> ClueReciprocityTask::read(const cv::Mat& image, const Rect& roi, bool without_det)
{
    if (image.empty() || image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) {
        return {};
    }
    OCRer reader(image, roi, inst());
    reader.set_without_det(without_det);
    reader.set_log_tracing(false);
    std::vector<TextRect> words;
    if (const auto result = reader.analyze()) {
        for (auto word : *result) {
            word.text = compact(std::move(word.text));
            if (!word.text.empty()) {
                words.push_back(std::move(word));
            }
        }
    }
    return words;
}

std::vector<TextRect> ClueReciprocityTask::read_merged_lines(const cv::Mat& image, const Rect& roi)
{
    auto words = read(image, roi, false);
    if (words.size() <= 1) {
        return words;
    }
    std::ranges::sort(words, [](const TextRect& a, const TextRect& b) {
        const int ay = a.rect.y + a.rect.height / 2;
        const int by = b.rect.y + b.rect.height / 2;
        if (std::abs(ay - by) > 16) {
            return ay < by;
        }
        return a.rect.x < b.rect.x;
    });

    std::vector<TextRect> merged;
    for (const auto& word : words) {
        if (!merged.empty()) {
            auto& prev = merged.back();
            const int prev_cy = prev.rect.y + prev.rect.height / 2;
            const int cur_cy = word.rect.y + word.rect.height / 2;
            const int gap = word.rect.x - (prev.rect.x + prev.rect.width);
            if (std::abs(prev_cy - cur_cy) <= 18 && gap >= -12 && gap <= 22) {
                const int left = std::min(prev.rect.x, word.rect.x);
                const int top = std::min(prev.rect.y, word.rect.y);
                const int right = std::max(prev.rect.x + prev.rect.width, word.rect.x + word.rect.width);
                const int bottom = std::max(prev.rect.y + prev.rect.height, word.rect.y + word.rect.height);
                prev.text += word.text;
                prev.rect = Rect { left, top, right - left, bottom - top };
                prev.score = std::max(prev.score, word.score);
                continue;
            }
        }
        merged.push_back(word);
    }
    return merged;
}

std::optional<Rect> ClueReciprocityTask::find_word(const cv::Mat& image, const Rect& roi, std::string_view text)
{
    const auto words = read_merged_lines(image, roi);
    std::optional<Rect> result;
    for (const auto& word : words) {
        if (word.text == text && word.score >= 0.50) {
            if (result) {
                return std::nullopt;
            }
            result = word.rect;
        }
    }
    return result;
}

std::optional<Rect> ClueReciprocityTask::find_word_contains(
    const cv::Mat& image,
    const Rect& roi,
    std::string_view needle,
    std::string_view exclude)
{
    const auto words = read_merged_lines(image, roi);
    for (const auto& word : words) {
        if (word.score >= 0.45 && word.text.find(needle) != std::string::npos &&
            (exclude.empty() || word.text.find(exclude) == std::string::npos)) {
            return word.rect;
        }
    }
    return std::nullopt;
}

std::optional<Rect> ClueReciprocityTask::match(const cv::Mat& image, const std::string& task_name, double* score)
{
    if (score) *score = -1;
    if (image.empty()) {
        return std::nullopt;
    }
    Matcher matcher(image);
    matcher.set_log_tracing(false);
    matcher.set_task_info(task_name);
    const auto hit = matcher.analyze();
    if (score) {
        auto measured = hit;
        if (!measured) {
            // 降阈值只用于测分，点击判定始终使用原阈值的hit。
            matcher.set_threshold(0.0);
            measured = matcher.analyze();
        }
        *score = measured ? measured->score : -1;
    }
    return hit ? std::optional<Rect>(hit->rect) : std::nullopt;
}

std::optional<Rect> ClueReciprocityTask::find_page_arrow(const cv::Mat& image, bool forward)
{
    if (image.empty() || !match(image, "CloseSendClue")) {
        return std::nullopt;
    }
    const auto& next = TemplResource::get_instance().get_templ("ClueGiveToNextPage.png");
    if (next.empty()) {
        return std::nullopt;
    }
    cv::Mat arrow;
    if (forward) {
        arrow = next;
    }
    else {
        cv::flip(next, arrow, 1);
    }
    Matcher matcher(image, PageArrows);
    matcher.set_log_tracing(false);
    matcher.set_templ(arrow);
    matcher.set_method(MatchMethod::Ccoeff);
    matcher.set_threshold(0.75);
    const auto result = matcher.analyze();
    if (!result) {
        return std::nullopt;
    }
    const auto& box = result->rect;
    if (box.width < 16 || box.height < 16) {
        return std::nullopt;
    }
    const auto top_of_circle = cv::Rect { box.x + box.width * 3 / 8, box.y + box.height / 8, box.width / 4,
                                         box.height / 8 } &
                               cv::Rect(0, 0, image.cols, image.rows);
    if (top_of_circle.empty()) {
        return std::nullopt;
    }
    const auto light = cv::mean(image(top_of_circle));
    return light[0] >= 160 && light[1] >= 160 && light[2] >= 160
               ? std::optional<Rect>(box)
               : std::nullopt;
}

bool ClueReciprocityTask::received_tab_active(const cv::Mat& image, const Rect& label)
{
    // K60 实测：选中页签为白底黑字（白像素占比 ~80%），未选中为深灰底浅字（白像素占比 ~13%），
    // 直接统计文字外扩框内白像素比例，彻底免疫顶部 y 偏移与高度抖动。
    const auto bounds = cv::Rect(0, 0, image.cols, image.rows);
    const auto area = cv::Rect(
                          label.x - 4,
                          std::max(0, label.y - 4),
                          label.width + 8,
                          label.height + 8) &
                      bounds;
    if (area.empty() || image.type() != CV_8UC3) {
        return false;
    }
    cv::Mat white;
    cv::inRange(image(area), cv::Scalar(195, 195, 195), cv::Scalar(255, 255, 255), white);
    const double ratio = static_cast<double>(cv::countNonZero(white)) / static_cast<double>(area.area());
    Log.trace(LogTag, "received_tab white_ratio", ratio, "rect", label.x, label.y, label.width, label.height);
    return ratio >= 0.45;
}

bool ClueReciprocityTask::select_received_tab()
{
    auto find_tab = [&](const cv::Mat& img) -> std::optional<Rect> {
        for (const auto& word : read(img, DrawerTabs, false)) {
            if (word.score >= 0.45 && word.text.find("接收库") != std::string::npos) {
                return word.rect;
            }
        }
        return std::nullopt;
    };
    const auto before = ctrler()->get_image();
    const auto label = find_tab(before);
    if (!label) {
        return false;
    }
    if (received_tab_active(before, *label)) {
        return true;
    }
    if (!click(*label)) {
        return false;
    }
    const auto after = ctrler()->get_image();
    const auto updated = find_tab(after);
    return updated && received_tab_active(after, *updated);
}

bool ClueReciprocityTask::click(const Rect& rect)
{
    return !need_exit() && ctrler()->click(rect) && sleep(650);
}

namespace
{
Rect inset_center(const Rect& rect)
{
    const int dx = rect.width / 4;
    const int dy = rect.height / 4;
    return Rect {
        rect.x + dx,
        rect.y + dy,
        std::max(8, rect.width - dx * 2),
        std::max(8, rect.height - dy * 2),
    };
}
}

// ==================== 06 清墙与抽屉导航 ====================
// 逐槽移除墙上线索并复核空位，打开接收库与关闭抽屉后检查目标页面。
// 契约：保留原有点击回退与重试次数；首次清墙仅在七槽全部验证为空后才算完成。
bool ClueReciprocityTask::clear_wall()
{
    for (int pass = 0; pass < 3 && !need_exit(); ++pass) {
        bool remaining = false;
        for (int number = 1; number <= 7 && !need_exit(); ++number) {
            const auto slot = std::to_string(number);
            const auto board = ctrler()->get_image();
            if (!match(board, "ReceptionFlag")) {
                return false;
            }
            InfrastClueVacancyImageAnalyzer occupied(board);
            occupied.set_to_be_analyzed({ slot });
            if (!occupied.analyze()) {
                continue;
            }
            if (!click(inset_center(occupied.get_vacancy().at(slot)))) {
                return false;
            }
            auto image = ctrler()->get_image();
            auto remove_target = match(image, "InfrastClueVacancyPin");
            if (!remove_target) {
                remove_target = find_word_contains(image, RightDrawer, "取下该线索");
            }
            for (int scroll = 0; !remove_target && scroll < 4 &&
                 has_text(read_merged_lines(image, DrawerTabs), "接收"); ++scroll) {
                if (!ctrler()->swipe(Point { 1080, 602 }, Point { 1080, 240 }, 480) || !sleep(600)) {
                    return false;
                }
                image = ctrler()->get_image();
                remove_target = match(image, "InfrastClueVacancyPin");
                if (!remove_target) {
                    remove_target = find_word_contains(image, RightDrawer, "取下该线索");
                }
            }
            if (remove_target && !click(*remove_target)) {
                return false;
            }
            if (!close_drawer()) {
                return false;
            }
            InfrastClueVacancyImageAnalyzer empty(ctrler()->get_image());
            empty.set_to_be_analyzed({ "No" + slot });
            const bool cleared = empty.analyze();
            remaining |= !cleared;
            Log.info(LogTag, "clear slot", number, "verified", cleared);
        }
        if (!remaining && !need_exit()) {
            InfrastClueVacancyImageAnalyzer empty(ctrler()->get_image());
            empty.set_to_be_analyzed({ "No1", "No2", "No3", "No4", "No5", "No6", "No7" });
            empty.analyze();
            if (empty.get_vacancy().size() == WallSlots.size()) {
                return true;
            }
        }
    }
    return false;
}

bool ClueReciprocityTask::close_drawer()
{
    for (int attempt = 0; attempt < 3 && !need_exit(); ++attempt) {
        const auto image_before = ctrler()->get_image();
        const auto labels_before = read_merged_lines(image_before, DrawerTabs);
        if (!has_text(labels_before, "接收") && !has_text(labels_before, "自有") &&
            match(image_before, "ReceptionFlag").has_value()) {
            return true;
        }
        const auto icon = match(image_before, "InfrastReceptionIcon");
        const Rect target = icon.value_or(Rect { 380, 20, 120, 40 });
        if (!click(target)) {
            return false;
        }
    }
    const auto image = ctrler()->get_image();
    const auto labels = read_merged_lines(image, DrawerTabs);
    return !has_text(labels, "接收") && !has_text(labels, "自有") && match(image, "ReceptionFlag").has_value();
}

bool ClueReciprocityTask::open_received_library()
{
    for (int attempt = 0; attempt < 3 && !need_exit(); ++attempt) {
        const auto image = ctrler()->get_image();
        if (has_text(read_merged_lines(image, DrawerTabs), "接收")) {
            return select_received_tab();
        }
        if (!match(image, "ReceptionFlag")) {
            sleep(400);
            continue;
        }
        auto button = find_word(image, LibraryLabel, "线索");
        if (!button) {
            button = find_word_contains(image, LibraryLabel, "线索", "快捷");
        }
        if (!button) {
            sleep(400);
            continue;
        }
        // K60 实测：「线索」文字底部 (y~588) 易落到按钮下方缝隙，点击文字正上方文件夹图标中心 (y-42..y-6) 命中率 100%
        const Rect folder_hitbox {
            button->x,
            std::max(490, button->y - 42),
            std::max(button->width, 44),
            36,
        };
        if (!click(folder_hitbox)) {
            return false;
        }
        if (select_received_tab()) {
            return true;
        }
    }
    return false;
}

// ==================== 07 好友线索扫描、接收与上墙 ====================
// 解析卡片、滚动扫描并登记接收结果；仅从接收库上墙，必要时解锁交流并重挂好友线索。
// 契约：区分空列表与识别失败，保持原有不确定分支；allow_unlock 防止解锁后递归再次解锁。
std::optional<std::vector<ClueReciprocityTask::Card>> ClueReciprocityTask::read_cards(
    const cv::Mat& image,
    bool pending)
{
    const auto header_words = read(image, DrawerTabs, false);
    const auto label = std::ranges::find_if(header_words, [&](const auto& word) {
        return pending ? (word.text.find("接收线索") != std::string::npos)
                       : (word.text.find("接收库") != std::string::npos);
    });
    if (label == header_words.end() || (!pending && !received_tab_active(image, label->rect))) {
        return std::nullopt;
    }
    const auto words = read_merged_lines(image, { RightDrawer.x, DrawerTabs.height, RightDrawer.width, RightDrawer.height - DrawerTabs.height });
    if (has_text(words, "暂无") || has_text(words, "没有线索")) {
        return std::vector<Card> {};
    }
    const auto now = std::chrono::floor<std::chrono::seconds>(std::chrono::system_clock::now());
    const auto received_today = local_iso_date();
    std::vector<Card> cards;
    for (const auto& expiry : words) {
        const auto remaining = time_left(expiry.text);
        if (!remaining || expiry.rect.y < 110) {
            continue;
        }
        const int top = std::max(80, expiry.rect.y - 160);
        std::optional<std::string> sender_id;
        for (const auto& word : words) {
            if (word.rect.y < top || word.rect.y >= expiry.rect.y + 12 || word.score < 0.45) {
                continue;
            }
            if (auto parsed = extract_sender(word.text)) {
                sender_id = std::move(*parsed);
                break;
            }
        }
        if (!sender_id) {
            if (expiry.rect.y < 230 || expiry.rect.y > 660) {
                continue; // 滚动后顶部/底部可能只有半张卡片
            }
            Log.warn(LogTag, "skipped card with unreadable sender near y=", expiry.rect.y);
            continue;
        }
        const bool pinned = std::ranges::any_of(words, [&](const auto& word) {
            return word.rect.y >= top && word.rect.y <= expiry.rect.y &&
                   (word.text.find("已置入") != std::string::npos ||
                    word.text.find("取下该线索") != std::string::npos);
        });
        const Rect card { expiry.rect.x, std::max(top + 12, expiry.rect.y - 79), std::max(expiry.rect.width, 60), 28 };
        cards.push_back({ Gift { *sender_id, now + *remaining, received_today }, card, pinned });
    }
    return cards;
}

std::optional<std::vector<ClueReciprocityTask::Card>> ClueReciprocityTask::scan_cards(bool pending)
{
    std::vector<Card> all;
    std::vector<std::pair<Gift, int>> prev_page;
    cv::Mat previous;
    const cv::Rect stable_region { 863, 100, 399, 509 };
    for (int page = 0; page < PageLimit && !need_exit(); ++page) {
        const auto image = ctrler()->get_image();
        if (image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) {
            return std::nullopt;
        }
        const auto region = image(stable_region);
        if (!previous.empty() && cv::norm(region, previous, cv::NORM_L1) / (region.total() * region.channels()) < 1.5) {
            return all;
        }
        auto cards = read_cards(image, pending);
        if (!cards) {
            return std::nullopt;
        }
        std::vector<std::pair<Gift, int>> curr_page;
        curr_page.reserve(cards->size());
        for (const auto& card : *cards) {
            curr_page.emplace_back(card.gift, card.rect.y);
        }
        // 仅剔除翻页滚动重叠拍到的同一张物理卡片，同页或跨页的同好友同日多张线索全部保留。
        const size_t overlap = ClueReciprocityPolicy::scrolled_page_overlap(prev_page, curr_page);
        all.insert(all.end(), cards->begin() + static_cast<std::ptrdiff_t>(overlap), cards->end());
        prev_page = std::move(curr_page);
        if (cards->empty() && page == 0) {
            return all;
        }
        previous = region.clone();
        if (!ctrler()->swipe(Point { 1080, 604 }, Point { 1080, 239 }, 520) || !sleep(700)) {
            return std::nullopt;
        }
    }
    return all;
}

// 首次点击之外最多重试两次；每次重试都重新确认会客室及可见入口，未知页面不盲点。
std::optional<bool> ClueReciprocityTask::open_pending_gift_drawer()
{
    auto image = ctrler()->get_image();
    double score = -1;
    auto notification = match(image, "InfrastClueFriendNew", &score);
    if (!notification) {
        Log.info(LogTag, "no pending friend clues", "entry_score", score);
        return false;
    }
    int attempts = 0;
    for (int attempt = 0; attempt <= 2 && !need_exit(); ++attempt) {
        ++attempts;
        Log.info(LogTag, "pending drawer attempt", attempts, "entry_score", score, "entry_rect", *notification);
        if (!click(notification->move(Task.get("InfrastClueFriendNew")->rect_move))) break;
        // 实测入口需要拉取服务器列表，沿用有界等待，不重复点击领取按钮。
        for (int wait = 0; wait < 6 && !need_exit(); ++wait) {
            image = ctrler()->get_image();
            if (has_text(read(image, DrawerTabs, false), "接收线索") || match(image, "GetFriendClue") ||
                find_word_contains(image, { 850, 600, 430, 120 }, "全部收取")) return true;
            if (!sleep(500)) break;
        }
        image = ctrler()->get_image();
        if (attempt == 2 || need_exit() || !match(image, "ReceptionFlag") || !match(image, "SendClues")) break;
        notification = match(image, "InfrastClueFriendNew", &score);
        if (!notification) break;
    }
    const bool saved = utils::save_debug_image(ctrler()->get_image(), utils::path("debug/clue-reciprocity"),
        true, "pending friend clues incomplete", "pending-open-failed");
    Log.warn(LogTag, "pending friend clues incomplete", "attempts", attempts, "entry_score", score,
        "debug_frame_saved", saved, "; ledger unchanged; stopping clue steps");
    close_drawer();
    return std::nullopt;
}

bool ClueReciprocityTask::receive_new_gifts(const std::filesystem::path& path, Ledger& ledger)
{
    const auto drawer = open_pending_gift_drawer();
    if (!drawer) return false;
    if (!*drawer) return true;
    const auto cards = scan_cards(true);
    const auto after_scan = ctrler()->get_image();
    auto receive = match(after_scan, "GetFriendClue");
    if (!receive) {
        receive = find_word_contains(after_scan, { 850, 600, 430, 120 }, "全部收取");
    }
    if (!cards || !receive) {
        Log.warn(LogTag, "cannot verify pending clue senders", "cards_ok", cards.has_value(), "receive_ok", receive.has_value());
        close_drawer();
        return false;
    }
    const size_t added = register_gifts(ledger, *cards, true);
    Log.info(LogTag, "pending friend clues scanned", "count", cards->size(), "newly_registered", added);
    return save_ledger(path, ledger) && click(*receive) && sleep(1200) &&
           match(ctrler()->get_image(), "ReceptionFlag").has_value();
}

// 在已打开的接收库抽屉中查找第一张未置入的好友线索卡片，首屏未命中时向下滚动继续查找。
bool ClueReciprocityTask::find_unpinned_received_card(std::optional<Card>& out_card)
{
    out_card.reset();
    cv::Mat previous;
    const cv::Rect stable_region { 863, 100, 399, 509 };
    for (int page = 0; page < 6 && !need_exit(); ++page) {
        const auto image = ctrler()->get_image();
        if (image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) {
            return false;
        }
        const auto region = image(stable_region);
        if (!previous.empty() && cv::norm(region, previous, cv::NORM_L1) / (region.total() * region.channels()) < 1.5) {
            return true;
        }
        const auto cards = read_cards(image, false);
        if (!cards) {
            return false;
        }
        const auto card = std::ranges::find(cards.value(), false, &Card::pinned);
        if (card != cards->end()) {
            out_card = *card;
            return true;
        }
        if (cards->empty() && page == 0) {
            return true;
        }
        previous = region.clone();
        if (!ctrler()->swipe(Point { 1080, 604 }, Point { 1080, 239 }, 520) || !sleep(700)) {
            return false;
        }
    }
    return true;
}

bool ClueReciprocityTask::pin_received_gifts(bool allow_unlock)
{
    for (auto slot : WallSlots) {
        const auto image = ctrler()->get_image();
        InfrastClueVacancyImageAnalyzer vacancy(image);
        vacancy.set_to_be_analyzed({ slot });
        if (!vacancy.analyze()) {
            continue;
        }
        const Rect slot_rect = inset_center(vacancy.get_vacancy().cbegin()->second);
        bool opened = false;
        for (int attempt = 0; attempt < 2 && !opened && !need_exit(); ++attempt) {
            if (!click(slot_rect)) {
                return false;
            }
            opened = select_received_tab();
        }
        if (!opened) {
            close_drawer();
            return false;
        }
        std::optional<Card> card;
        if (!find_unpinned_received_card(card)) {
            close_drawer();
            return false;
        }
        if (card) {
            Log.info(LogTag, "pinning friend clue on", slot, "from", card->gift.sender);
            if (!click(card->rect)) {
                close_drawer();
                return false;
            }
        }
        if (!close_drawer()) {
            return false;
        }
    }
    if (need_exit()) {
        return false;
    }
    return !allow_unlock || try_unlock_clue_exchange();
}

// 满 7 条线索时自动点击解锁线索交流，确认回到线索板后再将好友线索挂上新一轮空置墙。
bool ClueReciprocityTask::try_unlock_clue_exchange()
{
    const auto board = ctrler()->get_image();
    InfrastClueVacancyImageAnalyzer vacancy(board);
    vacancy.set_to_be_analyzed({ "No1", "No2", "No3", "No4", "No5", "No6", "No7" });
    vacancy.analyze();
    if (!vacancy.get_vacancy().empty()) {
        return true;
    }
    sleep(1000);
    ProcessTask unlock_task(m_task, { "UnlockClues" });
    unlock_task.set_retry_times(2);
    if (!unlock_task.run() || need_exit()) {
        return !need_exit();
    }
    bool returned_to_board = false;
    for (int wait = 0; wait < 8 && !need_exit(); ++wait) {
        if (match(ctrler()->get_image(), "ReceptionFlag")) {
            returned_to_board = true;
            break;
        }
        sleep(500);
    }
    if (!returned_to_board) {
        Log.warn(LogTag, "clue exchange unlocked but ReceptionFlag not ready in time");
        return false;
    }
    Log.info(LogTag, "clue exchange unlocked; pinning received gifts onto fresh wall");
    return pin_received_gifts(false);
}

// ==================== 08 自有库存与缺少筛选确认 ====================
// 读回自有线索数量并维持缺少筛选，保留原始文字框定位开关。
// 契约：库存未知不是零库存；筛选无法确认时沿用失败返回，不能直接放行赠送。
std::optional<int> ClueReciprocityTask::own_stock(const cv::Mat& image)
{
    static const std::regex pattern(R"((?:自有库)?([0-9]{1,2})/10)");
    for (const auto& word : read_merged_lines(image, StockLabel)) {
        std::smatch match;
        if (word.score >= 0.50 && std::regex_search(word.text, match, pattern)) {
            const int stock = std::stoi(match[1].str());
            if (stock <= 10) {
                return stock;
            }
        }
    }
    // 兜底：无检测整块识别
    for (const auto& word : read(image, { 280, 1, 118, 53 }, true)) {
        std::smatch match;
        if (word.score >= 0.55 && std::regex_search(word.text, match, pattern)) {
            const int stock = std::stoi(match[1].str());
            if (stock <= 10) {
                return stock;
            }
        }
    }
    return std::nullopt;
}

std::optional<int> ClueReciprocityTask::wait_for_own_stock()
{
    const auto delay = std::max(Config.get_options().task_delay, 500);
    bool panel_seen = false;
    for (int attempt = 0; attempt <= 16 && !need_exit(); ++attempt) {
        if (attempt > 0 && !sleep(delay)) {
            break;
        }
        const auto image = ctrler()->get_image();
        if (match(image, "CloseSendClue")) {
            panel_seen = true;
            if (const auto stock = own_stock(image)) {
                return stock;
            }
        }
    }
    Log.warn(LogTag, "wait_for_own_stock timed out", "panel_seen", panel_seen);
    return std::nullopt;
}

// 开关圆钮会被 OCR 误认成字符；此处必须保留原始文字框，不能与右侧圆钮合并。
bool ClueReciprocityTask::keep_needs_filter()
{
    const auto filter_label = [this](const cv::Mat& frame) -> std::optional<Rect> {
        std::optional<Rect> result;
        for (const auto& word : read(frame, FilterLabel, false)) {
            if (word.score < 0.5 || word.text.find("仅显示") == std::string::npos) {
                continue;
            }
            if (result) {
                return std::nullopt;
            }
            result = word.rect;
        }
        return result;
    };
    auto image = ctrler()->get_image();
    auto label = filter_label(image);
    if (!label) {
        Log.warn(LogTag, "cannot find needs-clue filter label");
        return false;
    }
    const auto knob = filter_knob(image, *label);
    if (!knob) {
        Log.warn(LogTag, "cannot find needs-clue filter knob");
        return false;
    }
    const bool was_on = filter_is_on(image, *knob);
    Log.info(LogTag, "needs filter", "knob", *knob, "was_on", was_on);
    if (was_on) {
        return true;
    }
    if (!click(*knob)) {
        return false;
    }
    image = ctrler()->get_image();
    label = filter_label(image);
    const auto updated = label ? filter_knob(image, *label) : std::nullopt;
    const bool enabled = updated && filter_is_on(image, *updated);
    Log.info(LogTag, "needs filter after click", "enabled", enabled);
    return enabled;
}

// ==================== 09 好友候选与多页策略 ====================
// 解析好友行、选择线索并翻页；正常回赠可当页命中，兜底需完成既有全页扫描。
// 契约：保持缺少线索、上线状态、欠账及本轮去重条件；选中前后使用原有页面回读。
std::vector<ClueReciprocityTask::SendCandidate> ClueReciprocityTask::send_candidates(
    const cv::Mat& image,
    int page,
    bool& had_unreadable_row)
{
    static constexpr std::array names { "1st", "2nd", "3rd", "4th" };
    std::vector<SendCandidate> candidates;
    for (int row = 0; row < 4; ++row) {
        const auto prefix = std::string("ClueGiveTo") + names[row];
        const auto confirm = match(image, prefix + "Confirm");
        if (!confirm) {
            continue;
        }
        // 好友头像右半边位于 x=520..580，昵称与登录状态自 x=583 起；左边界右移至 580 避免头像文字拼入昵称。
        const auto words = read_merged_lines(image, { 580, 52 + 150 * row, 280, 148 });
        std::optional<std::string> player_name;
        for (const auto& word : words) {
            if (word.score < 0.45) {
                continue;
            }
            if (auto parsed = extract_sender(word.text)) {
                player_name = std::move(*parsed);
                break;
            }
        }
        if (!player_name) {
            had_unreadable_row = true;
            Log.warn(LogTag, "unreadable friend row", row + 1, "on page", page + 1);
            continue;
        }
        const bool online_today = has_text(words, "今日");
        candidates.push_back({ Recipient { *player_name, true, online_today }, *confirm, page });
    }
    return candidates;
}

bool ClueReciprocityTask::turn_page(bool forward)
{
    const auto before = ctrler()->get_image();
    const auto arrow = find_page_arrow(before, forward);
    if (!arrow || !click(*arrow)) {
        return false;
    }
    for (int check = 0; check < 3 && !need_exit(); ++check) {
        const auto after = ctrler()->get_image();
        if (after.cols >= WindowWidthDefault && after.rows >= WindowHeightDefault &&
            cv::norm(before(FriendRows), after(FriendRows), cv::NORM_L1) /
                    (FriendRows.area() * before.channels()) > 4.0) {
            return true;
        }
        sleep(300);
    }
    Log.warn(LogTag, "friend page did not change after clicking", forward ? "next" : "previous");
    return false;
}

bool ClueReciprocityTask::rewind_friend_pages()
{
    for (int step = 0; step < PageLimit && !need_exit(); ++step) {
        if (!find_page_arrow(ctrler()->get_image(), false)) {
            return true;
        }
        if (!turn_page(false)) {
            return false;
        }
    }
    return false;
}

// 选择自有线索并保持缺少筛选；无该编号线索返回 false，识别失败返回空。
std::optional<bool> ClueReciprocityTask::prepare_gift_clue(int clue)
{
    const auto image = ctrler()->get_image();
    if (!match(image, "CloseSendClue")) {
        return std::nullopt;
    }
    Rect tab_rect = FirstClueTab;
    tab_rect.x += (clue - 1) * ClueTabSpacing;
    bool tab_from_ocr = false;
    // 优先用标签区 OCR 定位数字，若未命中则使用固定 1280x720 居中坐标兜底
    for (const auto& word : read(image, ClueTabStrip, false)) {
        if (word.text == std::to_string(clue) && std::abs(word.rect.x - tab_rect.x) <= 24) {
            tab_rect = word.rect;
            tab_from_ocr = true;
            break;
        }
    }
    if (!click(tab_rect)) {
        Log.warn(LogTag, "prepare_gift_clue click tab failed", "clue", clue, "tab_source", tab_from_ocr ? "ocr" : "fallback");
        return std::nullopt;
    }
    const auto first_clue = match(ctrler()->get_image(), "SelectClue");
    if (!first_clue) {
        Log.info(LogTag, "prepare_gift_clue no selectable clue", "clue", clue, "tab_source", tab_from_ocr ? "ocr" : "fallback", "tab_x", tab_rect.x, "tab_y", tab_rect.y);
        return false;
    }
    if (!click(*first_clue) || !match(ctrler()->get_image(), "ClueSelected")) {
        Log.warn(LogTag, "prepare_gift_clue ClueSelected missing", "clue", clue, "tab_source", tab_from_ocr ? "ocr" : "fallback");
        return std::nullopt;
    }
    if (!keep_needs_filter()) {
        Log.warn(LogTag, "prepare_gift_clue keep_needs_filter failed", "clue", clue, "tab_source", tab_from_ocr ? "ocr" : "fallback");
        return std::nullopt;
    }
    Log.info(LogTag, "prepare_gift_clue selected", "clue", clue, "tab_source", tab_from_ocr ? "ocr" : "fallback", "tab_x", tab_rect.x, "tab_y", tab_rect.y);

    return true;
}

// 逐页扫描一类线索的好友列表；正常回赠模式当页命中未送过的欠账好友即刻返回，满库兜底模式扫完全页择优。
std::optional<ClueReciprocityTask::PickedGift> ClueReciprocityTask::pick_gift_candidate(
    int clue,
    const Ledger& ledger,
    bool allow_fallback,
    int stock,
    const std::vector<std::string>& exclude_reciprocate,
    const std::vector<std::string>& exclude_fallback)
{
    std::vector<SendCandidate> candidates;
    int page = 0;
    bool all_pages = false;
    bool had_unreadable = false;
    for (; page < PageLimit && !need_exit(); ++page) {
        const auto page_img = ctrler()->get_image();
        auto rows = send_candidates(page_img, page, had_unreadable);
        const bool has_next = find_page_arrow(page_img, true).has_value();
        Log.info(LogTag, "friend page", page + 1, "clue", clue, "rows", rows.size(), "next", has_next);
        if (!allow_fallback) {
            std::vector<Recipient> page_recipients;
            for (const auto& row : rows) page_recipients.push_back(row.recipient);
            if (const auto hit = ClueReciprocityPolicy::choose_recipient(
                    page_recipients, ledger.gifts, ledger.sent_pending, 0, false, exclude_reciprocate)) {
                return PickedGift { rows.at(hit->index), hit->kind, page };
            }
        }
        candidates.insert(candidates.end(), rows.begin(), rows.end());
        if (!has_next) {
            all_pages = true;
            break;
        }
        if (!turn_page(true)) {
            return std::nullopt;
        }
    }
    if (!all_pages) {
        return std::nullopt;
    }
    std::vector<Recipient> recipients;
    for (const auto& candidate : candidates) recipients.push_back(candidate.recipient);
    const auto decision = ClueReciprocityPolicy::choose_recipient(
        recipients, ledger.gifts, ledger.sent_pending, allow_fallback ? stock : 0, true,
        exclude_reciprocate, exclude_fallback, allow_fallback);
    if (!decision) {
        return PickedGift { std::nullopt, SendDecisionKind::None, page };
    }
    return PickedGift { candidates.at(decision->index), decision->kind, page };
}

// 赠送后仅等待库存下降，网络慢时不重复点击；确认成功后按模式消账或记录兜底账目。
// ==================== 10 单次赠送确认与有限轮次编排 ====================
// 点击后只等待库存减少，再按回赠或兜底模式更新账本；外层受既有库存和次数上限约束。
// 契约：不确定时停止继续赠送，不能因网络慢重复点击；回赠消账与兜底记账方向不同。
std::optional<bool> ClueReciprocityTask::confirm_gift(
    const std::filesystem::path& path, Ledger& ledger, int clue, const Recipient& recipient,
    SendDecisionKind kind, int stock)
{
    // 真机出现赠送已受理但库存延迟刷新；只延长读回确认，绝不再次点击赠送。
    for (int attempt = 0; attempt < 16 && !need_exit(); ++attempt) {
        const auto remaining = own_stock(ctrler()->get_image());
        Log.trace(LogTag, "gift confirmation", "attempt", attempt + 1,
                  "stock", remaining.value_or(-1), "expected", stock - 1);
        if (remaining == stock - 1) {
            const auto mode = kind == SendDecisionKind::Reciprocate ? "reciprocate" : "fallback_today";
            Log.info(LogTag, "sent one self-owned clue to", recipient.name, "clue", clue, "mode", mode);
            if (kind == SendDecisionKind::Reciprocate) {
                ClueReciprocityPolicy::consume_one_gift(ledger.gifts, recipient.name);
                save_ledger(path, ledger);
                Log.info(LogTag, "consumed 1 unreturned gift for", recipient.name,
                         "remaining", ClueReciprocityPolicy::unreturned_gift_count(recipient.name, ledger.gifts));
            }
            else if (kind == SendDecisionKind::FallbackOnlineToday) {
                const auto date = local_iso_date();
                ledger.sent_pending.push_back({ recipient.name, date });
                save_ledger(path, ledger);
                Log.info(LogTag, "recorded unreciprocated sent clue", recipient.name, "date", date,
                         "pending_total", ledger.sent_pending.size());
            }
            if (m_on_gift_sent) m_on_gift_sent(clue, recipient.name, mode);
            return true;
        }
        sleep(550);
    }
    Log.warn(LogTag, "gift result uncertain; stopped sending in this run");
    return std::nullopt;
}

// 每次确认成功后，同时记录同号回赠避重与跨线索号的兜底避重名单。
std::optional<bool> ClueReciprocityTask::send_one(
    const std::filesystem::path& path,
    Ledger& ledger,
    bool allow_fallback,
    int stock,
    std::array<std::vector<std::string>, 8>& sent_this_run,
    std::vector<std::string>& sent_recipients_this_run)
{
    for (int clue = 1; clue <= 7 && !need_exit(); ++clue) {
        const auto ready = prepare_gift_clue(clue);
        if (!ready) return std::nullopt;
        if (!*ready) continue;
        const auto picked = pick_gift_candidate(
            clue, ledger, allow_fallback, stock, sent_this_run[clue], sent_recipients_this_run);
        if (!picked) return std::nullopt;
        if (!picked->selected) {
            for (int current = picked->current_page; current > 0; --current) {
                if (!turn_page(false)) return std::nullopt;
            }
            continue;
        }
        const auto& selected = *picked->selected;
        for (int current = picked->current_page; current > selected.page; --current) {
            if (!turn_page(false)) return std::nullopt;
        }
        bool ignored = false;
        const auto refreshed = send_candidates(ctrler()->get_image(), selected.page, ignored);
        const auto same = std::ranges::find_if(refreshed, [&](const auto& candidate) {
            return ClueReciprocityPolicy::same_player(candidate.recipient.name, selected.recipient.name) &&
                   candidate.recipient.needs_clue;
        });
        if (same == refreshed.end() || !click(same->button) || !sleep(800)) return std::nullopt;
        const auto ok = confirm_gift(path, ledger, clue, selected.recipient, picked->kind, stock);
        if (ok && *ok) {
            sent_this_run[clue].push_back(selected.recipient.name);
            sent_recipients_this_run.push_back(selected.recipient.name);
        }
        return ok;
    }
    return false;
}

bool ClueReciprocityTask::run_send_step(const std::string& name, std::vector<std::string> next)
{
    ProcessTask task(m_task, { name });
    task.set_retry_times(ProcessTask::RetryTimesDefault);
    // 保留上游节点的识别、动作和延时，后续步骤由礼尚往来策略决定。
    return task.override_next(name, std::move(next)) && task.run() && !need_exit();
}

// 观测到库存满 9 后激活兜底批次；优先正常回赠，再把本轮成功总数补至 6。
bool ClueReciprocityTask::send_own_gifts(const std::filesystem::path& path, Ledger& ledger)
{
    if (!match(ctrler()->get_image(), "SendClues")) {
        return true;
    }
    if (!run_send_step("SendClues", {})) {
        return false;
    }

    std::array<std::vector<std::string>, 8> sent_this_run;
    std::vector<std::string> sent_recipients_this_run;
    bool fallback_batch_armed = false;
    int total_sent_this_run = 0;
    for (int attempt = 0; attempt < 10 && !need_exit(); ++attempt) {
        const auto stock = wait_for_own_stock();
        if (!stock) {
            LogWarn << LogTag << "cannot verify own clue stock";
            break;
        }
        LogInfo << LogTag << "own clue stock" << *stock;
        fallback_batch_armed |= *stock >= ClueReciprocityPolicy::MinimumOwnStockForFallback;
        if (*stock == 0) {
            break;
        }
        if (attempt > 0 && !rewind_friend_pages()) {
            LogWarn << LogTag << "failed to rewind friend pages";
            break;
        }
        auto result = send_one(path, ledger, false, *stock, sent_this_run, sent_recipients_this_run);
        if (result && !*result && ClueReciprocityPolicy::can_send_fallback(
                *stock, fallback_batch_armed, total_sent_this_run)) {
            result = send_one(path, ledger, true, *stock, sent_this_run, sent_recipients_this_run);
        }
        if (!result) {
            LogWarn << LogTag << "gift scan incomplete";
            break;
        }
        if (!*result) {
            break;
        }
        ++total_sent_this_run;
        Log.info(LogTag, "gift batch progress", "total_sent", total_sent_this_run,
                 "fallback_batch_armed", fallback_batch_armed);
    }
    return !need_exit() && run_send_step("CloseSendClue", { "ReceptionFlag" });
}
}
