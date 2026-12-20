import unittest

import generate


class ValidationSampleTest(unittest.TestCase):
    def test_replay_and_coverage(self):
        fixed = generate.generate(2500)
        sample = list(generate.randomized_cases(fixed, 42))
        self.assertEqual(len(sample), round(len(fixed) / 10))
        self.assertEqual({c["family"] for c in sample}, set(generate.FAMILIES))
        self.assertEqual(len({c["id"] for c in fixed + sample}), len(fixed + sample))
        self.assertEqual(sample, list(generate.randomized_cases(fixed, 42)))
        self.assertNotEqual(sample, list(generate.randomized_cases(fixed, 43)))
