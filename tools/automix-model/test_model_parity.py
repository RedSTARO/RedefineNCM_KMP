import unittest

import numpy as np

from model_parity import compare_logits


class ModelParityTest(unittest.TestCase):
    def check(self, expected, actual):
        compare_logits("synthetic", expected, actual, shape=(1, 2, 2),
                       max_abs=0.20, min_sign=0.995, sign_margin=0.05)

    def test_near_zero_rounding_is_allowed(self):
        self.check([[[0.01, 0.30], [-0.25, 0.03]]], [[[-0.01, 0.31], [-0.25, -0.04]]])

    def test_same_number_of_values_does_not_prove_shape(self):
        with self.assertRaisesRegex(SystemExit, "shape"):
            self.check(np.ones((1, 2, 2)), np.ones((2, 2)))

    def test_either_side_must_be_finite(self):
        for value in (np.nan, np.inf, -np.inf):
            for ref, out in [(value, 0.0), (0.0, value)]:
                with self.subTest(ref=ref, out=out), self.assertRaisesRegex(SystemExit, "non-finite"):
                    self.check(np.full((1, 2, 2), ref), np.full((1, 2, 2), out))

    def test_magnitude_or_decisive_sign_drift_fails(self):
        for ref, out in [(1.0, 1.3), (0.08, -0.08)]:
            with self.subTest(ref=ref, out=out), self.assertRaisesRegex(SystemExit, "outside tolerance"):
                self.check(np.full((1, 2, 2), ref), np.full((1, 2, 2), out))


if __name__ == "__main__":
    unittest.main()
