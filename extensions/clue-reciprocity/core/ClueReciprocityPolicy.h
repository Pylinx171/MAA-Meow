#pragma once

#include <algorithm>
#include <chrono>
#include <limits>
#include <optional>
#include <ranges>
#include <string>
#include <string_view>
#include <vector>

namespace asst::clue_reciprocity
{
struct Gift
{
    std::string sender;
    std::chrono::sys_seconds expires;
    std::string received_date {};
};

struct SentRecord
{
    std::string recipient;
    std::string sent_date;
};

struct Recipient
{
    std::string name;
    bool needs_clue = false;
    bool online_today = false;
};

enum class SendDecisionKind
{
    None,
    Reciprocate,
    FallbackOnlineToday,
};

struct SendDecision
{
    SendDecisionKind kind = SendDecisionKind::None;
    size_t index = 0;
};

struct PruneResult
{
    size_t removed_gifts = 0;
    size_t removed_sent = 0;
};

// 礼尚往来纯策略：回赠优先，满库批次仅补足本轮赠送目标。
class ClueReciprocityPolicy
{
public:
    static constexpr int MinimumOwnStockForFallback = 9;
    static constexpr int FallbackTotalSendTarget = 6;
    static constexpr int RecordExpiryDays = 180;

    // 满库只负责激活批次，后续库存下降仍可补足目标；回赠不受此额度限制。
    static bool can_send_fallback(int own_stock, bool fallback_batch_armed, int total_sent_this_run)
    {
        return own_stock > 0 && fallback_batch_armed && total_sent_this_run < FallbackTotalSendTarget;
    }

    /** 解析 YYYY-MM-DD 格式日期为天级时间戳，非法或空字符串返回空。 */
    static std::optional<std::chrono::sys_days> parse_iso_date_days(std::string_view iso_date)
    {
        if (iso_date.size() != 10 || iso_date[4] != '-' || iso_date[7] != '-') {
            return std::nullopt;
        }
        int parts[3] { 0, 0, 0 };
        constexpr size_t offsets[3] { 0, 5, 8 };
        constexpr size_t lengths[3] { 4, 2, 2 };
        for (int p = 0; p < 3; ++p) {
            for (size_t i = 0; i < lengths[p]; ++i) {
                const char ch = iso_date[offsets[p] + i];
                if (ch < '0' || ch > '9') return std::nullopt;
                parts[p] = parts[p] * 10 + (ch - '0');
            }
        }
        const std::chrono::year_month_day ymd {
            std::chrono::year(parts[0]),
            std::chrono::month(static_cast<unsigned>(parts[1])),
            std::chrono::day(static_cast<unsigned>(parts[2])),
        };
        return ymd.ok() ? std::optional<std::chrono::sys_days>(ymd) : std::nullopt;
    }

    /** 判断某条欠账是否已满有效期（起始日当天算起，满 180 天未销账即视为到期）。 */
    static bool is_record_expired(
        std::string_view start_date, std::string_view today_date, int max_days = RecordExpiryDays)
    {
        const auto start = parse_iso_date_days(start_date);
        const auto today = parse_iso_date_days(today_date);
        return start && today && (*today - *start) >= std::chrono::days(max_days);
    }

    /** 自动清理「我未回赠(gifts)」与「我已赠送(sent_pending)」中已满 180 天未销账的过期记录。 */
    static PruneResult prune_expired_records(
        std::vector<Gift>& gifts, std::vector<SentRecord>& sent_pending,
        std::string_view today_date, int max_days = RecordExpiryDays)
    {
        return PruneResult {
            std::erase_if(gifts, [&](const Gift& g) { return is_record_expired(g.received_date, today_date, max_days); }),
            std::erase_if(sent_pending, [&](const SentRecord& r) { return is_record_expired(r.sent_date, today_date, max_days); }),
        };
    }

