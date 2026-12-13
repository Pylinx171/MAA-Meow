"""回放仓库真实源码，验证双页面接入与重复注入保护。"""

import importlib.util
import shutil
import tempfile
import unittest
from pathlib import Path

STAGE_FILE = Path(__file__).resolve().parents[1] / "stage.py"
SPEC = importlib.util.spec_from_file_location("clue_stage", STAGE_FILE)
STAGE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(STAGE)


class AppStagingTest(unittest.TestCase):
    """只在临时副本注入，确保定期除草分支和异常保护保持完整。"""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.config = self.root / STAGE.PACKAGE / "presentation/view/panel/ConfigurationPanel.kt"
        for relative in (
            "presentation/view/panel/ConfigurationPanel.kt",
            "presentation/view/panel/InfrastConfigPanel.kt",
            "domain/usecase/AnalyzeTaskChainUseCase.kt",
        ):
            target = self.root / STAGE.PACKAGE / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(STAGE.REPO / STAGE.PACKAGE / relative, target)

    def test_current_source_and_repeat(self):
        original = self.config.read_text()
        regular = original.split("is InfrastConfig ->", 1)[1].split("} else", 1)[0]
        plan = STAGE.plan_app(self.root)
        self.assertEqual(len(plan), 3)
        self.assertEqual(self.config.read_text(), original)
        self.assertIn(regular, plan[self.config])
        self.assertIn("reciprocityTaskId = selectedNode.id", plan[self.config])
        for path, content in plan.items():
            path.write_text(content)
        self.assertEqual(STAGE.plan_app(self.root), {})

    def test_partial_hooks_rejected(self):
        plan = STAGE.plan_app(self.root)
        self.config.write_text(plan[self.config])
        with self.assertRaisesRegex(ValueError, "Incomplete app hooks"):
            STAGE.plan_app(self.root)

    def test_missing_or_duplicate_anchor_rejected(self):
        original = self.config.read_text()
        anchor = "} else InfrastConfigPanel(\n                            config = cfg, onConfigChange = onConfigChange"
        for changed in (original.replace(anchor, ""), original + "\n" + anchor):
            self.config.write_text(changed)
            with self.assertRaisesRegex(ValueError, "Expected one integration point"):
                STAGE.plan_app(self.root)
