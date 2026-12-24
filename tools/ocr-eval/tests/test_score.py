import unittest
from pathlib import Path

from ocr_eval import paths
from ocr_eval.adapters import REGISTRY
from ocr_eval.cases import Case, Line, Target, load_case
from ocr_eval.score import score_line
from ocr_eval.textutil import align, norm


class ScoreTests(unittest.TestCase):
    def case(self):
        line = Line("子供の頃から躾けられてないと", [0, 0, 1, 1], ["躾"],
                    [Target(6, 11, "躾けられて", "躾ける")])
        return Case("t", Path("."), Path("."), ["x"], [line])

    def test_perfect(self):
        r = score_line(self.case(), 0, "line", "子供の頃から躾けられてないと", 1)
        self.assertTrue(r["exact"])
        self.assertEqual(r["cer"], 0)
        self.assertTrue(r["hard"][0]["hit"] and r["targets"][0]["hit"])

    def test_misread_hard_char(self):  # the known ML Kit failure: 躾 read as 残
        r = score_line(self.case(), 0, "line", "子供の頃から残けられてないと", 1)
        self.assertFalse(r["hard"][0]["hit"])
        self.assertEqual(r["hard"][0]["got"], "残")
        self.assertFalse(r["targets"][0]["hit"])
        self.assertAlmostEqual(r["cer"], 1 / 14)

    def test_dropped_char(self):
        r = score_line(self.case(), 0, "line", "子供の頃からけられてないと", 1)
        self.assertEqual(r["hard"][0]["got"], "")

    def test_norm(self):
        self.assertEqual(norm("あ い...\n"), "あい…".replace(" ", ""))
        self.assertEqual(align("abc", "abd")[0], 1)

    def test_real_youtube_subtitle_case_and_registry(self):
        c = load_case(paths.CASES / "real-youtube-subtitle-001")
        self.assertEqual(len(c.lines), 2)
        self.assertIn("惹", c.lines[0].hard)
        self.assertIn("ppocr_v6_medium", REGISTRY)
        self.assertIn("ppocr_v6_medium_ja_v1", REGISTRY)


if __name__ == "__main__":
    unittest.main()
