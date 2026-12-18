"""编译生产解析方法，验证脱敏手机号文本解析与非手机号负例。"""

import subprocess
import tempfile
import unittest
from pathlib import Path


class PlayerIdParsingTest(unittest.TestCase):
    """仅隔离方法依赖的文本载体，不复制解析实现或模拟视觉识别。"""

    def test_production_parser(self):
        header = Path(__file__).resolve().parents[1] / "core/ClueReciprocityPlayerStore.h"
        source = header.read_text()
        method = source.split("    static std::string normalize_phone_mask(", 1)[1]
        method = "static std::string normalize_phone_mask(" + method.split(
            "    static std::optional<std::string> capture_from_image", 1)[0]
        harness = r'''#include <cassert>
#include <optional>
#include <regex>
#include <string>
#include <vector>
struct TextRect { std::string text; };
struct ClueReciprocityPlayerStore {
''' + method + r'''};
int main() {
    using Store = ClueReciprocityPlayerStore;
    assert(Store::parse_player_id({{"玩家 181****1258"}}) == "181_1258");
    assert(Store::parse_player_id({{"181****1258"}}) == "181_1258");
    assert(Store::parse_player_id({{"1810****1258"}}) == "1810_1258");
    assert(Store::parse_player_id({{"玩家"}, {"181"}, {"****"}, {"1258"}}) == "181_1258");
    assert(Store::parse_player_id({{"181＊＊＊＊1258"}}) == "181_1258");
    assert(Store::parse_player_id({{"181××××1258"}}) == "181_1258");
    assert(!Store::parse_player_id({{"LV 120"}}));
    assert(!Store::parse_player_id({{"ID:148937471"}}));
    assert(!Store::parse_player_id({{"Ver:2.8.01"}}));
    assert(!Store::parse_player_id({{"148937471"}}));
    assert(!Store::parse_player_id({}));
}
'''
        with tempfile.TemporaryDirectory() as temporary:
            cpp = Path(temporary) / "player_id.cpp"
            binary = Path(temporary) / "player_id"
            cpp.write_text(harness)
            subprocess.run(["clang++", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                            str(cpp), "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True)
