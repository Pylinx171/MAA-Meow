#pragma once

#include <algorithm>
#include <mutex>
#include <optional>
#include <regex>
#include <string>
#include <unordered_map>
#include <vector>

#include "Controller/Controller.h"
#include "Task/AbstractTaskPlugin.h"
#include "Utils/Logger.hpp"
#include "Vision/OCRer.h"

namespace asst::clue_reciprocity
{
/**
 * 从登录页识别脱敏手机号（xxx****xxxx 或 xxxx****xxxx），避免首页背景干扰。
 * 规范化为 <前缀>_<后四位>（如 181_1258），按账号隔离礼尚往来数据库。
 */
class ClueReciprocityPlayerStore
{
public:
    static void set(const Assistant* inst, std::string player_id)
    {
        if (!inst || player_id.empty()) {
            return;
        }
        std::scoped_lock lock(mutex());
        store()[inst] = std::move(player_id);
    }

    static std::string get(const Assistant* inst)
    {
        if (!inst) {
            return {};
        }
        std::scoped_lock lock(mutex());
        const auto it = store().find(inst);
        return it == store().end() ? std::string {} : it->second;
    }

    static void clear(const Assistant* inst)
    {
        if (!inst) {
            return;
        }
        std::scoped_lock lock(mutex());
        store().erase(inst);
    }

    // 统一多字节掩码，避免 std::regex 按 UTF-8 字节计算掩码数量。
    static std::string normalize_phone_mask(std::string text)
    {
        for (const std::string mask : { "＊", "×", "·", "•" }) {
            std::size_t pos = 0;
            while ((pos = text.find(mask, pos)) != std::string::npos) {
                text.replace(pos, mask.size(), "*");
                ++pos;
            }
        }
        return text;
    }

    // 仅接受脱敏手机号；先查单个 OCR 文本，再拼接被拆开的号码。
    static std::optional<std::string> parse_player_id(const std::vector<TextRect>& words)
    {
        static const std::regex pattern(R"(([0-9]{3,4})\s*[*＊×xX·•]{2,6}\s*([0-9]{4}))");
        std::string joined;
        std::smatch match;
        for (const auto& word : words) {
            const auto text = normalize_phone_mask(word.text);
            if (std::regex_search(text, match, pattern)) {
                return match[1].str() + "_" + match[2].str();
            }
            if (!joined.empty()) {
                joined.push_back(' ');
            }
            joined += text;
        }
        if (std::regex_search(joined, match, pattern)) {
            return match[1].str() + "_" + match[2].str();
        }
        return std::nullopt;
    }

    static std::optional<std::string> capture_from_image(Assistant* inst, const cv::Mat& image)
    {
        if (!inst || image.empty() || image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) {
            return std::nullopt;
        }
        // 1280×720 登录页「开始唤醒」下方、底部深色栏上方的账号区。
        const Rect login_account_roi { 420, 540, 440, 85 };
        OCRer reader(image, login_account_roi, inst);
        reader.set_log_tracing(false);
        const auto result = reader.analyze();
        if (!result) {
            return std::nullopt;
        }
        const auto player_id = parse_player_id(*result);
        if (player_id) {
            set(inst, *player_id);
            Log.info("PylinxClueReciprocity", "captured login player_id", *player_id);
        }
        return player_id;
    }

private:
    static std::mutex& mutex()
    {
        static std::mutex m;
        return m;
    }

    static std::unordered_map<const Assistant*, std::string>& store()
    {
        static std::unordered_map<const Assistant*, std::string> map;
        return map;
    }
};

class PlayerIdCapturePlugin final : public AbstractTaskPlugin
{
public:
    using AbstractTaskPlugin::AbstractTaskPlugin;
    virtual ~PlayerIdCapturePlugin() override = default;

    virtual bool verify(AsstMsg msg, const json::value& details) const override
    {
        if (msg != AsstMsg::SubTaskStart || details.get("subtask", std::string()) != "ProcessTask") {
            return false;
        }
        const std::string& task = details.get("details", "task", "");
        const auto at = task.rfind('@');
        const auto base = (at == std::string::npos) ? task : task.substr(at + 1);
        return base == "StartToWakeUp" || base == "StartToWakeUpOCR" || base == "StartLoginBServer";
    }

protected:
    virtual bool _run() override
    {
        if (auto c = ctrler()) {
            ClueReciprocityPlayerStore::capture_from_image(m_inst, c->get_image());
        }
        return true;
    }
};
}
