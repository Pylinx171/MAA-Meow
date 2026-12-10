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

class ClueReciprocityPolicy
{
public:
    static constexpr int MinimumOwnStockForFallback = 9;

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
     * 规则 4/5/6：
     * 1. 优先回赠收礼未回赠（gifts 中仍有欠账）的好友；同轮内优先避开已送过同号线索的好友。
     * 2. 若全页扫完无其他未回赠好友，再回退给同轮已送过但仍有欠账的好友。
     * 3. 满 10 条（>= 9）且全页扫完无未回赠好友时，兜底赠送给「今日」上线且未欠账的好友，
     *    并按 sent_pending 未回赠次数升序降权（0 次最优先，避免反复送给未回赠好友）。
     */
    static std::optional<SendDecision> choose_recipient(
        const std::vector<Recipient>& candidates,
        const std::vector<Gift>& gifts,
        const std::vector<SentRecord>& sent_pending,
        int own_stock,
        bool checked_all_pages,
        const std::vector<std::string>& exclude_reciprocate = {})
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
            if (candidate.online_today) {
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
        if (checked_all_pages && own_stock >= MinimumOwnStockForFallback && best_fallback) {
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
