#include "core/ClueReciprocityPolicy.h"

#include <cassert>

using namespace asst::clue_reciprocity;

// 校验库存门槛、回赠优先与兜底欠账降权。
void check_recipient_selection()
{
    const std::vector<Gift> gifts { { "Doctor#1234", {} } };
    const std::vector<Recipient> recipients {
        { "Online#5678", true, true },
        { "Doctor#1234", true, false },
        { "Doctor#7777", true, true },
    };
    assert(ClueReciprocityPolicy::recipient(recipients, gifts, 9, true) == 1);
    assert(ClueReciprocityPolicy::recipient(recipients, gifts, 3, true) == 1);

    const std::vector<Recipient> without_sender {
        { "Doctor#1234", false, true },
        { "Yesterday#6789", true, false },
        { "Online#5678", true, true },
    };
    assert(!ClueReciprocityPolicy::recipient(without_sender, gifts, 8, true));
    assert(!ClueReciprocityPolicy::recipient(without_sender, gifts, 9, false));
    assert(ClueReciprocityPolicy::recipient(without_sender, gifts, 9, true) == 2);
    assert(!ClueReciprocityPolicy::same_player("Doctor#1234", "Doctor#7777"));
    // 规则 6：已赠送未回赠记录消账（2 条收到 1 条回赠后剩 1 条）与兜底降权
    std::vector<SentRecord> pending {
        { "FriendA#1001", "2026-12-01" },
        { "FriendA#1001", "2026-12-02" },
        { "FriendB#1002", "2026-12-03" },
    };
    assert(ClueReciprocityPolicy::unreciprocated_count("FriendA#1001", pending) == 2);
    assert(ClueReciprocityPolicy::consume_one_sent_record(pending, "FriendA#1001"));
    assert(ClueReciprocityPolicy::unreciprocated_count("FriendA#1001", pending) == 1);

    const std::vector<Recipient> fallback_candidates {
        { "FriendA#1001", true, true }, // 1 条未回赠
        { "FriendC#1003", true, true }, // 0 条未回赠（最优先）
        { "FriendB#1002", true, true }, // 1 条未回赠
    };
    const auto decision = ClueReciprocityPolicy::choose_recipient(fallback_candidates, {}, pending, 9, true);
    assert(decision.has_value());
    assert(decision->kind == SendDecisionKind::FallbackOnlineToday);
    assert(decision->index == 1);

    // 全都有未回赠时选次数最少的
    pending.push_back({ "FriendC#1003", "2026-12-04" });
    pending.push_back({ "FriendC#1003", "2026-12-04" });
    const auto decision2 = ClueReciprocityPolicy::choose_recipient(fallback_candidates, {}, pending, 9, true);
    assert(decision2.has_value());
    assert(decision2->index == 0);
}