    static std::string normalize_player_name(std::string_view raw)
    {
        std::string value(raw);
        std::erase_if(value, [](unsigned char ch) {
            return ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t';
        });
        for (size_t pos = value.find("＃"); pos != std::string::npos; pos = value.find("＃", pos + 1)) {
            value.replace(pos, std::string_view("＃").size(), "#");
        }
        return value;
    }

    static bool same_player(std::string_view sender, std::string_view recipient)
    {
        const auto a = normalize_player_name(sender);
        const auto b = normalize_player_name(recipient);
        if (a.empty() || b.empty()) {
            return false;
        }
        // 带 # 编号时必须完全匹配；不含编号的记录也必须完全一致。
        return a == b;
    }

    // 统计某好友尚未回赠的收礼欠账条数。
    static size_t unreturned_gift_count(
        std::string_view name,
        const std::vector<Gift>& gifts)
    {
        if (name.empty()) {
            return 0;
        }
        size_t count = 0;
        for (const auto& gift : gifts) {
            if (same_player(gift.sender, name)) {
                ++count;
            }
        }
        return count;
    }

    // 回赠某好友 1 条线索成功后，从待回赠欠账队列中消掉最早的 1 条记录。
    static bool consume_one_gift(
        std::vector<Gift>& gifts,
        std::string_view recipient)
    {
        auto it = std::ranges::find_if(gifts, [&](const auto& gift) {
            return same_player(gift.sender, recipient);
        });
        if (it == gifts.end()) {
            return false;
        }
        gifts.erase(it);
        return true;
    }

    static bool sent_a_clue(
        const Recipient& recipient,
        const std::vector<Gift>& gifts)
    {
        return unreturned_gift_count(recipient.name, gifts) > 0;
    }

    static size_t unreciprocated_count(
        std::string_view name,
        const std::vector<SentRecord>& sent_pending)
    {
        if (name.empty()) {
            return 0;
        }
        size_t count = 0;
        for (const auto& record : sent_pending) {
            if (same_player(record.recipient, name)) {
                ++count;
            }
        }
        return count;
    }

    /** 判断两条线索记录是否来自同一好友且到期日（按天）相同。 */
    static bool same_gift_day(const Gift& a, const Gift& b)
    {
        return same_player(a.sender, b.sender) &&
               std::chrono::floor<std::chrono::days>(a.expires) ==
                   std::chrono::floor<std::chrono::days>(b.expires);
    }

    /**
     * 规则 6：收到某好友赠送的线索时，删除已赠送未回赠记录表中该好友最早的 1 条记录。
     * 例：原本有 2 条未回赠记录，收到 1 条回赠后剩 1 条。
     */
    static bool consume_one_sent_record(
        std::vector<SentRecord>& sent_pending,
        std::string_view sender)
    {
        auto it = std::ranges::find_if(sent_pending, [&](const auto& record) {
            return same_player(record.recipient, sender);
        });
        if (it == sent_pending.end()) {
            return false;
        }
        sent_pending.erase(it);
        return true;
    }

    /**
     * 按实际收到的单条线索结算双向欠账：
     * - 若允许销账且对方在 sent_pending 中有欠账，优先销掉最早的 1 条（返回 true）；
     * - 否则将该条线索记入待回赠队列 gifts（返回 false），不按同好友同到期日合并吞掉。
     */
    static bool settle_one_received_gift(
        std::vector<Gift>& gifts,
        std::vector<SentRecord>& sent_pending,
        const Gift& gift,
        bool consume_pending_on_new)
    {
        if (consume_pending_on_new && consume_one_sent_record(sent_pending, gift.sender)) {
            return true;
        }
        gifts.push_back(gift);
        return false;
    }

