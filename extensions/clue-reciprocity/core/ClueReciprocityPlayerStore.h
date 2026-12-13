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
#include "Vision/Matcher.h"
#include "Vision/OCRer.h"

namespace asst::clue_reciprocity
{
/**
 * 规则 7：缓存游戏首页左侧识别到的玩家 ID（如 ID:148937471），
 * 按玩家 ID 隔离不同明日方舟账号的礼尚往来数据库，避免多号混淆。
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

    // 按严格 ID、容错 ID、纯数字顺序识别；每级均先查单词再查拼接串。
    // 纯数字至少六位，避开博士等级；调用方仍须限定首页博士信息区。
    static std::optional<std::string> parse_player_id(const std::vector<TextRect>& words)
    {
        static const std::regex patterns[] {
            std::regex(R"(ID[:!：;\s|lI]*([0-9]{6,12}))", std::regex::icase),
            std::regex(R"(ID[^0-9]{0,12}([0-9]{6,12}))", std::regex::icase),
            std::regex(R"(([0-9]{6,12}))"),
        };
        std::string joined;
        for (const auto& word : words) {
            if (!joined.empty()) {
                joined.push_back(' ');
            }
            joined += word.text;
        }
        for (const auto& pattern : patterns) {
            std::smatch match;
            for (const auto& word : words) {
                if (std::regex_search(word.text, match, pattern)) {
                    return match[1].str();
                }
            }
            if (std::regex_search(joined, match, pattern)) {
                return match[1].str();
            }
        }
        return std::nullopt;
    }

    static std::optional<std::string> capture_from_image(Assistant* inst, const cv::Mat& image)
    {
        if (!inst || image.empty() || image.cols < WindowWidthDefault || image.rows < WindowHeightDefault) {
            return std::nullopt;
        }
        // 仅在游戏首页主界面读取左侧玩家 ID，避免在基建/其他界面误识别数字
        Matcher home_matcher(image);
        home_matcher.set_log_tracing(false);
        home_matcher.set_task_info("Home");
        if (!home_matcher.analyze()) {
            return std::nullopt;
        }

        // 1280x720 首页左侧博士信息区（含昵称下方 ID:xxxxxxxxx）
        const Rect left_hud { 0, 320, 380, 180 };
        OCRer reader(image, left_hud, inst);
        reader.set_log_tracing(false);
        const auto result = reader.analyze();
        if (!result) {
            return std::nullopt;
        }
        const auto player_id = parse_player_id(*result);
        if (player_id) {
            set(inst, *player_id);
            Log.info("PylinxClueReciprocity", "captured home player_id", *player_id);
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
        return task == "InfrastBegin" || task == "Home" || task == "StartAtHome";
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