// 校验正常回赠避重、重复回赠及逐条收礼结算。
void check_reciprocate_spread()
{
    const std::vector<Recipient> recipients {
        { "Online#5678", true, true },
        { "Doctor#1234", true, false },
        { "Doctor#7777", true, true },
    };
    // 未回赠欠账消账与同轮避重：送完 1 条后减 1，同轮优先分给另一位未回赠好友
    std::vector<Gift> owed {
        { "Doctor#1234", {} },
        { "Doctor#1234", {} },
        { "Doctor#7777", {} },
    };
    assert(ClueReciprocityPolicy::unreturned_gift_count("Doctor#1234", owed) == 2);
    assert(ClueReciprocityPolicy::consume_one_gift(owed, "Doctor#1234"));
    assert(ClueReciprocityPolicy::unreturned_gift_count("Doctor#1234", owed) == 1);
    const auto spread = ClueReciprocityPolicy::choose_recipient(
        recipients, owed, {}, 5, false, { "Doctor#1234" });
    assert(spread.has_value());
    assert(spread->kind == SendDecisionKind::Reciprocate);
    assert(spread->index == 2);
    // 全页扫完无其他未回赠好友时，仍可回退给同轮已送过但仍有欠账的好友
    const auto repeat_ok = ClueReciprocityPolicy::choose_recipient(
        { { "Doctor#1234", true, false } }, owed, {}, 5, true, { "Doctor#1234" });
    assert(repeat_ok.has_value());
    assert(repeat_ok->index == 0);
    // 同一好友同一天连送多条线索：先逐条销账 sent_pending，多余部分逐条记入 gifts
    const auto same_day = std::chrono::sys_seconds(std::chrono::days(20800));
    {
        std::vector<Gift> recv_gifts;
        std::vector<SentRecord> sent_one { { "FriendA#1001", "2026-12-24" } };
        assert(ClueReciprocityPolicy::settle_one_received_gift(recv_gifts, sent_one, { "FriendA#1001", same_day }, true));
        assert(!ClueReciprocityPolicy::settle_one_received_gift(recv_gifts, sent_one, { "FriendA#1001", same_day }, true));
        assert(ClueReciprocityPolicy::unreciprocated_count("FriendA#1001", sent_one) == 0);
        assert(ClueReciprocityPolicy::unreturned_gift_count("FriendA#1001", recv_gifts) == 1);
    }
    {
        std::vector<Gift> recv_gifts;
        std::vector<SentRecord> sent_one { { "FriendA#1001", "2026-12-24" } };
        assert(ClueReciprocityPolicy::settle_one_received_gift(recv_gifts, sent_one, { "FriendA#1001", same_day }, true));
        assert(!ClueReciprocityPolicy::settle_one_received_gift(recv_gifts, sent_one, { "FriendA#1001", same_day }, true));
        assert(!ClueReciprocityPolicy::settle_one_received_gift(recv_gifts, sent_one, { "FriendA#1001", same_day }, true));
        assert(ClueReciprocityPolicy::unreciprocated_count("FriendA#1001", sent_one) == 0);
        assert(ClueReciprocityPolicy::unreturned_gift_count("FriendA#1001", recv_gifts) == 2);
    }
}

// 校验翻页重叠去重与欠账有效期。
void check_overlap_and_expiry()
{
    const auto same_day = std::chrono::sys_seconds(std::chrono::days(20800));
    {
        // 翻页滚动重叠去重：上一页末尾与下一页开头同好友同日且 y 上移则去重，同页多张保留
        const std::vector<std::pair<Gift, int>> prev_page {
            { { "FriendA#1001", same_day }, 150 },
            { { "FriendA#1001", same_day }, 310 },
            { { "FriendB#1002", same_day }, 470 },
        };
        const std::vector<std::pair<Gift, int>> curr_page {
            { { "FriendB#1002", same_day }, 120 },
            { { "FriendA#1001", same_day }, 280 },
        };
        assert(ClueReciprocityPolicy::scrolled_page_overlap(prev_page, curr_page) == 1);
        const std::vector<std::pair<Gift, int>> no_shift {
            { { "FriendB#1002", same_day }, 470 },
        };
        assert(ClueReciprocityPolicy::scrolled_page_overlap(prev_page, no_shift) == 0);
    }
    {
        // 180 天有效期自动清理：179 天保留、满 180 天删除、非法/空日期不误删
        assert(!ClueReciprocityPolicy::is_record_expired("2026-01-01", "2026-06-29"));
        assert(ClueReciprocityPolicy::is_record_expired("2026-01-01", "2026-06-30"));
        assert(!ClueReciprocityPolicy::is_record_expired("", "2026-06-30"));
        assert(!ClueReciprocityPolicy::is_record_expired("invalid", "2026-06-30"));

        std::vector<Gift> aging_gifts {
            { "FriendA#1001", same_day, "2026-01-01" }, // 满 180 天 -> 删
            { "FriendA#1001", same_day, "2026-01-02" }, // 179 天 -> 留
            { "FriendB#1002", same_day, "" },           // 缺失日期 -> 留
        };
        std::vector<SentRecord> aging_sent {
            { "FriendC#1003", "2025-12-31" }, // 181 天 -> 删
            { "FriendC#1003", "2026-01-01" }, // 180 天 -> 删
            { "FriendC#1003", "2026-01-02" }, // 179 天 -> 留
        };
        const auto pruned = ClueReciprocityPolicy::prune_expired_records(aging_gifts, aging_sent, "2026-06-30");
        assert(pruned.removed_gifts == 1);
        assert(pruned.removed_sent == 2);
        assert(ClueReciprocityPolicy::unreturned_gift_count("FriendA#1001", aging_gifts) == 1);
        assert(ClueReciprocityPolicy::unreturned_gift_count("FriendB#1002", aging_gifts) == 1);
        assert(ClueReciprocityPolicy::unreciprocated_count("FriendC#1003", aging_sent) == 1);
    }
}

