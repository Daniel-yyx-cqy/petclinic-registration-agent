"""Offline checks. Run with python3 -B -m unittest discover -s tools."""

import unittest
from collections import Counter

import evaluate_answers as evaluation


class EvaluationTests(unittest.TestCase):
    handbook = evaluation.read_handbook()
    rules = list(handbook.values())

    def score(self, status, sources, answer, expected="R01", mode="hybrid"):
        result = dict(mode=mode, status=status, sources=sources, answer=answer)
        return evaluation.grade(result, expected, self.handbook)

    def test_challenge_covers_each_rule_once_and_six_negatives(self):
        rows = list(evaluation.read_tsv("src/test/resources/registration-challenge.tsv"))
        expected = Counter(self.handbook.keys())
        expected["-"] = 6
        self.assertEqual(Counter(label for label, _ in rows), expected)
        self.assertEqual(len({q.strip() for _, q in rows if q.strip()}), len(rows))

    def test_only_a_correctly_selected_rule_scores(self):
        rule = self.handbook["R01"]
        for expected, outcome in (("R01", "correct"), ("R02", "wrong"), ("-", "wrong")):
            self.assertEqual(self.score("answered", [rule], rule["text"], expected), outcome)
        for sources, answer in (([], ""), (self.rules[:2], rule["text"]),
                                ([rule], rule["text"] + " "), ([dict(rule, text="改")], "改")):
            with self.subTest(sources=sources), self.assertRaises(ValueError):
                self.score("answered", sources, answer)

    def test_evidence_is_distinct_and_every_candidate_is_checked(self):
        message = evaluation.FALLBACKS["evidence"]
        for size in (1, 2, 3):
            self.assertEqual(self.score("evidence", self.rules[:size], message), "evidence")
        first, second = self.rules[:2]
        for sources in (None, [], self.rules[:4], [first, first], [first, None],
                        [first, dict(second, id="X")], [first, dict(second, title="改")],
                        [first, dict(second, text="改")]):
            with self.subTest(sources=sources), self.assertRaises(ValueError):
                self.score("evidence", sources, message)

    def test_only_valid_fallbacks_and_hybrid_responses_are_accepted(self):
        message = evaluation.FALLBACKS["abstained"]
        self.assertEqual(self.score("abstained", [], message, "-"), "abstained")
        for status, sources, answer in (("abstained", self.rules[:1], message),
                                        ("abstained", [], "R01"),
                                        ("evidence", self.rules[:1], "R01"),
                                        ("unknown", [], message)):
            with self.subTest(status=status), self.assertRaises(ValueError):
                self.score(status, sources, answer)
        with self.assertRaises(ValueError):
            self.score("abstained", [], message, mode="keyword")

    def test_nearest_rank_p95_includes_the_slowest_of_eighteen(self):
        self.assertEqual(evaluation.p95(range(18, 0, -1)), 18)
        self.assertEqual(evaluation.p95(range(20, 0, -1)), 19)


if __name__ == "__main__":
    unittest.main()