    /**
     * 计算滚动扫描相邻两页的重叠卡片数（仅用于剔除翻页重叠拍到的同一张物理卡片）。
     * 重叠部分必须同时满足：上一页后缀与下一页前缀按好友与到期日逐一匹配，且每张卡片在屏幕上明显上移。
     */
    static size_t scrolled_page_overlap(
        const std::vector<std::pair<Gift, int>>& prev_page,
        const std::vector<std::pair<Gift, int>>& curr_page,
        int min_shift_px = 50)
    {
        const size_t max_overlap = std::min(prev_page.size(), curr_page.size());
        for (size_t overlap = max_overlap; overlap > 0; --overlap) {
            bool matched = true;
            const size_t prev_offset = prev_page.size() - overlap;
            for (size_t i = 0; i < overlap; ++i) {
                const auto& [prev_gift, prev_y] = prev_page[prev_offset + i];
                const auto& [curr_gift, curr_y] = curr_page[i];
                if (!same_gift_day(prev_gift, curr_gift) || prev_y < curr_y + min_shift_px) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                return overlap;
            }
        }
        return 0;
    }

    /**
     * 规则 4/5/6：
     * 1. 优先回赠收礼未回赠（gifts 中仍有欠账）的好友；同轮内优先避开已送过同号线索的好友。
     * 2. 若全页扫完无其他未回赠好友，再回退给同轮已送过但仍有欠账的好友。
     * 3. 库存 >= 9 或已获本轮批次额度，且全页扫完无未回赠好友时，兜底选今日上线的不同好友，
     *    排除 exclude_fallback，并按 sent_pending 未回赠次数升序降权（0 次最优先）。
     */
    static std::optional<SendDecision> choose_recipient(
        const std::vector<Recipient>& candidates,
        const std::vector<Gift>& gifts,
        const std::vector<SentRecord>& sent_pending,
        int own_stock,
        bool checked_all_pages,
        const std::vector<std::string>& exclude_reciprocate = {},
        const std::vector<std::string>& exclude_fallback = {},
        bool allow_fallback_batch = false)
    {
        std::optional<size_t> repeat_reciprocate;
        std::optional<size_t> best_fallback;
        size_t best_fallback_pending = std::numeric_limits<size_t>::max();

        for (size_t index = 0; index < candidates.size(); ++index) {
            const auto& candidate = candidates[index];
            if (!candidate.needs_clue || candidate.name.empty()) {
                continue;
            }
            if (sent_a_clue(candidate, gifts)) {
                const bool sent_before = std::ranges::any_of(exclude_reciprocate, [&](const auto& name) {
                    return same_player(name, candidate.name);
                });
                if (!sent_before) {
                    return SendDecision { SendDecisionKind::Reciprocate, index };
                }
                if (!repeat_reciprocate) {
                    repeat_reciprocate = index;
                }
                continue;
            }
            const bool sent_before = std::ranges::any_of(exclude_fallback, [&](const auto& name) {
                return same_player(name, candidate.name);
            });
            if (candidate.online_today && !sent_before) {
                const size_t pending = unreciprocated_count(candidate.name, sent_pending);
                if (!best_fallback || pending < best_fallback_pending) {
                    best_fallback = index;
                    best_fallback_pending = pending;
                }
            }
        }

        if (checked_all_pages && repeat_reciprocate) {
            return SendDecision { SendDecisionKind::Reciprocate, *repeat_reciprocate };
        }
        const bool fallback_allowed = own_stock > 0 && (own_stock >= MinimumOwnStockForFallback || allow_fallback_batch);
        if (checked_all_pages && fallback_allowed && best_fallback) {
            return SendDecision { SendDecisionKind::FallbackOnlineToday, *best_fallback };
        }
        return std::nullopt;
    }

    static std::optional<size_t> recipient(
        const std::vector<Recipient>& candidates,
        const std::vector<Gift>& gifts,
        int own_stock,
        bool checked_all_pages,
        const std::vector<SentRecord>& sent_pending = {})
    {
        const auto decision = choose_recipient(candidates, gifts, sent_pending, own_stock, checked_all_pages);
        return decision ? std::optional<size_t>(decision->index) : std::nullopt;
    }
};
}