// 纯内存回放本轮策略：正常回赠优先，库存满 9 激活后仅补足成功总数。
void check_fallback_batch(int initial_stock, int owed_count, int friend_count, int expected_sent)
{
    std::vector<Recipient> candidates;
    std::vector<Gift> gifts;
    std::vector<SentRecord> pending;
    std::vector<std::string> sent;
    for (int i = 0; i < friend_count; ++i) {
        const auto name = "Friend#" + std::to_string(i);
        candidates.push_back({ name, true, true });
        if (i < owed_count) gifts.push_back({ name, {} });
    }
    // 不同页或不同线索号读到同一好友时，仍按规范化名称排除。
    candidates.push_back({ " Friend＃0 ", true, true });
    bool armed = false;
    int stock = initial_stock;
    int total_sent = 0;
    while (stock > 0) {
        armed |= stock >= ClueReciprocityPolicy::MinimumOwnStockForFallback;
        auto decision = ClueReciprocityPolicy::choose_recipient(candidates, gifts, pending, 0, true, {}, sent);
        if (!decision && ClueReciprocityPolicy::can_send_fallback(stock, armed, total_sent)) {
            decision = ClueReciprocityPolicy::choose_recipient(candidates, gifts, pending, stock, true, {}, sent, true);
        }
        if (!decision) break;
        const auto& name = candidates.at(decision->index).name;
        if (decision->kind == SendDecisionKind::Reciprocate) {
            assert(ClueReciprocityPolicy::consume_one_gift(gifts, name));
        }
        else {
            assert(total_sent < ClueReciprocityPolicy::FallbackTotalSendTarget);
            for (const auto& previous : sent) assert(!ClueReciprocityPolicy::same_player(previous, name));
            pending.push_back({ name, "2026-12-28" });
        }
        sent.push_back(name);
        ++total_sent;
        --stock;
    }
    assert(total_sent == expected_sent);
    assert(gifts.empty());
    assert(pending.size() == static_cast<size_t>(expected_sent - owed_count));
}

// 校验批次额度边界、跨号排除，以及正常回赠不受 6 条上限限制。
void check_batch_boundaries()
{
    for (int sent = 0; sent < 6; ++sent) {
        assert(ClueReciprocityPolicy::can_send_fallback(9 - sent, true, sent));
    }
    assert(!ClueReciprocityPolicy::can_send_fallback(9, true, 6));
    assert(!ClueReciprocityPolicy::can_send_fallback(0, true, 2));
    const std::vector<Recipient> candidates { { " Friend＃0 ", true, true } };
    assert(!ClueReciprocityPolicy::choose_recipient(candidates, {}, {}, 4, true, {}, { "Friend#0" }, true));
    check_fallback_batch(8, 0, 8, 0);
    check_fallback_batch(8, 2, 8, 2);
    check_fallback_batch(9, 0, 8, 6);
    check_fallback_batch(10, 0, 8, 6);
    check_fallback_batch(9, 2, 8, 6);
    check_fallback_batch(9, 0, 3, 3);
    check_fallback_batch(9, 7, 8, 7);
}

int main()
{
    check_recipient_selection();
    check_reciprocate_spread();
    check_overlap_and_expiry();
    check_batch_boundaries();
}
