"""The tests' own scratch directories."""

import unittest

from support import CARGO, project, scratch


def run(test_method, set_up=None):
    """Runs one test with the given body and says how it ended."""
    members = {"runTest": test_method}
    if set_up is not None:
        members["setUp"] = set_up
    result = unittest.TestResult()
    type("Case", (unittest.TestCase,), members)().run(result)
    return result


class ScratchDirectories(unittest.TestCase):
    def test_a_passing_test_leaves_no_directory(self):
        made = []

        def body(case):
            made.extend([scratch(case, "packager-support-"), project(case, CARGO)])
            (made[0] / "inside").mkdir()
            (made[0] / "inside" / "file").write_bytes(b"data")

        self.assertTrue(run(body).wasSuccessful())
        self.assertEqual([path for path in made if path.exists()], [])

    def test_a_failing_test_leaves_no_directory(self):
        made = []

        def body(case):
            made.append(scratch(case, "packager-support-"))
            case.fail("on purpose")

        self.assertEqual(len(run(body).failures), 1)
        self.assertFalse(made[0].exists())

    def test_a_set_up_that_breaks_leaves_no_directory(self):
        made = []

        def set_up(case):
            made.append(scratch(case, "packager-support-"))
            raise RuntimeError("on purpose")

        self.assertEqual(len(run(lambda case: None, set_up).errors), 1)
        self.assertFalse(made[0].exists())


if __name__ == "__main__":
    unittest.main()
