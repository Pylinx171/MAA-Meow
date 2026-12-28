#pragma once

#include "ClueReciprocityPolicy.h"
#include "InstHelper.h"
#include "Vision/OCRer.h"

#include <array>
#include <filesystem>
#include <functional>

namespace asst
{
class AbstractTask;
}

namespace asst::clue_reciprocity
{
// 会客室礼尚往来流程；识别不明确时停止赠送，账本按真实玩家隔离。
class ClueReciprocityTask final : private InstHelper
{
public:
    /** 赠送确认后通知上层记录线索编号、好友与模式。 */
    using GiftSentCallback = std::function<void(int, const std::string&, std::string_view)>;

    explicit ClueReciprocityTask(AbstractTask& task);

    bool run(
        const std::string& key,
        const std::string& client,
        long long reset_epoch,
        const std::function<bool()>& receive_own_clue,
        bool allow_unlock = true,
        const GiftSentCallback& on_gift_sent = {});

private:
    struct Ledger
    {
        int schema_version = 2;
        std::string player_id;
        bool initialized = false;
        bool wall_cleared = false;
        int initial_own_stock = 0;
        std::vector<Gift> gifts;
        std::vector<SentRecord> sent_pending;
    };

    struct Card
    {
        Gift gift;
        Rect rect;
        bool pinned = false;
    };

    struct SendCandidate
    {
        Recipient recipient;
        Rect button;
        int page;
    };

    struct PickedGift
    {
        std::optional<SendCandidate> selected;
        SendDecisionKind kind = SendDecisionKind::None;
        int current_page = 0;
    };

    bool sync_reset_epoch(const std::filesystem::path& dir, long long reset_epoch);
    std::filesystem::path resolve_ledger_path(
        const std::filesystem::path& dir,
        const std::string& fallback_key,
        const std::string& client,
        std::string& resolved_player_id);
    std::optional<Ledger> load_ledger(const std::filesystem::path& path);
    bool save_ledger(const std::filesystem::path& path, const Ledger& ledger);
    bool prune_expired_if_needed(const std::filesystem::path& path, Ledger& ledger);
    static size_t register_gifts(Ledger& ledger, const std::vector<Card>& cards, bool consume_pending_on_new);

    std::vector<TextRect> read(const cv::Mat& image, const Rect& roi, bool without_det = false);
    std::vector<TextRect> read_merged_lines(const cv::Mat& image, const Rect& roi);
    std::optional<Rect> find_word(const cv::Mat& image, const Rect& roi, std::string_view text);
    std::optional<Rect> find_word_contains(
        const cv::Mat& image,
        const Rect& roi,
        std::string_view needle,
        std::string_view exclude = {});
    std::optional<Rect> match(const cv::Mat& image, const std::string& task_name, double* score = nullptr);
    std::optional<Rect> find_page_arrow(const cv::Mat& image, bool forward);
    bool select_received_tab();
    bool received_tab_active(const cv::Mat& image, const Rect& label);
    bool click(const Rect& rect);
    bool clear_wall();
    bool close_drawer();
    bool open_received_library();
    /** 无待收返回false、抽屉就绪返回true、领取入口失败返回空；失败不写账本。 */
    std::optional<bool> open_pending_gift_drawer();
    std::optional<std::vector<Card>> scan_cards(bool pending);
    std::optional<std::vector<Card>> read_cards(const cv::Mat& image, bool pending);
    bool receive_new_gifts(const std::filesystem::path& path, Ledger& ledger);
    bool find_unpinned_received_card(std::optional<Card>& out_card);
    bool pin_received_gifts(bool allow_unlock = true);
    bool try_unlock_clue_exchange();
    bool run_send_step(const std::string& name, std::vector<std::string> next);
    bool send_own_gifts(const std::filesystem::path& path, Ledger& ledger);
    std::optional<bool> prepare_gift_clue(int clue);
    std::optional<PickedGift> pick_gift_candidate(
        int clue,
        const Ledger& ledger,
        bool allow_fallback,
        int stock,
        const std::vector<std::string>& exclude_reciprocate,
        const std::vector<std::string>& exclude_fallback);
    std::optional<bool> confirm_gift(
        const std::filesystem::path& path, Ledger& ledger, int clue, const Recipient& recipient,
        SendDecisionKind kind, int stock);
    std::optional<bool> send_one(
        const std::filesystem::path& path,
        Ledger& ledger,
        bool allow_fallback,
        int stock,
        std::array<std::vector<std::string>, 8>& sent_this_run,
        std::vector<std::string>& sent_recipients_this_run);
    std::vector<SendCandidate> send_candidates(const cv::Mat& image, int page, bool& had_unreadable_row);
    bool turn_page(bool forward);
    bool rewind_friend_pages();
    std::optional<int> own_stock(const cv::Mat& image);
    std::optional<int> wait_for_own_stock();
    bool keep_needs_filter();

    const AbstractTask& m_task;
    GiftSentCallback m_on_gift_sent;
};
}
