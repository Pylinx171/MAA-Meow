"""编译生产 C++ 判据，回放 K60 两次 16/20 空床与菲亚保护名单。"""

import subprocess, tempfile, unittest
from pathlib import Path

HEAD = "#include <algorithm>\n#include <cassert>\n#include <cctype>\n#include <regex>\n#include <set>\n#include <string>\n#include <vector>\n"
MAIN = r'''
int main() {
    auto count = [](std::vector<const char*> xs) { std::set<std::string> s; for (auto x : xs) if (!is_dorm_placeholder(x)) s.insert(x); return s; };
    auto a = count({"炎狱炎熔","格雷伊","泰拉大陆训","梓兰","玫兰莎","深巡","慕斯","芬","缠丸","水月","--","--","--","--","杰西卡","菲亚梅塔","铅踝","白面鸮","夜刀","安比尔"});
    auto b = count({"国度","阿罗玛","三角初华","若叶睦","丰川祥子","--","菲亚梅塔","--","--","--","月见夜","空爆","古米","拉普兰德","伺夜","伊内丝","龙舌兰","卡夫卡","巫恋","崖心"});
    assert(a.size() == 16 && b.size() == 16 && b.erase("阿罗玛") == 1 && b.size() != 16);
    for (auto v : {"--", "-", "--/-_", "—", "－", "...", "???", "| /"}) assert(is_dorm_placeholder(v));
    for (auto v : {"12F", "Lancet-2", "砾", "1苍苔"}) assert(!is_dorm_placeholder(v));
    const std::set<std::string> res = {"祐天寺若麦", "承曦格雷", "砾", "夜烟", "苍苔"};
    assert(!can_clear_fiammetta_dorm(res, res, 0, {"承曦格雷伊", "1苍苔"}) && can_clear_fiammetta_dorm(res, res, 0, {}));
    assert(!can_clear_fiammetta_dorm(res, {"砾"}, 0, {}) && !can_clear_fiammetta_dorm({"菲亚梅塔"}, {"菲亚梅塔"}, 3, {}) && can_clear_fiammetta_dorm({}, {}, 5, {"砾"}));
    assert(operator_names_match("予愿安洁莉娜", "予愿安洁末") && operator_names_match("泰拉大陆调查团", "泰拉大陆训"));
    assert(!operator_names_match("安洁莉娜", "予愿安洁莉娜") && !operator_names_match("夜刀", "麒麟R夜刀"));
}
'''


def method(src, sig):
    """按花括号配对提取生产函数源码。"""
    s, d = src.index(sig), 1
    e = src.index("{", s) + 1
    while d:
        d, e = d + (src[e] == "{") - (src[e] == "}"), e + 1
    return src[s:e]


class DormPolicyTest(unittest.TestCase):
    """真实日志空床占位符与菲亚保护判据回归。"""

    def test_k60_empty_beds_and_protected_residents(self):
        core = Path(__file__).resolve().parents[1] / "core"
        inter, plan = (core / "InfrastScheduledShiftInteractions.cpp").read_text(), (core / "InfrastScheduledShiftTask.cpp").read_text()
        body = "\n".join([method(inter, "bool is_dorm_placeholder(")] + [method(plan, s) for s in (
            "std::string normalize_operator_name(", "std::string leading_cjk_prefix(", "bool operator_names_match(", "bool can_clear_fiammetta_dorm(")])
        with tempfile.TemporaryDirectory() as tmp:
            cpp, exe = Path(tmp) / "p.cpp", Path(tmp) / "p"
            cpp.write_text(HEAD + body + MAIN)
            subprocess.run(["clang++", "-std=c++20", "-Wall", "-Wextra", "-Werror", str(cpp), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)
